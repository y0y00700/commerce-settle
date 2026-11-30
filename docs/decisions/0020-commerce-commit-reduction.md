# Commerce 결제 이벤트 수신 직후 반영

- 제안일: 2026-11-30
- 상태: 제안 (개인 fork 개선 작업. 채택은 끔/켬 측정 뒤 결정). 설정 스위치로 넣고 기본값은 꺼짐
- 범위: Commerce의 Payment 이벤트 수신(`PaymentAccepted`와 주문 결과 `PaymentConfirmed`·`PaymentDeclined`·`PaymentCancelled`·`PaymentCancellationRejected`·`RefundAccepted`·`RefundCompleted`·`RefundFailed`)
- 연결 문서: [ADR 0019](0019-payment-commit-reduction.md)(안 C), [Kafka 전달과 처리 용량](0005-kafka-event-delivery-and-capacity.md) "Inbox와 Worker", [서비스 흐름 조율](0011-service-workflow-coordination.md)

## 배경

ADR 0019를 켜자 Payment가 주문 유입 속도대로 결제를 확정했고(80 TPS에서 초당 72 → 79.8건), 대신 `commerce.v1` Consumer lag이 평균 약 2.5배(최대 3.3만 건)로 늘었다. Commerce는 결제 이벤트마다 수신(Inbox 저장) 1커밋과 처리기 반영 1커밋을 쓴다. 주문 1건에 `PaymentAccepted`와 `PaymentConfirmed` 두 건이 오므로 4커밋이다.

또 로컬 기본값은 Commerce Kafka Listener 동시성이 1(`COMMERCE_KAFKA_LISTENER_CONCURRENCY`)이라 세 파티션의 수신 커밋을 한 스레드가 차례로 기다린다. 성능 환경 설정(`infra/ecs/performance.json`)은 3이다.

## 결정 (제안)

Payment(ADR 0019)와 같은 방식으로, Consumer가 받은 결제 이벤트를 Inbox에 저장하는 트랜잭션에서 바로 주문에 반영한다. 설정 스위치 `app.kafka.payment-accepted.apply-on-receive`(`COMMERCE_APPLY_ON_RECEIVE`, 기본 꺼짐)로 켜고 끈다.

- 원본을 `WAITING`으로 저장한 직후, 같은 트랜잭션에서 처리기와 같은 반영 코드(주문 잠금 → 결제 ID 연결 또는 결과 반영 → Inbox 완료 기록)를 실행한다. 수신·반영 2커밋이 1커밋이 된다(주문당 −2).
- Commerce Inbox에는 선점 상태가 없고 처리기는 `FOR UPDATE SKIP LOCKED`로 고른다. 이 트랜잭션에서 넣은 행은 커밋 전까지 다른 처리기에 보이지 않으므로 따로 선점하지 않는다. 처리기 깨우기 신호도 보내지 않는다.
- 업무 대기(주문 없음, 선행 결과 미도착)는 처리기와 같이 같은 트랜잭션에서 재시도 대기(시도 1회, 1초 뒤)로 남긴다.
- 반영이 예외로 롤백되면 저장도 함께 롤백된다. 이때 처리기 실패 기록과 같은 상태로 원본만 새 트랜잭션에 저장한다. 결과 충돌은 `REVIEW_REQUIRED`(`ORDER_RESULT_CONFLICT`), 그 밖은 재시도 대기(`PAYMENT_LINK_APPLY_FAILED` 또는 `ORDER_RESULT_APPLY_FAILED`, 1초 뒤)다. 이 저장도 실패하면 예외를 던져 offset을 커밋하지 않는다.
- 같은 이벤트 재전달은 기존 행을 따르고 다시 반영하지 않으며, 같은 ID의 다른 본문은 충돌로만 남긴다.
- 반영이 Consumer 스레드에서 돌므로 켤 때는 Listener 동시성을 파티션 수(3)에 맞춘다.

예상: Commerce 9 → 7, 주문 전체 22 → 20커밋.

## 감수하는 점

- **Consumer 처리 시간이 길어진다.** 파티션 안에서는 반영이 순차다. 같은 결제의 이벤트는 같은 파티션(key = 결제 ID)이므로 `PaymentAccepted`가 결과보다 먼저 반영되어, 처리기 경로보다 선행 미도착 재시도가 줄어든다.
- **처리 관측 지표가 달라진다.** 직접 반영한 건은 Inbox 대기 시간 관측이 없고 반영 구간만 남는다.

## 검증

1. 테스트: 저장·주문·재고 예약·Inbox가 같은 트랜잭션 ID(xmin), 재전달 무시, 본문 충돌, 실패 시 롤백 후 처리기 인계와 재개, 주문 없음 대기, 결과 금액 충돌의 수동 확인, 바깥 트랜잭션 거부, Listener 경로 분기
2. 부하 측정: 주문 80 TPS × 600초. Listener 동시성 3에서 스위치 끔/켬을 번갈아 `commerce.v1` lag·Commerce Inbox 지연·주문 p95/p99·WALWrite 비교. 동시성 1 → 3 변경 효과는 끔 쪽 회차로 따로 확인
