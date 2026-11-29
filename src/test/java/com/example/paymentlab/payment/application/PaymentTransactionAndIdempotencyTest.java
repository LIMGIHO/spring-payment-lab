package com.example.paymentlab.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.example.paymentlab.PostgresTestContainerConfig;
import com.example.paymentlab.fakepg.FakePgServer;
import com.example.paymentlab.payment.api.PaymentRequest;
import com.example.paymentlab.payment.domain.Payment;
import com.example.paymentlab.payment.domain.PaymentStatus;
import com.example.paymentlab.payment.gateway.PaymentGateway;
import com.example.paymentlab.payment.repository.PaymentRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@AutoConfigureMockMvc
@Import({PostgresTestContainerConfig.class, PaymentTransactionAndIdempotencyTest.AntiPatternTestConfig.class})
class PaymentTransactionAndIdempotencyTest {

	private static FakePgServer fakePgServer;

	@BeforeAll
	static void startFakePg() throws IOException {
		fakePgServer = new FakePgServer(0, Duration.ofMillis(1200));
		fakePgServer.start();
	}

	@AfterAll
	static void stopFakePg() {
		if (fakePgServer != null) {
			fakePgServer.close();
		}
	}

	@DynamicPropertySource
	static void configureGateway(DynamicPropertyRegistry registry) {
		registry.add("payment.gateway.base-url", () -> fakePgServer.getBaseUrl());
		registry.add("payment.gateway.connect-timeout", () -> "300ms");
		registry.add("payment.gateway.read-timeout", () -> "600ms");
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class AntiPatternTestConfig {

		@Bean
		SingleTransactionAntiPatternService singleTransactionAntiPatternService(
				PaymentGateway paymentGateway,
				PaymentRepository paymentRepository
		) {
			return new SingleTransactionAntiPatternService(paymentGateway, paymentRepository);
		}

		@Bean
		InsertAfterPgAntiPatternService insertAfterPgAntiPatternService(
				PaymentGateway paymentGateway,
				PaymentRepository paymentRepository
		) {
			return new InsertAfterPgAntiPatternService(paymentGateway, paymentRepository);
		}
	}

	static class SingleTransactionAntiPatternService {

		private final PaymentGateway paymentGateway;
		private final PaymentRepository paymentRepository;

		SingleTransactionAntiPatternService(PaymentGateway paymentGateway, PaymentRepository paymentRepository) {
			this.paymentGateway = paymentGateway;
			this.paymentRepository = paymentRepository;
		}

		@Transactional
		public void payAndFailOnDbSave(PaymentRequest request) {
			Payment payment = Payment.pending(request.orderId(), request.amount(), Instant.now());
			paymentRepository.saveAndFlush(payment);

			PaymentStatus status = paymentGateway.approve(request);
			payment.markResult(status, Instant.now());
			paymentRepository.saveAndFlush(payment);

			throw new IllegalStateException("Simulated failure after PG approval inside @Transactional");
		}
	}

	static class InsertAfterPgAntiPatternService {

		private final PaymentGateway paymentGateway;
		private final PaymentRepository paymentRepository;

		InsertAfterPgAntiPatternService(PaymentGateway paymentGateway, PaymentRepository paymentRepository) {
			this.paymentGateway = paymentGateway;
			this.paymentRepository = paymentRepository;
		}

		public void payInsertingAfterPg(PaymentRequest request, CountDownLatch bothCalledPg) {
			PaymentStatus status;
			try {
				status = paymentGateway.approve(request);
			}
			finally {
				bothCalledPg.countDown();
			}
			try {
				if (!bothCalledPg.await(5, TimeUnit.SECONDS)) {
					throw new IllegalStateException("Timed out waiting for concurrent PG calls");
				}
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}

			Payment payment = Payment.pending(request.orderId(), request.amount(), Instant.now());
			payment.markResult(status, Instant.now());
			paymentRepository.saveAndFlush(payment);
		}
	}

	@Autowired
	MockMvc mockMvc;

	@MockitoSpyBean
	PaymentRepository paymentRepository;

	@Autowired
	PaymentService paymentService;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	SingleTransactionAntiPatternService singleTransactionAntiPatternService;

	@Autowired
	InsertAfterPgAntiPatternService insertAfterPgAntiPatternService;

	@BeforeEach
	void cleanUp() {
		reset(paymentRepository);
		paymentRepository.deleteAllInBatch();
	}

	@AfterEach
	void resetSpy() {
		reset(paymentRepository);
	}

	@Test
	void antiPattern1_singleTransactionRollbackLeavesPgApprovedAndAllowsDuplicateCharge() throws Exception {
		String orderId = "anti-single-tx-001";
		PaymentRequest request = new PaymentRequest(orderId, 15000);

		assertThatThrownBy(() -> singleTransactionAntiPatternService.payAndFailOnDbSave(request))
				.isInstanceOf(IllegalStateException.class);

		// DB는 롤백되어 404
		mockMvc.perform(get("/payments/{orderId}", orderId))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));

		// PG는 이미 승인됨
		assertThat(fakePgServer.findApproval(orderId)).isNotNull();
		assertThat(fakePgServer.findApproval(orderId).status()).isEqualTo("APPROVED");

		// DB에 기록이 없으므로 재요청 시 PG를 다시 호출해 중복 승인됨
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"" + orderId + "\",\"amount\":15000}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("APPROVED"));

		assertThat(fakePgServer.getApprovalCallCount(orderId)).isEqualTo(2);
	}

	@Test
	void antiPattern2_insertAfterPgAllowsConcurrentDuplicatePgCalls() throws Exception {
		String orderId = "anti-insert-after-001";
		PaymentRequest request = new PaymentRequest(orderId, 15000);
		CountDownLatch bothCalledPg = new CountDownLatch(2);

		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<?> f1 = executor.submit(() -> insertAfterPgAntiPatternService.payInsertingAfterPg(request, bothCalledPg));
			Future<?> f2 = executor.submit(() -> insertAfterPgAntiPatternService.payInsertingAfterPg(request, bothCalledPg));

			List<Throwable> errors = new ArrayList<>();
			for (Future<?> f : List.of(f1, f2)) {
				try {
					f.get(5, TimeUnit.SECONDS);
				}
				catch (Exception e) {
					errors.add(e.getCause() != null ? e.getCause() : e);
				}
			}

			assertThat(errors).hasSize(1);
			assertThat(errors.get(0)).isInstanceOf(DataIntegrityViolationException.class);
			assertThat(fakePgServer.getApprovalCallCount(orderId)).isEqualTo(2);
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	void persistsApprovedDeclinedAndTimeoutResultsAndSupportsLookup() throws Exception {
		// 1. APPROVED
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"order-persist-001\",\"amount\":15000}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("APPROVED"));

		mockMvc.perform(get("/payments/{orderId}", "order-persist-001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.orderId").value("order-persist-001"))
				.andExpect(jsonPath("$.amount").value(15000))
				.andExpect(jsonPath("$.status").value("APPROVED"))
				.andExpect(jsonPath("$.createdAt").isNotEmpty())
				.andExpect(jsonPath("$.updatedAt").isNotEmpty());

		// 2. DECLINED
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"decline-persist-001\",\"amount\":20000}"))
				.andExpect(status().is(422))
				.andExpect(jsonPath("$.status").value("DECLINED"));

		mockMvc.perform(get("/payments/{orderId}", "decline-persist-001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.amount").value(20000))
				.andExpect(jsonPath("$.status").value("DECLINED"));

		// 3. UNKNOWN (read timeout)
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"delay-persist-001\",\"amount\":30000}"))
				.andExpect(status().isGatewayTimeout())
				.andExpect(jsonPath("$.status").value("UNKNOWN"));

		mockMvc.perform(get("/payments/{orderId}", "delay-persist-001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.amount").value(30000))
				.andExpect(jsonPath("$.status").value("UNKNOWN"));

		// 4. NOT FOUND
		mockMvc.perform(get("/payments/{orderId}", "missing-order-999"))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.orderId").value("missing-order-999"))
				.andExpect(jsonPath("$.status").value("FAILED"))
				.andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));
	}

	@Test
	void returns500AndLeavesPendingWhenTx2FailsAndBlocksRetry() throws Exception {
		String orderId = "order-tx2-fail-001";
		doThrow(new DataAccessResourceFailureException("Simulated TX2 DB failure"))
				.when(paymentRepository).findById(anyLong());

		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"" + orderId + "\",\"amount\":15000}"))
				.andExpect(status().isInternalServerError())
				.andExpect(jsonPath("$.orderId").value(orderId))
				.andExpect(jsonPath("$.status").value("UNKNOWN"))
				.andExpect(jsonPath("$.code").value("PAYMENT_RESULT_PERSISTENCE_FAILED"));

		reset(paymentRepository);

		mockMvc.perform(get("/payments/{orderId}", orderId))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("PENDING"));

		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"" + orderId + "\",\"amount\":15000}"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.orderId").value(orderId))
				.andExpect(jsonPath("$.status").value("PENDING"))
				.andExpect(jsonPath("$.code").value("PAYMENT_NOT_RETRYABLE"));

		assertThat(fakePgServer.getApprovalCallCount(orderId)).isEqualTo(1);
	}

	@Test
	void concurrentSameOrderIdReservesOnceAndRejectsSecondWith409Pending() throws Exception {
		String orderId = "delay-concurrent-001";
		ExecutorService executor = Executors.newFixedThreadPool(2);
		CountDownLatch startGate = new CountDownLatch(1);
		try {
			Future<MvcResult> f1 = executor.submit(() -> {
				startGate.await();
				return mockMvc.perform(post("/payments")
								.contentType(MediaType.APPLICATION_JSON)
								.content("{\"orderId\":\"" + orderId + "\",\"amount\":15000}"))
						.andReturn();
			});
			Future<MvcResult> f2 = executor.submit(() -> {
				startGate.await();
				return mockMvc.perform(post("/payments")
								.contentType(MediaType.APPLICATION_JSON)
								.content("{\"orderId\":\"" + orderId + "\",\"amount\":15000}"))
						.andReturn();
			});

			startGate.countDown();
			MvcResult r1 = f1.get(5, TimeUnit.SECONDS);
			MvcResult r2 = f2.get(5, TimeUnit.SECONDS);

			List<Integer> statuses = List.of(r1.getResponse().getStatus(), r2.getResponse().getStatus());
			assertThat(statuses).containsExactlyInAnyOrder(504, 409);

			MvcResult conflictResult = r1.getResponse().getStatus() == 409 ? r1 : r2;
			String conflictBody = conflictResult.getResponse().getContentAsString();
			assertThat(conflictBody).contains("PAYMENT_NOT_RETRYABLE");
			assertThat(conflictBody).containsAnyOf("\"status\":\"PENDING\"", "\"status\":\"UNKNOWN\"");

			assertThat(fakePgServer.getApprovalCallCount(orderId)).isEqualTo(1);
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	void enforcesDuplicateOrderRetryPolicy() throws Exception {
		// 1. APPROVED: 같은 금액 재요청 -> 200, 다른 금액 -> 409 IDEMPOTENCY_AMOUNT_MISMATCH
		String approvedId = "order-idem-approved-001";
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"" + approvedId + "\",\"amount\":15000}"))
				.andExpect(status().isOk());

		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"" + approvedId + "\",\"amount\":20000}"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.orderId").value(approvedId))
				.andExpect(jsonPath("$.status").value("APPROVED"))
				.andExpect(jsonPath("$.code").value("IDEMPOTENCY_AMOUNT_MISMATCH"));

		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"" + approvedId + "\",\"amount\":15000}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.orderId").value(approvedId))
				.andExpect(jsonPath("$.status").value("APPROVED"));

		assertThat(fakePgServer.getApprovalCallCount(approvedId)).isEqualTo(1);

		// 2. DECLINED: 같은 금액 재요청 -> 422 DECLINED, PG 재호출 없음
		String declinedId = "decline-idem-001";
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"" + declinedId + "\",\"amount\":15000}"))
				.andExpect(status().is(422))
				.andExpect(jsonPath("$.status").value("DECLINED"));

		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"" + declinedId + "\",\"amount\":15000}"))
				.andExpect(status().is(422))
				.andExpect(jsonPath("$.status").value("DECLINED"))
				.andExpect(jsonPath("$.code").value("PG_DECLINED"));

		assertThat(fakePgServer.getApprovalCallCount(declinedId)).isEqualTo(1);

		// 3. UNKNOWN: 같은 금액 재요청 -> 409 PAYMENT_NOT_RETRYABLE (UNKNOWN), PG 재호출 없음
		String unknownId = "delay-idem-001";
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"" + unknownId + "\",\"amount\":15000}"))
				.andExpect(status().isGatewayTimeout())
				.andExpect(jsonPath("$.status").value("UNKNOWN"));

		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"" + unknownId + "\",\"amount\":15000}"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.orderId").value(unknownId))
				.andExpect(jsonPath("$.status").value("UNKNOWN"))
				.andExpect(jsonPath("$.code").value("PAYMENT_NOT_RETRYABLE"));

		assertThat(fakePgServer.getApprovalCallCount(unknownId)).isEqualTo(1);

		// 4. FAILED: 같은 금액 재요청 -> 409 PAYMENT_NOT_RETRYABLE (FAILED)
		String failedId = "failed-idem-001";
		Payment failedPayment = Payment.pending(failedId, 15000, Instant.now());
		failedPayment.markResult(PaymentStatus.FAILED, Instant.now());
		paymentRepository.saveAndFlush(failedPayment);

		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"" + failedId + "\",\"amount\":15000}"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.orderId").value(failedId))
				.andExpect(jsonPath("$.status").value("FAILED"))
				.andExpect(jsonPath("$.code").value("PAYMENT_NOT_RETRYABLE"));
	}

	@Test
	void rejectsCallingPayInsideOuterTransactionDueToPropagationNever() {
		PaymentRequest request = new PaymentRequest("order-outer-tx-001", 15000);

		assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> paymentService.pay(request)))
				.isInstanceOf(IllegalTransactionStateException.class);
	}
}
