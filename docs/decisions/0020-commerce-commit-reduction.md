# Commerce 결제 이벤트 수신 직후 반영

- 제안일: 2026-11-30
- 상태: 채택 (2026-11-30, 개인 fork 개선 작업. 끔/켬 측정 뒤 결정). 스위치 기본값을 켬으로, Commerce Listener 동시성 기본값을 1 → 3으로 바꿈. 측정 해석 정정(2026-12-01, 끝의 "정정")
- 범위: Commerce의 Payment 이벤트 수신(`PaymentAccepted`와 주문 결과 `PaymentConfirmed`·`PaymentDeclined`·`PaymentCancelled`·`PaymentCancellationRejected`·`RefundAccepted`·`RefundCompleted`·`RefundFailed`)
- 연결 문서: [ADR 0019](0019-payment-commit-reduction.md)(안 C), [Kafka 전달과 처리 용량](0005-kafka-event-delivery-and-capacity.md) "Inbox와 Worker", [서비스 흐름 조율](0011-service-workflow-coordination.md)

## 배경

ADR 0019를 켜자 Payment가 주문 유입 속도대로 결제를 확정했고(80 TPS에서 초당 72 → 79.8건), 대신 `commerce.v1` Consumer lag이 평균 약 2.5배(최대 3.3만 건)로 늘었다. Commerce는 결제 이벤트마다 수신(Inbox 저장) 1커밋과 처리기 반영 1커밋을 쓴다. 주문 1건에 `PaymentAccepted`와 `PaymentConfirmed` 두 건이 오므로 4커밋이다.

또 로컬 기본값은 Commerce Kafka Listener 동시성이 1(`COMMERCE_KAFKA_LISTENER_CONCURRENCY`)이라 세 파티션의 수신 커밋을 한 스레드가 차례로 기다린다. 성능 환경 설정(`infra/ecs/performance.json`)은 3이다.

## 결정

Payment(ADR 0019)와 같은 방식으로, Consumer가 받은 결제 이벤트를 Inbox에 저장하는 트랜잭션에서 바로 주문에 반영한다. 설정 스위치 `app.kafka.payment-accepted.apply-on-receive`(`COMMERCE_APPLY_ON_RECEIVE`, 기본 켬)로 켜고 끈다. Listener 동시성 기본값(`COMMERCE_KAFKA_LISTENER_CONCURRENCY`)도 파티션 수인 3으로 올린다.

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

## 검증 결과 (2026-11-30, 로컬 Mac·OrbStack, 기본 PostgreSQL 설정, Payment ADR 0019 켬)

시범(10 TPS, 주문 701건 모두 결제 완료, Listener 동시성 3): 주문당 WAL fsync **20.8 → 19.3**(−1.5). 예상 −2보다 작다. 줄어든 커밋 일부는 원래 다른 커밋과 같은 fsync로 묶였던 것으로 본다.

부하 측정(80 TPS × 600초, 동시성 1 끔 → 동시성 3에서 끔 → 켬 → 켬 → 끔. 시작 DB 크기 commerce 12.0GB · payment 12.4GB):

| 회차 | 주문 거절(503) | gate 닫힘 | Commerce Inbox 최대 지연 | `commerce.v1` lag 평균 / 최대 | 주문 p95 / p99 (ms) |
| --- | --- | --- | --- | --- | --- |
| 동시성 1, 끔 | 0 | 0초 | 1.1초 | 14.3k / 32.3k | 380 / 670 |
| 동시성 3, 끔 1 | 9,595 (20%) | 145초 | 65.1초 | 0 / 0.2k | 362 / 683 (거절 포함) |
| 동시성 3, 켬 1 | 0 | 0초 | 0초 | 2.5k / 11.4k | 352 / 627 |
| 동시성 3, 켬 2 | 0 | 0초 | 0초 | 2.8k / 7.4k | 303 / 705 |
| 동시성 3, 끔 2 | 11,982 (25%) | 175초 | 65.3초 | 0 / 0.2k | 318 / 602 (거절 포함) |

- **동시성 1의 Consumer lag은 gate가 보지 못하는 적체였다.** Listener 한 스레드가 세 파티션의 수신 커밋을 차례로 기다려 lag이 평균 1.4만 건이었다.
- **동시성만 올리면 적체가 Inbox 처리기로 옮겨 간다.** 두 끔 회차 모두 처리기(접수·결과 각 2슬롯)가 따라가지 못해 Inbox 대기가 gate 한도(60초)를 넘었고 2~3분 동안 신규 주문을 거절했다.
- **켬은 두 회차 모두 거절이 없고 Inbox 대기가 없으며, lag은 동시성 1의 약 1/5이다.** 반영을 파티션 수만큼의 Consumer 스레드가 나눠 맡는다.
- WALWrite 대기 비중(51~55%)과 주문 p95는 회차 차이 안이다. 다음 적체는 `settlement.v1` lag(켬 2회차 평균 1.2만 건)과 Payment 승인 작업·Outbox 대기에서 보인다.

## 정정 (2026-12-01, ADR 0021)

위 측정은 로컬 PostgreSQL 512MB · `shared_buffers` 128MB 조건이다(측정 시작 DB commerce 12.0GB · payment 12.4GB).

- "WALWrite 대기 비중(51~55%)과 주문 p95는 회차 차이 안이다"는 커밋 수 감축의 지연 효과가 없다는 뜻이 아니라, 이 조건에서는 판단할 수 없었다는 뜻으로 읽는다. 이후 빈 DB에서 3회 연속 측정한 주문 p95는 512MB에서 76 → 146 → 236ms, 4GB · 1GB에서 11 → 12 → 14ms였다. 이 조건의 지연은 `shared_buffers` 부족(버퍼 밖 읽기·쓰기)이 크게 좌우했을 가능성이 높다. 컨테이너만 4GB(`shared_buffers` 128MB)로는 2·3회차가 512MB보다 나빴다(ADR 0021, 한 세트).
- 채택 근거(켬에서 Commerce Inbox 지연과 주문 거절이 없고 `commerce.v1` lag이 동시성 1의 약 1/5)는 측정한 512MB 조건에서 유효하다. 4GB · `shared_buffers` 1GB에서 동시성만 올린 끔 회차의 Inbox 적체가 같은지는 다시 측정하지 않았다.

근거: [ADR 0021](0021-perf-postgres-memory.md).
