package com.commercesettle.payment.application.port;

import com.commercesettle.payment.application.event.EventEnvelope;
import com.commercesettle.payment.application.event.OrderPaymentRequestedPayload;
import com.commercesettle.payment.application.event.PaymentCancellationRequestedPayload;
import java.time.Instant;

public interface OrderPaymentRequestAcceptor {

  /**
   * 원본과 처리 대기 작업의 저장을 커밋한 뒤 반환한다. 금융 접수 완료와 구분한다. 수신 직후 반영(ADR 0019)을 켜면 원본 저장과 결제·승인 작업 생성(또는 업무상
   * 거절 기록)을 함께 커밋하고, 반영이 실패하면 재처리 대기 저장을 커밋한 뒤 반환한다. 어느 경우든 반환 뒤에만 offset을 커밋한다.
   */
  void accept(EventEnvelope<OrderPaymentRequestedPayload> event, Source source);

  /** 미결제 취소 요청의 원본과 처리 대기 작업을 저장·커밋한 뒤 반환한다. */
  void acceptCancellation(EventEnvelope<PaymentCancellationRequestedPayload> event, Source source);

  /**
   * Commerce의 환불 승인·주문 복구 확인(RefundApproved·RefundOrderRestored), 구매 적립 예정·확정
   * (MileageAccrualScheduled·MileageAccrualConfirmed)과 Settlement의 환불 응답
   * (RefundReservationResult·RefundLedgerReversed·RefundReservationReleased)의 원본과 처리 대기 작업을 저장·커밋한
   * 뒤 반환한다. 수신 직후 반영을 켜면 구매 적립 예정·확정은 {@link #accept}처럼 반영까지 커밋한다.
   */
  void acceptRefundEvent(EventEnvelope<?> event, Source source);

  record Source(String topic, int partition, long offset, byte[] body, Instant orderAcceptedAt) {
    public Source(String topic, int partition, long offset, byte[] body) {
      this(topic, partition, offset, body, null);
    }

    public Source {
      body = body.clone();
    }

    @Override
    public byte[] body() {
      return body.clone();
    }
  }
}
