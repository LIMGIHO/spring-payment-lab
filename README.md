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
