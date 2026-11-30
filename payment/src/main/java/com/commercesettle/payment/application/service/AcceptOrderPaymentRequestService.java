package com.commercesettle.payment.application.service;

import com.commercesettle.payment.application.event.EventEnvelope;
import com.commercesettle.payment.application.event.MileageAccrualConfirmedPayload;
import com.commercesettle.payment.application.event.MileageAccrualScheduledPayload;
import com.commercesettle.payment.application.event.OrderPaymentRequestedPayload;
import com.commercesettle.payment.application.event.PaymentCancellationRequestedPayload;
import com.commercesettle.payment.application.port.InboxStore;
import com.commercesettle.payment.application.port.OrderPaymentRequestAcceptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AcceptOrderPaymentRequestService implements OrderPaymentRequestAcceptor {
  private final InboxStore inbox;
  private TransactionOperations transactions;
  private ApplyOrderPaymentRequestService applier;

  public AcceptOrderPaymentRequestService(InboxStore inbox) {
    this.inbox = inbox;
  }

  /**
   * 켜면 결제 요청과 구매 적립 예정·확정은 수신 트랜잭션에서 바로 반영한다(ADR 0019). 끄면 WAITING으로 인계하고 처리기가 반영한다. 미결제 취소·환불 이벤트는
   * 항상 인계한다. 반영 경로는 자기 트랜잭션을 직접 열고 닫으므로 이 클래스의 결제 요청·적립 수신 메서드는 트랜잭션을 선언하지 않는다.
   */
  @Autowired
  void applyOnReceive(
      PlatformTransactionManager manager,
      ObjectProvider<ApplyOrderPaymentRequestService> applier,
      @Value("${app.payment-request-processor.apply-on-receive:false}") boolean enabled) {
    // 인계 경로는 기존 @Transactional(REQUIRED)과 같은 기본 설정의 트랜잭션으로 저장한다.
    configure(new TransactionTemplate(manager), enabled ? applier.getObject() : null);
  }

  void configure(TransactionOperations transactions, ApplyOrderPaymentRequestService applier) {
    this.transactions = transactions;
    this.applier = applier;
  }

  @Override
  public void accept(EventEnvelope<OrderPaymentRequestedPayload> event, Source source) {
    if (applier != null) {
      applier.applyOnReceive(event, source);
      return;
    }
    // WAITING은 영속 메시지 인계이며 결제 접수·마일리지 예약 완료가 아니다.
    saveWaiting(event, source);
  }

  @Override
  @Transactional
  public void acceptCancellation(
      EventEnvelope<PaymentCancellationRequestedPayload> event, Source source) {
    inbox.saveWaiting(event, source);
  }

  @Override
  public void acceptRefundEvent(EventEnvelope<?> event, Source source) {
    if (applier != null
        && (event.payload() instanceof MileageAccrualScheduledPayload
            || event.payload() instanceof MileageAccrualConfirmedPayload)) {
      applier.applyOnReceive(event, source);
      return;
    }
    // WAITING은 영속 메시지 인계이며 금융 환불 접수나 완료, 정산 응답 반영이 아니다.
    saveWaiting(event, source);
  }

  private void saveWaiting(EventEnvelope<?> event, Source source) {
    transactions.executeWithoutResult(status -> inbox.saveWaiting(event, source));
  }
}
