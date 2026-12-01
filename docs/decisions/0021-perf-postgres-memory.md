# 성능 측정용 PostgreSQL 메모리

- 제안일: 2026-12-01
- 상태: 채택 (2026-12-02, 개인 fork 개선 작업. 팀 결정 절차 없음. 5개 설정 × 3회 실측 뒤 작성, PR #6으로 overlay 반영)
- 범위: 로컬 정산·주문 측정 overlay(`tests/load/compose.settlement-perf.yml`)의 PostgreSQL 컨테이너. 기본 개발 환경(`compose.yml`), 결제 부하 overlay(`tests/load/compose.load.yml`, `payment_load.py`), ECS 성능 환경(`infra/ecs/performance.json`)은 바꾸지 않는다
- 연결 문서: [ADR 0018](0018-payout-backlog-and-order-admission.md), [ADR 0019](0019-payment-commit-reduction.md), [ADR 0020](0020-commerce-commit-reduction.md), [EC2 배포와 부하 시험](0013-ec2-deployment-and-load-test.md), [실험 데이터 초기화](0016-experimental-data-reset.md)

## 배경

로컬 PostgreSQL은 `compose.yml`에서 `mem_limit: 512m`이고 `shared_buffers`·`max_wal_size`는 기본값(128MB·1GB)이다. ADR 0019의 배경 조사(2026-11-30)는 이 환경에서 "커밋마다의 WAL fsync가 주된 병목"이라고 결론 내렸고, ADR 0019·0020은 그에 따라 주문당 커밋 수를 줄였다. 두 ADR은 처리량 적체를 풀었지만 주문 p95와 WALWrite 대기 비중(51~55%)은 회차 차이 안이었다.

그 뒤 측정에서 같은 코드·설정이라도 DB가 커질수록 p95가 빠르게 나빠졌다(세 DB 합계 0.16GB 76ms → 2.0GB 146ms → 3.8GB 236ms → 약 47GB 430ms). outbox·inbox 완료 행을 지우자 늘어난 몫의 약 절반만 돌아왔다(236 → 159ms). 작업 집합이 컨테이너 메모리를 넘으면서 데이터 읽기와 교체 쓰기가 늘어, 같은 디스크를 쓰는 WAL fsync가 느려진 것으로 봤다.

ECS 성능 환경은 PostgreSQL 컨테이너 메모리가 4096MB다. 로컬 측정은 성능 환경보다 8배 작은 메모리에서 이뤄졌다. 다만 `shared_buffers`는 ECS도 기본 128MB로 같다(아래 실측 참고).

## 실측 (2026-12-01, 로컬 Mac·OrbStack)

조건
- 빌드: `origin/main` `02d7333`(ADR 0019·0020 켬, Commerce Listener 동시성 3, Settlement Listener 동시성 1)
- 구성: `compose.yml` + `tests/load/compose.settlement-perf.yml` + `compose.financial-flow.yml` + 관측 overlay(Git 제외, `pg_stat_statements`·`track_io_timing`·`track_wal_io_timing`). PostgreSQL 설정만 바꾸고 postgres 컨테이너만 다시 띄움
- 부하: `tests/load/order_load.py` 주문 80 TPS × 600초(예열 60초, 배출 120초). 설정마다 `down -v`로 초기화한 빈 DB에서 30초 시범 뒤 3회 연속. 세 DB(commerce+payment+settlement) 합계가 회차마다 약 1.9GB 커짐
- 다섯 설정 모두 같은 순서·같은 시작 상태. 모든 회차 거절 0, 결제 확정 초당 80건. 느린 요청은 100ms 초과 비율

| 설정 (컨테이너 · shared_buffers · max_wal_size) | 주문 p95 (1/2/3회차, ms) | p99 (ms) | 느린 요청 | WAL fsync 평균 (ms) | WALWrite 대기 | 데이터 읽기 MB/s | 요청 체크포인트/회차 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 512MB · 128MB · 1GB (현재) | 76 / 146 / 236 | 201 / 302 / 392 | 3.3 / 8.4 / 14.0% | 1.0 / 1.3 / 1.4 | 34 / 44 / 50% | 27 / 46 / 96 | 약 20 |
| 512MB · 128MB · 8GB | 81 / 133 / 207 | 183 / 283 / 356 | 3.4 / 7.8 / 13.8% | 1.0 / 1.3 / 1.4 | 38 / 45 / 46% | 27 / 47 / 53 | 0 |
| 4GB · 128MB · 1GB (ECS 성능 환경과 같은 조합) | 13 / 204 / 330 | 206 / 454 / 511 | 1.9 / 7.2 / 12.2% | 0.9 / 1.1 / 1.2 | 32 / 38 / 43% | 26 / 46 / 52 | 14~38 |
| 4GB · 1GB · 8GB | 11 / 12 / 19 | 20 / 182 / 274 | 0.3 / 1.5 / 3.0% | 0.8 / 0.9 / 0.9 | 24 / 29 / 29% | 2.7 / 5.9 / 12 | 0 |
| **4GB · 1GB · 1GB** | **11 / 12 / 14** | **15 / 26 / 62** | **0.1 / 0.4 / 0.7%** | 0.8 / 0.9 / 1.0 | 24 / 25 / 29% | 2.7 / 6.0 / 12 | 14~36 |

- **이 측정에서 효과가 유지된 것은 `shared_buffers`를 키웠을 때뿐이다(설정마다 한 세트).** 컨테이너만 4GB로 키우고 `shared_buffers`를 128MB로 두면 1회차(빈 DB에서 약 2GB까지)만 좋고(p95 13ms) 2·3회차는 512MB보다 오히려 나빴다(204·330 vs 146·236ms). OS 페이지 캐시가 커져도 PostgreSQL 버퍼 밖 읽기(26 / 46 / 52MB/s)는 512MB 두 행(27~96, 27~53MB/s)과 비슷하고, 백엔드 직접 쓰기(표 밖 수치, 20 / 36 / 40MB/s)도 512MB(20 / 36 / 45MB/s)와 비슷했다.
- 4GB · 128MB는 fsync 평균과 WALWrite 대기가 512MB보다 낮은데 p95는 더 나빴다. 그래서 지연 차이를 fsync만으로 설명할 수는 없다. 버퍼 밖 읽기와 백엔드 직접 쓰기가 요청 경로에서 직접 기다리게 하는 몫이 큰 것으로 보지만, 512MB보다 나빠진 이유는 확인하지 않았다.
- **512MB · 빈 DB 조건에서 `max_wal_size`만 키워서는 지연이 줄지 않았다.** `max_wal_size`만 키우면 WAL 레코드 중 FPI(체크포인트 뒤 첫 수정 때 쓰는 전체 페이지) 비율이 3회차 12% → 2.5%, 주문당 WAL이 377 → 137KB로 줄지만 지연은 그대로다. ADR 0019 배경의 `max_wal_size` 결과(WAL −57%, 지연 그대로)와 같다.
- `shared_buffers`를 1GB로 키우면(이를 담을 컨테이너 4GB) p95가 1/7~1/17이 된다. 데이터 읽기가 약 1/8~1/10로 줄고, 백엔드가 직접 쓰는 양이 20~45MB/s에서 0.3~7.3MB/s로 준다.
- 4GB · `shared_buffers` 1GB에서는 `max_wal_size` 1GB의 p99가 8GB보다 낮았다(3회차 62 vs 274ms). 설정마다 한 세트뿐이라 원인은 확인하지 않았다.
- **`shared_buffers` 1GB의 효과는 작업 집합이 작을 때(세 DB 합계 5.7GB 이하)만 확인했다.** 3회차는 세 DB 합계 3.8GB에서 시작해 약 5.7GB로 끝났다. 2026-12-01 새벽, 세 DB 합계 약 47GB에서 4GB · 1GB · 1GB(이 ADR이 고른 값)로 바꾸자 같은 크기의 512MB보다 p95가 3~4배 나빠지고 시간 초과가 났다(WAL 1GB마다 체크포인트가 쉬지 않고 이어짐). 5.7GB와 47GB 사이 어디서부터 나빠지는지는 측정하지 않았다.

원본: `tests/load/work/reset-20261201/`, `wal8g-20261201/`, `mem4g-sb128-20261201/`, `mem4g-wal8g-20261201/`, `mem4g-wal1g-20261201/`, `pgmem-20261201/`(Git 제외).

## 결정

정산·주문 측정 overlay `tests/load/compose.settlement-perf.yml`에서 PostgreSQL을 **`shared_buffers` 1GB**로, 이를 담도록 **컨테이너 메모리 4GB**로 띄운다. 핵심은 `shared_buffers`이며 컨테이너 메모리만 키우는 것으로는 부족하다(4GB · 128MB 한 세트 실측). `max_wal_size`는 기본값(1GB)을 유지한다.

- 기본 개발 환경 `compose.yml`은 512MB를 유지한다. 평소 개발에서 Mac 메모리 부담을 늘리지 않는다.
- overlay는 `command` 전체를 덮어쓰므로 `compose.yml`의 시간대 설정을 그대로 포함한다. `compose.yml`의 postgres `command`를 바꾸면 overlay도 함께 바꾼다. 이 overlay 뒤에 `command`를 덮어쓰는 다른 overlay를 붙이면 `shared_buffers`가 빠지므로, 그런 overlay는 같은 값을 포함해야 한다.
- 정산 일배치 측정(S1~S7)도 이 overlay를 쓰므로 이후 결과는 4GB · `shared_buffers` 1GB 조건이다. 이전 결과와 비교할 때는 조건이 다르다고 적는다.

## 검토한 안

| 안 | 판단 |
| --- | --- |
| `compose.yml` 기본값을 4GB로 | 측정과 무관한 개발 환경까지 메모리를 늘림. 측정 조건은 측정 overlay에 모은다 |
| `max_wal_size`도 8GB로 | 빈 DB에서는 지연 효과 없음, 4GB · 1GB에서 p99가 더 나쁨(단일 세트). 다만 DB 약 47GB에서는 1GB WAL이 연속 체크포인트를 만들었으므로, 큰 DB에서 다시 볼 대상 |
| 컨테이너만 4GB, `shared_buffers` 기본(ECS 성능 환경과 같음) | 1회차만 좋고 DB 2GB 이후 512MB보다 나쁨(한 세트). 기각 |
| 512MB 유지, 커밋·데이터 크기로 대응(보존 정책, `synchronous_commit` 일부 끄기) | `shared_buffers` 부족이 주된 원인이면 다른 병목을 과장해 고치게 됨. outbox·inbox 완료 행 삭제는 늘어난 지연의 절반만 회복했고, 끝난 행이 업무 데이터로 쓰여 단순 삭제도 불가 |

## 감수하는 점

- **로컬에서 DB 성장 영향이 덜 보인다.** 작업 집합이 `shared_buffers` 1GB(와 컨테이너 4GB)로 감당하지 못하는 크기(측정하지 않음, 세 DB 합계 5.7GB와 47GB 사이)에서는 다시 나빠지고 512MB보다 나쁠 수도 있다. 긴 연속 측정은 ADR 0016에 따라 초기화하고 DB 크기를 회차마다 기록한다.
- **ECS 성능 환경과 `shared_buffers`가 다르다.** `performance.json`은 컨테이너 4096MB이지만 `shared_buffers`는 기본값(128MB)이고, `scripts/render_ecs_data.py`는 `max_connections`만 허용한다. 같은 조합을 로컬에서 재면 DB가 2GB를 넘은 뒤 512MB보다도 나빴다(한 세트, 원인 미확인). ECS는 디스크가 달라 그대로 옮길 수는 없지만 같은 문제가 있을 수 있다.
- **Docker 메모리가 더 필요하다.** 이 overlay와 금융 흐름 구성의 `mem_limit` 합계는 약 9GiB이고 관측 도구는 한도가 없다. [개발 환경](../development.md)이 권하는 Docker 메모리 8GiB로는 부족하므로 약 10GiB 이상을 둔다.
- 로컬 결과일 뿐이다. ADR 0013의 주의(메모리를 늘려도 WAL 동기 기록·디스크 지연 해결을 보장하지 않음)는 그대로다.

## 기존 결론 정정

- **ADR 0019 배경 "커밋마다의 WAL fsync가 주된 병목"**: 512MB · `shared_buffers` 128MB 조건의 결론이다. 이 조건에서는 `shared_buffers` 부족으로 버퍼 밖 읽기와 백엔드 직접 쓰기가 늘어, 요청이 그 I/O를 직접 기다리고 같은 디스크를 쓰는 fsync도 느려진 것으로 본다. 다만 4GB · 128MB 행은 fsync가 512MB보다 빠른데 p95는 더 나빠, fsync가 지연의 주된 원인이라고 할 근거는 약하다(원인 미확인). 4GB · 1GB에서는 fsync 1회 1ms 이하, p95 11~19ms(`max_wal_size` 1GB에서는 11~14ms)다.
- **ADR 0019 "p95는 결론을 내지 않는다"·ADR 0020 "WALWrite 대기 비중과 주문 p95는 회차 차이 안"**: 두 측정은 512MB에서 DB가 각각 commerce 9.2GB · payment 9.6GB, commerce 12.0GB · payment 12.4GB인 조건이었다. 작은 DB에서 본 `shared_buffers` 민감도로 보면 이 조건의 지연은 `shared_buffers` 부족(버퍼 밖 읽기·쓰기)이 크게 좌우했을 가능성이 높아, 커밋 수 감축의 지연 효과는 판단할 수 없었다.
- 두 ADR의 채택 근거(ADR 0019 결제 확정 72 → 79.8건/초·Payment Inbox 지연 0, ADR 0020 Commerce Inbox 지연과 주문 거절 제거·`commerce.v1` lag 감소)는 측정한 512MB 조건에서 유효하다. 4GB · `shared_buffers` 1GB에서 같은 처리량 한도가 있는지는 다시 측정하지 않았다.

## 검증

1. overlay 적용 뒤 `SHOW shared_buffers`가 1GB, 컨테이너 메모리 한도가 4GB인지 확인
2. 위 실측 조건(빌드·구성·부하·빈 DB 3회 연속)에서 p95가 4GB · 1GB · 1GB 행의 범위인지 확인

## 이 환경에서 다시 잰 트래픽 겹침 (S4, 2026-12-01)

이 overlay(4GB · `shared_buffers` 1GB · `max_wal_size` 1GB)에서 정산 일배치와 주문 부하가 겹칠 때를 다시 쟀다. ADR 0018 검증 2(H4·H5·주문 p95 +20%)를 판정하는 측정이다. 빌드는 `perf/pg-memory-perf-env` `9bf1cc0`(코드는 `origin/main` `02d7333`과 같음, ADR 0018·0019·0020 포함).

- 조건: 주문 80 TPS × 900초, 예열 60초, 배출 120초. 측정 시작 120초 뒤 일배치(S1-large) 시작. 지급 Worker와 정기 일배치는 끔. 라운드마다 `down -v`로 초기화한 뒤 A(주문 단독) → B(배치 단독) → C(겹침)를 3라운드
- 3라운드 모두 정합성 통과, 주문 오류(결제 대행(PG) 모의 오류 제외) 0, 결제 확정 초당 80건. 신규 주문 접수 gate는 닫히지 않았다. ADR 0018 적용 전 2026-11-29 S4에서 배치가 gate를 닫던 문제는 재현되지 않았다
- 배치 시간: 단독 159~186초 → 겹침 268~288초(약 1.6배). 지급 지연 알람(30분)보다 충분히 짧다
- 주문 p95: A 3회 모두 11ms(같은 구간 편차 0) → 겹침 중 C 15ms(**+36%**). 정한 기준(+20%, 13.2ms)을 넘는다. p50은 8ms로 같고, p99는 15 → 118ms, 100ms 넘는 요청은 0.18 → 1.17%로 늘었다
- H4(겹침 중 악화는 공유 PostgreSQL 쓰기 대기): **부분 지지.** 겹침 중 PostgreSQL 활성 표본에서 `LWLock:WALWrite` 비중이 22.7 → 31.7%로 가장 많이 늘었다. 같은 구간에 Commerce CPU도 58 → 72%로 올라 Commerce 쪽 경합과 나눠 보지는 못했다
- H5(배치가 느려지는 것은 reserve 쪽이고 context는 덜함): **기각.** 단독 → 겹침에서 판매자 평균 context 단계가 +62%, reserve 단계가 +64%로 같은 비율로 늘었다
- 판단: +20% 초과는 결과로 기록만 하고 이 ADR 범위에서는 고치지 않는다. 절대 지연이 낮아 4ms 차이가 36%로 나타났다. 다시 손본다면 첫 후보는 배치 쓰기 커밋 묶기(WAL 쓰기 경합)다. Commerce `settlement-context` 호출 부하 분리도 후보지만, H5 기각으로 context만 따로 느려진다는 근거는 없다

원본: `tests/load/work/s4-final/`(Git 제외).

## 열린 항목

- S4 겹침에서 주문 p95가 +36%로 기준(+20%)을 넘었다(위 절). 배치가 끝난 뒤에도 C p95가 16ms로 같은 구간 A(12ms)보다 높게 남고, C 3회 모두 마지막 1분에 p95가 31~44ms로 튀었다. 원인은 확인하지 않았다.
- ECS 성능 환경에 `shared_buffers`를 넣을지: 로컬 4GB · 128MB 측정(위 표)으로 근거는 생겼다. `performance.json`·`render_ecs_data.py` 변경은 따로 정한다.
- `shared_buffers` 1GB 효과가 사라지는 DB 크기와 그때의 `max_wal_size` 영향.
- ADR 0019·0020 재측정: 4GB · `shared_buffers` 1GB 조건에서 스위치 끔/켬을 번갈아 처리량 한도·적체(Inbox 지연, Consumer lag)와 p95를 다시 볼지는 따로 정한다.
