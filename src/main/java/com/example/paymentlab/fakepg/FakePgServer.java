package com.example.paymentlab.fakepg;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.example.paymentlab.settlement.PgSettlementEntry;
import com.example.paymentlab.settlement.SettlementDay;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.util.UriUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * 실습용 경량 HTTP 가상 PG 서버.
 * 승인 기록은 프로세스 메모리에만 저장되므로 서버를 재시작하면 초기화된다.
 */
public class FakePgServer implements AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(FakePgServer.class);
	private static final String APPROVALS_PATH = "/pg/approvals";
	private static final String SETTLEMENTS_PATH = "/pg/settlements";

	private final ObjectMapper objectMapper = new ObjectMapper();
	private final Map<String, RecordedApproval> approvals = new ConcurrentHashMap<>();
	private final Map<String, FakePgApproval> approvalsByKey = new ConcurrentHashMap<>();
	private final Map<String, AtomicInteger> executedApprovalCounts = new ConcurrentHashMap<>();
	private final Map<String, AtomicInteger> lookupCallCounts = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<String, AtomicInteger> approvalCallCounts = new ConcurrentHashMap<>();
	private final Duration delayedApprovalWait;
	private final Clock clock;
	private final HttpServer server;
	private final ExecutorService executor;

	public FakePgServer(int port, Duration delayedApprovalWait) throws IOException {
		this(port, delayedApprovalWait, Clock.systemUTC());
	}

	public FakePgServer(int port, Duration delayedApprovalWait, Clock clock) throws IOException {
		this.delayedApprovalWait = delayedApprovalWait;
		this.clock = clock;
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
		this.executor = Executors.newCachedThreadPool();
		this.server.setExecutor(this.executor);
		this.server.createContext(APPROVALS_PATH, this::handleApprovals);
		this.server.createContext(SETTLEMENTS_PATH, this::handleSettlements);
	}

	public void start() {
		server.start();
		log.info("FakePG server started on http://127.0.0.1:{} (delayedApprovalWait={}ms)",
				getPort(), delayedApprovalWait.toMillis());
	}

	public int getPort() {
		return server.getAddress().getPort();
	}

	public String getBaseUrl() {
		return "http://127.0.0.1:" + getPort();
	}

	public FakePgApproval findApproval(String orderId) {
		RecordedApproval record = approvals.get(orderId);
		return record == null ? null : record.approval();
	}

	public int getApprovalCallCount(String orderId) {
		return count(approvalCallCounts, orderId);
	}

	public int getExecutedApprovalCount(String orderId) {
		return count(executedApprovalCounts, orderId);
	}

	public int getLookupCallCount(String orderId) {
		return count(lookupCallCounts, orderId);
	}

	private static int count(Map<String, AtomicInteger> counters, String orderId) {
		AtomicInteger count = counters.get(orderId);
		return count == null ? 0 : count.get();
	}

	private void handleApprovals(HttpExchange exchange) throws IOException {
		String method = exchange.getRequestMethod();
		String path = exchange.getRequestURI().getRawPath();

		try {
			if ("POST".equals(method) && APPROVALS_PATH.equals(path)) {
				handleApprove(exchange);
				return;
			}
			if ("GET".equals(method) && path.startsWith(APPROVALS_PATH + "/")) {
				String encodedOrderId = path.substring((APPROVALS_PATH + "/").length());
				String orderId = UriUtils.decode(encodedOrderId, StandardCharsets.UTF_8);
				handleLookup(exchange, orderId);
				return;
			}
			writeJson(exchange, 404, Map.of("code", "NOT_FOUND", "message", "지원하지 않는 경로입니다."));
		}
		catch (Exception e) {
			log.error("FakePG unexpected error path={}", path, e);
			safeWriteJson(exchange, 500, Map.of("status", "ERROR", "reason", "FAKE_PG_ERROR"));
		}
		finally {
			exchange.close();
		}
	}

	private void handleApprove(HttpExchange exchange) throws IOException {
		ApprovalRequest request;
		try {
			request = objectMapper.readValue(exchange.getRequestBody(), ApprovalRequest.class);
		}
		catch (JacksonException e) {
			writeJson(exchange, 400, Map.of("code", "INVALID_REQUEST", "message", "요청 본문 JSON 형식이 올바르지 않습니다."));
			return;
		}
		if (request.orderId() == null || request.orderId().isBlank() || request.amount() <= 0) {
			writeJson(exchange, 400, Map.of("code", "INVALID_REQUEST", "message", "유효하지 않은 승인 요청입니다."));
			return;
		}

		String orderId = request.orderId();
		approvalCallCounts.computeIfAbsent(orderId, k -> new AtomicInteger()).incrementAndGet();
		String header = exchange.getRequestHeaders().getFirst("Idempotency-Key");
		String key = header == null ? orderId : header;
		AtomicBoolean newlyExecuted = new AtomicBoolean();
		FakePgApproval approval = approvalsByKey.computeIfAbsent(key, ignored -> {
			if (orderId.startsWith("error-")) {
				return null;
			}
			boolean declined = orderId.startsWith("decline-");
			FakePgApproval result = new FakePgApproval(orderId, request.amount(),
					declined ? "DECLINED" : "APPROVED", declined ? "LIMIT_EXCEEDED" : null);
			executedApprovalCounts.computeIfAbsent(orderId, id -> new AtomicInteger()).incrementAndGet();
			approvals.put(orderId, new RecordedApproval(result, clock.instant()));
			newlyExecuted.set(true);
			log.debug("FakePG stored orderId={} amount={} status={}", orderId, request.amount(), result.status());
			return result;
		});

		if (approval == null) {
			writeJson(exchange, 500, Map.of("orderId", orderId, "status", "ERROR", "reason", "PG_INTERNAL_ERROR"));
			return;
		}
		if (!approval.orderId().equals(orderId) || approval.amount() != request.amount()) {
			writeJson(exchange, 409, Map.of("code", "IDEMPOTENCY_CONFLICT",
					"message", "같은 멱등성 키로 다른 주문이나 금액을 요청할 수 없습니다."));
			return;
		}
		if ("DECLINED".equals(approval.status())) {
			writeJson(exchange, 422, approval);
			return;
		}

		if (newlyExecuted.get() && orderId.startsWith("delay-") && delayedApprovalWait.toMillis() > 0) {
			log.debug("FakePG delaying response orderId={} delayMs={}", orderId, delayedApprovalWait.toMillis());
			try {
				Thread.sleep(delayedApprovalWait.toMillis());
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			}
		}

		try {
			writeJson(exchange, 200, approval);
			log.debug("FakePG response sent orderId={} status=APPROVED", orderId);
		}
		catch (IOException e) {
			log.warn("FakePG response send failed (client likely timed out) orderId={} cause={}",
					orderId, e.getMessage());
		}
	}

	private void handleLookup(HttpExchange exchange, String orderId) throws IOException {
		lookupCallCounts.computeIfAbsent(orderId, id -> new AtomicInteger()).incrementAndGet();
		FakePgApproval record = findApproval(orderId);
		if (record == null) {
			log.debug("FakePG lookup orderId={} status=NOT_FOUND", orderId);
			writeJson(exchange, 404, Map.of("orderId", orderId, "status", "NOT_FOUND"));
			return;
		}
		log.debug("FakePG lookup orderId={} status={}", orderId, record.status());
		writeJson(exchange, 200, record);
	}

	private void handleSettlements(HttpExchange exchange) throws IOException {
		try {
			if (!"GET".equals(exchange.getRequestMethod())
					|| !SETTLEMENTS_PATH.equals(exchange.getRequestURI().getRawPath())) {
				writeJson(exchange, 404, Map.of("code", "NOT_FOUND"));
				return;
			}
			String query = exchange.getRequestURI().getQuery();
			if (query == null || !query.matches("date=[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
				writeJson(exchange, 400, Map.of("code", "INVALID_DATE"));
				return;
			}
			SettlementDay day = new SettlementDay(LocalDate.parse(query.substring("date=".length())));
			Instant start = day.start().toInstant();
			Instant end = day.end().toInstant();
			var entries = approvals.values().stream()
					.filter(record -> "APPROVED".equals(record.approval().status())
							&& !record.recordedAt().isBefore(start) && record.recordedAt().isBefore(end))
					.map(record -> new PgSettlementEntry(record.approval().orderId(), record.approval().amount()))
					.sorted(Comparator.comparing(PgSettlementEntry::orderId))
					.toList();
			writeJson(exchange, 200, entries);
		}
		catch (DateTimeParseException e) {
			writeJson(exchange, 400, Map.of("code", "INVALID_DATE"));
		}
		finally {
			exchange.close();
		}
	}

	private void writeJson(HttpExchange exchange, int statusCode, Object body) throws IOException {
		byte[] bytes = objectMapper.writeValueAsBytes(body);
		exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
		exchange.sendResponseHeaders(statusCode, bytes.length);
		try (OutputStream os = exchange.getResponseBody()) {
			os.write(bytes);
		}
	}

	private void safeWriteJson(HttpExchange exchange, int statusCode, Object body) {
		try {
			writeJson(exchange, statusCode, body);
		}
		catch (IOException ignored) {
		}
	}

	@Override
	public void close() {
		server.stop(0);
		executor.shutdownNow();
	}

	public record ApprovalRequest(String orderId, long amount) {
	}

	public record FakePgApproval(String orderId, long amount, String status, String reason) {
	}

	private record RecordedApproval(FakePgApproval approval, Instant recordedAt) {
	}
}
