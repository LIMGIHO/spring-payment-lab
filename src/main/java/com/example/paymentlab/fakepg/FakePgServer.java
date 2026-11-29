package com.example.paymentlab.fakepg;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.util.UriUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * 4편 실습용 경량 HTTP 가상 PG 서버.
 * 승인 기록은 프로세스 메모리에만 저장되므로 서버를 재시작하면 초기화된다.
 */
public class FakePgServer implements AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(FakePgServer.class);
	private static final String APPROVALS_PATH = "/pg/approvals";

	private final ObjectMapper objectMapper = new ObjectMapper();
	private final Map<String, FakePgApproval> approvals = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<String, AtomicInteger> approvalCallCounts = new ConcurrentHashMap<>();
	private final Duration delayedApprovalWait;
	private final HttpServer server;
	private final ExecutorService executor;

	public FakePgServer(int port, Duration delayedApprovalWait) throws IOException {
		this.delayedApprovalWait = delayedApprovalWait;
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
		this.executor = Executors.newCachedThreadPool();
		this.server.setExecutor(this.executor);
		this.server.createContext(APPROVALS_PATH, this::handleApprovals);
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
		return approvals.get(orderId);
	}

	public int getApprovalCallCount(String orderId) {
		AtomicInteger count = approvalCallCounts.get(orderId);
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
		if (orderId.startsWith("decline-")) {
			FakePgApproval declined = new FakePgApproval(orderId, request.amount(), "DECLINED", "LIMIT_EXCEEDED");
			approvals.put(orderId, declined);
			log.info("FakePG declined orderId={} amount={} reason={}", orderId, request.amount(), declined.reason());
			writeJson(exchange, 422, declined);
			return;
		}

		if (orderId.startsWith("error-")) {
			log.info("FakePG internal error simulated orderId={}", orderId);
			writeJson(exchange, 500, Map.of("orderId", orderId, "status", "ERROR", "reason", "PG_INTERNAL_ERROR"));
			return;
		}

		FakePgApproval approved = new FakePgApproval(orderId, request.amount(), "APPROVED", null);
		approvals.put(orderId, approved);
		log.info("FakePG approved & stored orderId={} amount={}", orderId, request.amount());

		if (orderId.startsWith("delay-") && !delayedApprovalWait.isZero() && !delayedApprovalWait.isNegative()) {
			log.info("FakePG delaying response orderId={} delayMs={}", orderId, delayedApprovalWait.toMillis());
			try {
				Thread.sleep(delayedApprovalWait.toMillis());
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			}
		}

		try {
			writeJson(exchange, 200, approved);
			log.info("FakePG response sent orderId={} status=APPROVED", orderId);
		}
		catch (IOException e) {
			log.warn("FakePG response send failed (client likely timed out) orderId={} cause={}",
					orderId, e.getMessage());
		}
	}

	private void handleLookup(HttpExchange exchange, String orderId) throws IOException {
		FakePgApproval record = approvals.get(orderId);
		if (record == null) {
			log.info("FakePG lookup orderId={} status=NOT_FOUND", orderId);
			writeJson(exchange, 404, Map.of("orderId", orderId, "status", "NOT_FOUND"));
			return;
		}
		log.info("FakePG lookup orderId={} status={}", orderId, record.status());
		writeJson(exchange, 200, record);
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
}
