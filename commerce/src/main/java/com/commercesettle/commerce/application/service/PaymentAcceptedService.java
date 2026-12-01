package com.commercesettle.commerce.application.service;

import com.commercesettle.commerce.application.event.EventEnvelope;
import com.commercesettle.commerce.application.event.PaymentAcceptedPayload;
import com.commercesettle.commerce.application.port.PaymentAcceptanceInbox;
import com.commercesettle.commerce.application.port.PaymentAcceptanceInbox.Source;
import com.commercesettle.commerce.domain.model.Order.PaymentLinkResult;
import com.commercesettle.commerce.domain.repository.OrderRepository;
import com.commercesettle.observability.AsyncObservation;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 영속 인계와 주문 연결을 분리한다. 반영 실패 뒤 재시도 기록은 별도 트랜잭션이다. */
@Service
public class PaymentAcceptedService {
  private static final Logger LOG = LoggerFactory.getLogger(PaymentAcceptedService.class);
  private AsyncObservation observations = AsyncObservation.NOOP;
  private final PaymentAcceptanceInbox inbox;
  private final OrderRepository orders;
  private final Clock clock;
  private final TransactionTemplate transactions;

  public PaymentAcceptedService(
      PaymentAcceptanceInbox inbox,
      OrderRepository orders,
      Clock clock,
      PlatformTransactionManager manager) {
    this.inbox = inbox;
    this.orders = orders;
    this.clock = clock;
    this.transactions = new TransactionTemplate(manager);
    this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  @Autowired(required = false)
  void asyncObservation(AsyncObservation observation) {
    this.observations = observation;
  }

  @Transactional
  public void accept(EventEnvelope<PaymentAcceptedPayload> event, Source source) {
    inbox.saveWaiting(event, source, clock.instant());
  }

  /**
   * 수신 직후 반영(ADR 0020): 원본 저장과 주문 연결을 한 트랜잭션으로 커밋한다. 재전달·본문 충돌은 저장 결과만 남긴다. 연결이 예외로 롤백되면 처리기 실패 기록과
   * 같은 대기 상태(시도 1회, 1초 뒤)로 원본만 저장해 처리기에 넘긴다. 바깥 트랜잭션 안에서는 부르지 않는다.
   */
  public void applyOnReceive(EventEnvelope<PaymentAcceptedPayload> event, Source source) {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("applyOnReceive must run outside a transaction");
    var now = clock.instant();
    var scope = new AtomicReference<AsyncObservation.Scope>(AsyncObservation.Scope.NOOP);
    try {
      transactions.executeWithoutResult(
          status -> {
            var saved = inbox.saveForApply(event, source, now);
            if (saved.isEmpty()) return;
            scope.set(
                observations.start(
                    "commerce.inbox.accepted",
                    observations.capture(),
                    Map.of(
                        "event.id", event.eventId().toString(), "inbox.id", saved.get().toString()),
                    null));
            link(new PaymentAcceptanceInbox.Waiting(saved.get(), event));
          });
    } catch (RuntimeException exception) {
      scope.get().error(exception);
      // 실패 인계 행의 trace_parent가 실패한 반영 구간이 아니라 수신 구간을 가리키게 먼저 닫는다.
      scope.get().close();
      try {
        transactions.executeWithoutResult(
            status ->
                inbox
                    .saveForApply(event, source, now)
                    .ifPresent(id -> inbox.retry(id, "PAYMENT_LINK_APPLY_FAILED", now)));
      } catch (RuntimeException saveFailure) {
        saveFailure.addSuppressed(exception);
        throw saveFailure;
      }
      LOG.warn(
          "Payment link on receive deferred: eventId={}, errorCode=PAYMENT_LINK_APPLY_FAILED",
          event.eventId());
    } finally {
      scope.get().close();
    }
  }

  public boolean processNext() {
    return process(null);
  }

  /** 격리 시험·지정 작업의 재개가 다른 대기 건을 소비하지 않게 한다. */
  public boolean processEvent(UUID eventId) {
    return process(java.util.Objects.requireNonNull(eventId));
  }

  private boolean process(UUID eventId) {
    var selected = new AtomicReference<UUID>();
    var scope = new AtomicReference<AsyncObservation.Scope>(AsyncObservation.Scope.NOOP);
    try {
      return Boolean.TRUE.equals(
          transactions.execute(
              status -> {
                var work = inbox.claim(eventId, clock.instant());
                if (work.isEmpty()) return false;
                var row = work.get();
                selected.set(row.id());
                scope.set(
                    observations.start(
                        "commerce.inbox.accepted",
                        row.traceParent(),
                        Map.of(
                            "event.id",
                            row.event().eventId().toString(),
                            "inbox.id",
                            row.id().toString()),
                        row.timing()));
                link(row);
                return true;
              }));
    } catch (RuntimeException exception) {
      scope.get().error(exception);
      if (selected.get() == null) throw exception;
      transactions.executeWithoutResult(
          status -> inbox.retry(selected.get(), "PAYMENT_LINK_APPLY_FAILED", clock.instant()));
      LOG.warn(
          "Payment link deferred: inboxId={}, errorCode=PAYMENT_LINK_APPLY_FAILED", selected.get());
      return true;
    } finally {
      scope.get().close();
    }
  }

  /** 선점했거나 이 트랜잭션에서 저장한 WAITING 행을 주문에 연결한다. 결과는 같은 트랜잭션에서 Inbox에 기록한다. */
  private void link(PaymentAcceptanceInbox.Waiting row) {
    var payload = row.event().payload();
    var found = orders.findLockedById(payload.orderId());
    if (found.isEmpty()) {
      inbox.retry(row.id(), "ORDER_NOT_FOUND", clock.instant());
      return;
    }
    var order = found.get();
    var mapped = orders.findByPaymentId(payload.paymentId());
    if (mapped.isPresent() && !mapped.get().getId().equals(order.getId())) {
      inbox.review(row.id(), "ORDER_PAYMENT_ID_CONFLICT", clock.instant());
      return;
    }
    var result =
        order.linkPayment(
            payload.paymentId(), payload.paymentCycleId(), payload.orderVersion(), clock.instant());
    if (result == PaymentLinkResult.LINKED) orders.save(order);
    if (result == PaymentLinkResult.LINKED || result == PaymentLinkResult.ALREADY_LINKED) {
      inbox.applied(row.id(), order.getId(), clock.instant());
    } else {
      inbox.review(row.id(), "ORDER_" + result.name(), clock.instant());
    }
  }
}
