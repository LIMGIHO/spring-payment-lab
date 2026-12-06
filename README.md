# Payment Lab

Spring Boot와 PostgreSQL로 결제 접수, PG 타임아웃, 장애 복구를 실습합니다. 6편에서는 별도 큐 없이 DB 아웃박스로 결제를 처리합니다.

## 실행

Java 17과 Docker가 필요합니다. 가상 PG와 결제 API를 각각 실행합니다. `bootRun`은 Docker Compose로 PostgreSQL을 시작합니다.

```bash
./gradlew runFakePg
./gradlew bootRun
```

가상 PG 기본 포트는 `8081`, 결제 API는 `8080`입니다. 가상 PG는 결과를 메모리에 저장하므로 재시작하면 승인 기록이 초기화됩니다.

## 결제 접수와 조회

```bash
curl -i http://127.0.0.1:8080/payments \
  -H 'Content-Type: application/json' \
  -d '{"orderId":"order-001","amount":15000}'

curl -i http://127.0.0.1:8080/payments/order-001
```

`POST /payments`는 결제와 아웃박스 행을 한 트랜잭션에 저장하고 `202 Accepted`, `PENDING`, `Location: /payments/order-001`을 반환합니다. `Location`을 조회하면 DB에 기록된 현재 상태를 확인할 수 있습니다.

| 같은 주문 재요청 | POST 응답 |
| --- | --- |
| 같은 금액, `PENDING` | `202 Accepted` |
| 같은 금액, `APPROVED` | `200 OK` |
| 같은 금액, `DECLINED` | `422 PG_DECLINED` |
| 같은 금액, `UNKNOWN` 또는 `FAILED` | `409 PAYMENT_NOT_RETRYABLE` |
| 다른 금액 | `409 IDEMPOTENCY_AMOUNT_MISMATCH` |

## 릴레이와 장애 복구

릴레이는 `FOR UPDATE SKIP LOCKED`로 작업을 선점하고 `pg_history`에 시도를 기록합니다. PG는 트랜잭션 밖에서 호출합니다. 모든 승인 요청에 접수 때 저장한 동일한 `Idempotency-Key`를 전송합니다. 결과 저장 시 `fencing_token`을 확인해 새 워커가 선점한 뒤 돌아온 이전 워커의 결과를 차단합니다.

응답이 불확실하거나 시도가 기록된 채 lease가 만료되면 릴레이는 먼저 PG에 주문을 조회합니다. 조회 결과가 없으면 재시도 한도 내에서 같은 키로 승인 요청을 보냅니다. 도달하지 못한 시도만 반복되면 한도에서 `FAILED`로 확정합니다. 불확실한 이력이 남은 채 한도를 소진하면 결제는 `UNKNOWN`, 아웃박스는 `MANUAL_REVIEW`가 됩니다.

`decline-` 주문은 거절됩니다. `delay-` 주문은 가상 PG가 승인 결과를 저장한 뒤 기본 2초 동안 응답을 지연합니다. 기본 읽기 타임아웃은 1초이므로 `GET /payments/{orderId}`에서 `UNKNOWN`을 거쳐 `APPROVED`로 복구되는 흐름을 확인할 수 있습니다. 기본 릴레이 설정은 `application.properties`에 있습니다.

## 7편 동시 부하 벤치마크

세 터미널에서 아래 명령을 차례로 실행합니다. 가상 PG의 기본 지연은 2초입니다.

```bash
# 터미널 1
./gradlew runFakePg

# 터미널 2
./gradlew bootRun --args='--spring.profiles.active=bench'

# 터미널 3
./gradlew runBench --console=plain --args='--mode=all --ansi'
```

`bench` 프로파일에서는 Tomcat 최대 스레드가 16개, HikariCP 최대 커넥션이 4개입니다. `tx-inside`는 PG 응답을 기다리는 동안 DB 커넥션을 점유하고, `tx-outside`는 PG 호출 전후에만 DB 트랜잭션을 사용합니다. `outbox`는 6편의 `POST /payments`로 접수하고 릴레이가 승인합니다. 비교표에서 `outbox`의 성공과 API 지연은 접수 응답 기준이며, 승인 처리 현황은 아웃박스 카운터로 확인합니다.

기본값은 모드별 초당 8건, 측정 15초, 워밍업 2초, 아웃박스 드레인 최대 10초입니다. `--mode=tx-inside|tx-outside|outbox|all`, `--rps=8`, `--duration=15`, `--warmup=2`, `--drain=10`으로 조정할 수 있습니다. `--base-url=http://127.0.0.1:8080`과 `--metrics-url=http://127.0.0.1:8082/bench/metrics`로 접속 주소를 지정합니다. 값이 있는 옵션은 `-Dbench.rps=8` 같은 Gradle 시스템 프로퍼티로도 전달할 수 있습니다.

`--ansi`는 250ms마다 같은 화면을 갱신합니다. 리디렉션이나 CI에서는 `--plain`으로 일반 텍스트를 출력하세요. Java 콘솔이 없으면 기본적으로 일반 텍스트가 출력됩니다. 부하 중 500ms마다 `GET /payments/probe-order`를 보내 조회 지연과 실패를 측정합니다. 백분위수는 성공 응답 기준이고, RPS는 측정 구간에 실제로 전송한 요청 수 기준입니다. 워밍업 요청은 API 통계에서 제외되며 워밍업에서 접수된 아웃박스 작업은 같은 모드의 대기열 수치에 포함됩니다. `all` 모드에서는 타임아웃된 요청이 서버에 남아 있을 수 있어 Tomcat이 유휴 상태가 된 뒤 다음 모드를 시작합니다.

메트릭은 Tomcat과 별도의 루프백 포트에서 읽습니다. 아웃박스 카운터는 DB에 여유가 있을 때 비동기로 갱신되며, 첫 샘플을 기다리거나 풀 포화로 샘플을 읽을 수 없을 때는 `-`로 표시합니다. 러너는 `probe-order`를 한 번 준비하고 실행마다 고유한 주문 ID를 생성합니다. 반복 실행으로 남은 아웃박스 작업이 다음 측정과 겹칠 수 있으므로 조건을 맞추려면 아웃박스가 비워진 뒤 실행하세요.

## 8편 정산과 PG 대사

가상 PG와 결제 API를 실행하고 결제가 `APPROVED`로 확정되면, 한국 시간 기준으로 확정된 날짜를 지정해 정산합니다.

```bash
date_kst=$(TZ=Asia/Seoul date +%F)
curl -fsS "http://127.0.0.1:8081/pg/settlements?date=$date_kst"
curl -fsS -X POST "http://127.0.0.1:8080/settlements/$date_kst"
```

정산 API는 승인 건수, 승인액, 수수료, 순정산액과 PG 대사 결과를 반환합니다. 같은 날짜로 다시 호출해도 기존 결제 명세는 중복 반영되지 않습니다.

```bash
./gradlew test --tests '*SettlementApiTest' --tests '*PaymentApiConnectionFailureTest'
```

## 테스트

Testcontainers가 PostgreSQL(`postgres:16-alpine`)을 기동합니다.

```bash
./gradlew test --rerun-tasks --console=plain
```

Colima 소켓을 자동으로 찾지 못하면 경로를 지정합니다.

```bash
DOCKER_HOST=unix://${HOME}/.colima/default/docker.sock \
  TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock \
  ./gradlew test --rerun-tasks --console=plain
```
