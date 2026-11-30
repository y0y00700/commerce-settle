package com.commercesettle.payment.application.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.commercesettle.payment.application.event.EventEnvelope;
import com.commercesettle.payment.application.event.MileageAccrualConfirmedPayload;
import com.commercesettle.payment.application.event.MileageAccrualScheduledPayload;
import com.commercesettle.payment.application.event.OrderPaymentRequestedPayload;
import com.commercesettle.payment.application.event.RefundApprovedPayload;
import com.commercesettle.payment.application.port.InboxStore;
import com.commercesettle.payment.application.port.OrderPaymentRequestAcceptor.Source;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

class AcceptOrderPaymentRequestServiceTest {
  private static final Source SOURCE =
      new Source("commerce-settle.commerce.v1", 0, 0L, new byte[0]);
  private static final TransactionOperations TRANSACTIONS =
      new TransactionOperations() {
        @Override
        public <T> T execute(TransactionCallback<T> action) {
          return action.doInTransaction(new SimpleTransactionStatus());
        }
      };

  private final InboxStore inbox = mock(InboxStore.class);
  private final ApplyOrderPaymentRequestService applier =
      mock(ApplyOrderPaymentRequestService.class);

  private AcceptOrderPaymentRequestService service(boolean enabled) {
    var service = new AcceptOrderPaymentRequestService(inbox);
    service.configure(TRANSACTIONS, enabled ? applier : null);
    return service;
  }

  @SuppressWarnings("unchecked")
  private static <T> EventEnvelope<T> event(Class<T> payloadType) {
    EventEnvelope<T> event = mock(EventEnvelope.class);
    when(event.payload()).thenReturn(mock(payloadType));
    return event;
  }

  @Test
  @DisplayName("수신 직후 반영을 켜면 결제 요청과 구매 적립 예정·확정은 바로 반영하고 WAITING으로 인계하지 않는다")
  void appliesPaymentRequestAndAccrualOnReceive() {
    var service = service(true);
    var request = event(OrderPaymentRequestedPayload.class);
    var scheduled = event(MileageAccrualScheduledPayload.class);
    var confirmed = event(MileageAccrualConfirmedPayload.class);

    service.accept(request, SOURCE);
    service.acceptRefundEvent(scheduled, SOURCE);
    service.acceptRefundEvent(confirmed, SOURCE);

    verify(applier).applyOnReceive(request, SOURCE);
    verify(applier).applyOnReceive(scheduled, SOURCE);
    verify(applier).applyOnReceive(confirmed, SOURCE);
    verify(inbox, never()).saveWaiting(any(), any());
  }

  @Test
  @DisplayName("수신 직후 반영을 켜도 환불 이벤트는 기존처럼 WAITING으로 인계한다")
  void handsRefundEventsToProcessor() {
    var service = service(true);
    var refund = event(RefundApprovedPayload.class);

    service.acceptRefundEvent(refund, SOURCE);

    verify(inbox).saveWaiting(refund, SOURCE);
    verify(applier, never()).applyOnReceive(any(), any());
  }

  @Test
  @DisplayName("수신 직후 반영을 끄면 모두 WAITING으로 인계한다")
  void handsEverythingToProcessorWhenDisabled() {
    var service = service(false);
    var request = event(OrderPaymentRequestedPayload.class);
    var scheduled = event(MileageAccrualScheduledPayload.class);

    service.accept(request, SOURCE);
    service.acceptRefundEvent(scheduled, SOURCE);

    verify(inbox).saveWaiting(request, SOURCE);
    verify(inbox).saveWaiting(scheduled, SOURCE);
    verifyNoInteractions(applier);
  }
}
