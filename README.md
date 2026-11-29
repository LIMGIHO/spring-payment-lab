# Payment Lab

가상 결제 요청을 처리하며 HTTP 경계·타임아웃·트랜잭션 분리·정합성을 실험하는 Spring Boot 실습 저장소입니다.

5편 기준 `POST /payments` 요청은 `payment.api` (`PaymentController`) → `payment.application` (`PaymentService`) → `payment.repository` (`PaymentRepository`, PostgreSQL + Flyway) & `payment.gateway` (`HttpPaymentGateway`, `RestClient`)를 거쳐 별도 프로세스의 `fakepg` (`FakePgServer`, 기본 포트 `8081`)로 전달됩니다.
`PaymentService.pay`는 `TX1`(선점 `PENDING`) → `(TX 밖)` PG 호출 → `TX2`(결과 반영) 구조로 트랜잭션을 분리하며, `GET /payments/{orderId}`로 DB에 기록된 결제 상태를 조회할 수 있습니다.

## 요구 사항

- Java 17
- Docker (로컬 `bootRun` 시 `compose.yaml`의 PostgreSQL 자동 기동 및 테스트 시 Testcontainers 실행에 필요)

## 실행

터미널 2개를 열어 가상 PG 서버와 결제 API 서버를 각각 실행합니다. (`./gradlew bootRun` 실행 시 `spring-boot-docker-compose`가 `compose.yaml`의 PostgreSQL을 자동으로 기동합니다.)

### 1. 별도 HTTP 가상 PG 서버 (`127.0.0.1:8081`)

```bash
./gradlew runFakePg
```

`delay-` 접두사 주문의 응답 지연 기본값은 `2000ms`입니다. 포트나 지연 시간은 인자로 바꿀 수 있습니다.

```bash
./gradlew runFakePg --args='--port=8081 --delay-ms=2000'
```

> 가상 PG의 승인 기록은 프로세스 메모리에만 저장됩니다. 서버를 재시작하면 기록이 초기화되므로, 외부 PG의 영구 저장(내구성)을 증명하는 용도는 아닙니다.

### 2. 결제 API 서버 (`127.0.0.1:8080`)

```bash
./gradlew bootRun
```

타임아웃 기본값은 `application.properties`의 `payment.gateway.connect-timeout=500ms`, `payment.gateway.read-timeout=1s`입니다.

## 시나리오별 호출

| 시나리오 | 요청 예시 | 예상 결과 |
| --- | --- | --- |
| 정상 승인 | `{"orderId":"order-001","amount":15000}` | `200 OK` · `APPROVED` |
| 입력 검증 실패 | `{"orderId":"","amount":0}` | `400 Bad Request` · `FAILED` (`INVALID_REQUEST`) |
| PG 거절 | `{"orderId":"decline-001","amount":15000}` | `422` · `DECLINED` (`PG_DECLINED`) |
| PG 읽기 타임아웃 | `{"orderId":"delay-001","amount":15000}` | `504 Gateway Timeout` · `UNKNOWN` (`PG_READ_TIMEOUT`) |
| 타임아웃 뒤 PG 상태 조회 | `GET http://127.0.0.1:8081/pg/approvals/delay-001` | `200 OK` · `APPROVED` |
| DB 결제 상태 조회 | `GET http://127.0.0.1:8080/payments/order-001` | `200 OK` · DB 저장 상태 반환 (없으면 `404`) |
| 동일 `orderId` 재요청 | `{"orderId":"order-001","amount":15000}` | `APPROVED` `200`, `DECLINED` `422`, 금액 불일치/진행·실패 상태 `409` |
| PG 연결 실패 | 가상 PG 종료 후 `POST /payments` | `503 Service Unavailable` · `FAILED` (`PG_CONNECTION_FAILED`) |

```bash
# 정상 승인
curl -sS http://127.0.0.1:8080/payments \
  -H 'Content-Type: application/json' \
  -d '{"orderId":"order-001","amount":15000}' \
  -w '\nHTTP %{http_code} · 전체 소요 시간 %{time_total}s\n'

# DB 결제 상태 조회
curl -sS http://127.0.0.1:8080/payments/order-001 \
  -w '\nHTTP %{http_code} · 전체 소요 시간 %{time_total}s\n'

# 읽기 타임아웃(1초) 재현 (가상 PG는 승인 저장 후 2초 지연)
curl -sS http://127.0.0.1:8080/payments \
  -H 'Content-Type: application/json' \
  -d '{"orderId":"delay-001","amount":15000}' \
  -w '\nHTTP %{http_code} · 전체 소요 시간 %{time_total}s\n'

# 타임아웃 뒤 가상 PG에 직접 조회
curl -sS http://127.0.0.1:8081/pg/approvals/delay-001 \
  -w '\nHTTP %{http_code} · 전체 소요 시간 %{time_total}s\n'
```

## 테스트

통합 테스트는 Testcontainers로 PostgreSQL(`postgres:16-alpine`) 컨테이너를 기동하므로 Docker 데몬이 실행 중이어야 합니다.

```bash
./gradlew test --rerun-tasks --console=plain
```

macOS에서 Colima를 사용하는 경우 Testcontainers가 Docker 소켓을 찾지 못하면 아래와 같이 소켓 경로를 지정해 실행합니다.

```bash
DOCKER_HOST=unix://${HOME}/.colima/default/docker.sock TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock ./gradlew test --rerun-tasks --console=plain
```
