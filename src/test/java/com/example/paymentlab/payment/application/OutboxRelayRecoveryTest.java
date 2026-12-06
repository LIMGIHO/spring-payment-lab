package com.example.paymentlab.payment.application;

import static com.example.paymentlab.payment.domain.PaymentStatus.APPROVED;
import static com.example.paymentlab.payment.domain.PaymentStatus.PENDING;
import static com.example.paymentlab.payment.domain.PaymentStatus.UNKNOWN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import com.example.paymentlab.ClockTestConfig;
import com.example.paymentlab.ClockTestConfig.MutableClock;
import com.example.paymentlab.PostgresTestContainerConfig;
import com.example.paymentlab.fakepg.FakePgServer;
import com.example.paymentlab.payment.api.PaymentRequest;
import com.example.paymentlab.payment.domain.PaymentStatus;
import com.example.paymentlab.payment.gateway.PaymentGateway;
import com.example.paymentlab.payment.gateway.PaymentGatewayErrorCode;
import com.example.paymentlab.payment.gateway.PaymentGatewayException;
import com.example.paymentlab.payment.repository.OutboxRepository;
import com.example.paymentlab.payment.repository.PaymentRepository;
import com.example.paymentlab.payment.repository.PgHistoryRepository;
import com.example.paymentlab.payment.repository.PgHistoryRepository.PgAction;
import com.example.paymentlab.payment.repository.PgHistoryRepository.Result;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@SpringBootTest(properties = {"payment.relay.enabled=false", "payment.relay.max-attempts=3",
		"payment.gateway.read-timeout=800ms"})
@Import({PostgresTestContainerConfig.class, ClockTestConfig.class})
class OutboxRelayRecoveryTest {

	private static FakePgServer fakePg;

	@BeforeAll
	static void startFakePg() throws IOException {
		fakePg = new FakePgServer(0, Duration.ofMillis(1600));
		fakePg.start();
	}

	@AfterAll
	static void stopFakePg() {
		fakePg.close();
	}

	@DynamicPropertySource
	static void gatewayUrl(DynamicPropertyRegistry properties) {
		properties.add("payment.gateway.base-url", () -> fakePg.getBaseUrl());
	}

	@Autowired PaymentService service;
	@Autowired PaymentRelay relay;
	@Autowired PaymentRepository payments;
	@Autowired OutboxRepository outbox;
	@Autowired TransactionTemplate transactions;
	@Autowired MutableClock clock;
	@Autowired JdbcClient jdbc;
	@MockitoSpyBean PgHistoryRepository history;
	@MockitoSpyBean PaymentGateway gateway;

	@BeforeEach
	void clearDatabase() {
		jdbc.sql("""
				TRUNCATE reconciliation_discrepancies, settlement_items, settlement_batches, pg_history, outbox, payments
				""").update();
	}

	@Test
	void processesCommittedSubmissionAfterStoppingBeforePgCall() {
		String orderId = "before-call";
		submit(orderId);
		assertThat(paymentStatus(orderId)).isEqualTo(PENDING);
		assertThat(outboxStatus(orderId)).isEqualTo("READY");
		assertThat(fakePg.getApprovalCallCount(orderId)).isZero();

		assertThat(relay.runOnce()).isTrue();
		assertApprovedViaSinglePost(orderId);
		assertThat(fakePg.getLookupCallCount(orderId)).isZero();
	}

	@Test
	void recoversPgApprovalByLookupAfterResultTransactionRollsBack() {
		String orderId = "result-rollback";
		submit(orderId);
		doThrow(new DataAccessResourceFailureException("TX-B failure"))
				.doCallRealMethod()
				.when(history).finish(anyLong(), eq(Result.APPROVED), isNull(), isNull(), any());

		assertThatThrownBy(relay::runOnce).isInstanceOf(DataAccessResourceFailureException.class);
		assertThat(outboxStatus(orderId)).isEqualTo("IN_FLIGHT");
		assertThat(historyEvents(orderId)).containsExactly("APPROVE:ATTEMPTING");
		assertThat(paymentStatus(orderId)).isEqualTo(PENDING);
		assertThat(fakePg.getExecutedApprovalCount(orderId)).isOne();
		assertThat(relay.runOnce()).isFalse();

		expireLease();
		assertThat(relay.runOnce()).isTrue();
		assertApprovedViaSinglePost(orderId);
		assertThat(fakePg.getLookupCallCount(orderId)).isOne();
		assertThat(historyEvents(orderId)).containsExactly("APPROVE:ATTEMPTING", "LOOKUP:APPROVED");
	}

	@Test
	void resolvesUnknownApprovalThroughLookup() {
		String orderId = "delay-recovery";
		submit(orderId);
		assertThat(relay.runOnce()).isTrue();
		assertThat(paymentStatus(orderId)).isEqualTo(UNKNOWN);
		assertThat(historyEvents(orderId)).containsExactly("APPROVE:UNKNOWN");

		clock.advance(Duration.ofSeconds(1));
		assertThat(relay.runOnce()).isTrue();
		assertApprovedViaSinglePost(orderId);
		assertThat(fakePg.getLookupCallCount(orderId)).isOne();
	}

	@Test
	void usesOriginalKeyWhenLookupFindsNoApproval() {
		String orderId = "not-found-first";
		submit(orderId);

		transactions.executeWithoutResult(status -> {
			var entry = outbox.lockNext(clock.instant()).orElseThrow();
			long attemptId = history.insertAttempt(entry, PgAction.APPROVE, clock.instant());
			outbox.claim(entry.id(), attemptId, clock.instant().plusSeconds(10), clock.instant());
		});

		expireLease();
		assertThat(relay.runOnce()).isTrue();
		assertThat(historyEvents(orderId)).containsExactly("APPROVE:ATTEMPTING", "LOOKUP:NOT_FOUND");
		assertThat(fakePg.getApprovalCallCount(orderId)).isZero();

		String key = payments.findByOrderId(orderId).orElseThrow().getIdempotencyKey();
		doAnswer(call -> {
			assertThat(call.<String>getArgument(1)).isEqualTo(key);
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			return call.callRealMethod();
		}).when(gateway).approve(eq(new PaymentRequest(orderId, 15000)), anyString());

		assertThat(relay.runOnce()).isTrue();
		assertApprovedViaSinglePost(orderId);
		assertThat(historyEvents(orderId)).containsExactly("APPROVE:ATTEMPTING", "LOOKUP:NOT_FOUND", "APPROVE:APPROVED");
	}

	@Test
	void exhaustedLookupFailuresWithUncertainHistoryRequireManualReview() {
		String orderId = "delay-manual-review";
		submit(orderId);
		doThrow(gatewayError(orderId, PaymentGatewayErrorCode.PG_COMMUNICATION_ERROR),
				gatewayError(orderId, PaymentGatewayErrorCode.PG_CONNECTION_FAILED))
				.when(gateway).lookup(orderId);

		assertThat(relay.runOnce()).isTrue();
		for (int retry = 0; retry < 2; retry++) {
			clock.advance(Duration.ofSeconds(1));
			assertThat(relay.runOnce()).isTrue();
		}
		assertThat(paymentStatus(orderId)).isEqualTo(UNKNOWN);
		assertThat(outboxStatus(orderId)).isEqualTo("MANUAL_REVIEW");
		assertThat(historyEvents(orderId)).containsExactly("APPROVE:UNKNOWN", "LOOKUP:UNKNOWN", "LOOKUP:FAILED");
		assertThat(fakePg.getExecutedApprovalCount(orderId)).isOne();
		expireLease();
		assertThat(relay.runOnce()).isFalse();
	}

	@Test
	void exhaustedNotFoundWithUncertainHistoryRequiresManualReview() {
		String orderId = "error-not-found-limit";
		submit(orderId);
		assertThat(relay.runOnce()).isTrue();
		clock.advance(Duration.ofSeconds(1));
		doThrow(gatewayError(orderId, PaymentGatewayErrorCode.PG_COMMUNICATION_ERROR))
				.doCallRealMethod().when(gateway).lookup(orderId);
		assertThat(relay.runOnce()).isTrue();
		clock.advance(Duration.ofSeconds(1));
		assertThat(relay.runOnce()).isTrue();

		assertThat(historyEvents(orderId)).containsExactly("APPROVE:UNKNOWN", "LOOKUP:UNKNOWN", "LOOKUP:NOT_FOUND");
		assertThat(paymentStatus(orderId)).isEqualTo(UNKNOWN);
		assertThat(outboxStatus(orderId)).isEqualTo("MANUAL_REVIEW");
	}

	@Test
	void keepsLookingUpAfterLookupConnectionFailure() {
		String orderId = "delay-lookup-connect-fail";
		submit(orderId);
		doThrow(gatewayError(orderId, PaymentGatewayErrorCode.PG_CONNECTION_FAILED))
				.doCallRealMethod()
				.when(gateway).lookup(orderId);

		assertThat(relay.runOnce()).isTrue();
		clock.advance(Duration.ofSeconds(1));
		assertThat(relay.runOnce()).isTrue();
		clock.advance(Duration.ofSeconds(1));
		assertThat(relay.runOnce()).isTrue();

		assertApprovedViaSinglePost(orderId);
		assertThat(historyEvents(orderId)).containsExactly("APPROVE:UNKNOWN", "LOOKUP:FAILED", "LOOKUP:APPROVED");
		assertThat(fakePg.getLookupCallCount(orderId)).isOne();
	}

	@Test
	void stopsCallingPgAfterRepeatedResultTransactionRollbacksReachLimit() {
		String orderId = "txb-rollback-limit";
		submit(orderId);
		doThrow(new DataAccessResourceFailureException("TX-B failure"))
				.when(history).finish(anyLong(), any(), any(), any(), any());

		for (int i = 0; i < 3; i++) {
			assertThatThrownBy(relay::runOnce).isInstanceOf(DataAccessResourceFailureException.class);
			expireLease();
		}

		assertThat(relay.runOnce()).isTrue();
		assertThat(paymentStatus(orderId)).isEqualTo(UNKNOWN);
		assertThat(outboxStatus(orderId)).isEqualTo("MANUAL_REVIEW");
		assertThat(fakePg.getApprovalCallCount(orderId)).isOne();
		assertThat(fakePg.getLookupCallCount(orderId)).isEqualTo(2);
		assertThat(relay.runOnce()).isFalse();
	}

	@Test
	void rejectsZombieCompletionAfterAnotherWorkerObtainsNewFence() throws Exception {
		String orderId = "zombie";
		submit(orderId);
		var approvedAtPg = new CountDownLatch(1);
		var letZombieComplete = new CountDownLatch(1);
		doAnswer(call -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			PaymentStatus approved = (PaymentStatus) call.callRealMethod();
			approvedAtPg.countDown();
			if (!letZombieComplete.await(10, TimeUnit.SECONDS)) {
				throw new IllegalStateException("Zombie worker was not released");
			}
			return approved;
		}).when(gateway).approve(eq(new PaymentRequest(orderId, 15000)), anyString());

		var worker = Executors.newSingleThreadExecutor();
		try {
			var zombie = worker.submit(relay::runOnce);
			assertThat(approvedAtPg.await(5, TimeUnit.SECONDS)).isTrue();
			expireLease();
			assertThat(relay.runOnce()).isTrue();
			assertThat(jdbc.sql("SELECT fencing_token FROM outbox WHERE order_id = :id")
					.param("id", orderId).query(Long.class).single()).isEqualTo(2L);
			letZombieComplete.countDown();
			assertThat(zombie.get(5, TimeUnit.SECONDS)).isTrue();
			assertApprovedViaSinglePost(orderId);
			assertThat(historyEvents(orderId)).containsExactly("APPROVE:ATTEMPTING", "LOOKUP:APPROVED");
		}
		finally {
			letZombieComplete.countDown();
			worker.shutdownNow();
		}
	}

	@Test
	void twoRelaysConcurrentlyProcessEveryOrderExactlyOnce() throws Exception {
		var orderIds = IntStream.range(0, 12).mapToObj(index -> "parallel-" + index).toList();
		orderIds.forEach(this::submit);
		var executor = Executors.newFixedThreadPool(2);
		var bothCallingPg = new CountDownLatch(2);
		doAnswer(call -> {
			bothCallingPg.countDown();
			if (!bothCallingPg.await(5, TimeUnit.SECONDS)) {
				throw new IllegalStateException("Relays did not reach PG concurrently");
			}
			return call.callRealMethod();
		}).when(gateway).approve(any(), anyString());

		try {
			var first = executor.submit(this::drain);
			var second = executor.submit(this::drain);
			assertThat(first.get(10, TimeUnit.SECONDS)).isPositive();
			assertThat(second.get(10, TimeUnit.SECONDS)).isPositive();
		}
		finally {
			executor.shutdownNow();
		}
		orderIds.forEach(this::assertApprovedViaSinglePost);
	}

	@Test
	void relaySkipsAnOutboxRowLockedByAnotherTransaction() throws Exception {
		submit("locked-first");
		submit("unlocked-second");
		var worker = Executors.newSingleThreadExecutor();
		try {
			transactions.executeWithoutResult(status -> {
				assertThat(outbox.lockNext(clock.instant()).orElseThrow().orderId()).isEqualTo("locked-first");
				var processed = worker.submit(relay::runOnce);
				assertThat(processed).succeedsWithin(Duration.ofSeconds(5)).isEqualTo(true);
				assertApprovedViaSinglePost("unlocked-second");
				assertThat(paymentStatus("locked-first")).isEqualTo(PENDING);
			});
			assertThat(relay.runOnce()).isTrue();
			assertApprovedViaSinglePost("locked-first");
		}
		finally {
			worker.shutdownNow();
		}
	}

	@Test
	void fakePgDeduplicatesConcurrentRequestsAndRejectsConflictingPayload() throws Exception {
		String orderId = "delay-duplicate-pg";
		RestClient client = RestClient.create(fakePg.getBaseUrl());
		var start = new CountDownLatch(1);
		var executor = Executors.newFixedThreadPool(2);
		try {
			var first = executor.submit(() -> postAfter(start, client, orderId));
			var second = executor.submit(() -> postAfter(start, client, orderId));
			start.countDown();
			assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(200);
			assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(200);
			assertThat(fakePg.getApprovalCallCount(orderId)).isEqualTo(2);
			assertThat(fakePg.getExecutedApprovalCount(orderId)).isOne();
			assertThatThrownBy(() -> client.post().uri("/pg/approvals")
					.header("Idempotency-Key", "same-key").body(new PaymentRequest(orderId, 20000))
					.retrieve().toBodilessEntity())
					.isInstanceOfSatisfying(RestClientResponseException.class, error -> {
						assertThat(error.getStatusCode().value()).isEqualTo(409);
						assertThat(error.getResponseBodyAsString()).contains("IDEMPOTENCY_CONFLICT");
					});
		}
		finally {
			executor.shutdownNow();
		}
	}

	private static int postAfter(CountDownLatch start, RestClient client, String orderId) throws InterruptedException {
		if (!start.await(5, TimeUnit.SECONDS)) {
			throw new IllegalStateException("Concurrent requests were not started");
		}
		return client.post().uri("/pg/approvals").header("Idempotency-Key", "same-key")
				.body(new PaymentRequest(orderId, 15000)).retrieve().toBodilessEntity().getStatusCode().value();
	}

	private int drain() {
		int processed = 0;
		while (relay.runOnce()) {
			processed++;
		}
		return processed;
	}

	private void submit(String orderId) {
		assertThat(service.pay(new PaymentRequest(orderId, 15000)).status()).isEqualTo(PENDING);
	}

	private void expireLease() {
		clock.advance(Duration.ofSeconds(11));
	}

	private void assertApprovedViaSinglePost(String orderId) {
		assertThat(paymentStatus(orderId)).isEqualTo(APPROVED);
		assertThat(outboxStatus(orderId)).isEqualTo("COMPLETED");
		assertThat(fakePg.getApprovalCallCount(orderId)).isOne();
		assertThat(fakePg.getExecutedApprovalCount(orderId)).isOne();
	}

	private PaymentStatus paymentStatus(String orderId) {
		return payments.findByOrderId(orderId).orElseThrow().getStatus();
	}

	private String outboxStatus(String orderId) {
		return jdbc.sql("SELECT status FROM outbox WHERE order_id = :id")
				.param("id", orderId).query(String.class).single();
	}

	private List<String> historyEvents(String orderId) {
		return jdbc.sql("SELECT action || ':' || status FROM pg_history WHERE order_id = :id ORDER BY id")
				.param("id", orderId).query(String.class).list();
	}

	private static PaymentGatewayException gatewayError(String orderId, PaymentGatewayErrorCode code) {
		return new PaymentGatewayException(orderId, code, "simulated lookup failure", null);
	}
}
