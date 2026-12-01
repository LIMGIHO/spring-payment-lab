package com.example.paymentlab.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.example.paymentlab.PostgresTestContainerConfig;
import com.example.paymentlab.payment.api.PaymentRequest;
import com.example.paymentlab.payment.domain.Payment;
import com.example.paymentlab.payment.domain.PaymentStatus;
import com.example.paymentlab.payment.repository.OutboxRepository;
import com.example.paymentlab.payment.repository.PaymentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = "payment.relay.enabled=false")
@AutoConfigureMockMvc
@Import(PostgresTestContainerConfig.class)
class PaymentTransactionAndIdempotencyTest {

	@Autowired MockMvc mvc;
	@Autowired PaymentService service;
	@Autowired PaymentRepository payments;
	@Autowired TransactionTemplate transactions;
	@Autowired JdbcClient jdbc;
	@Autowired Clock clock;
	@MockitoSpyBean OutboxRepository outbox;

	@Test
	void samePendingOrderIsAcceptedAndAmountMismatchConflicts() throws Exception {
		submit("pending", 15000).andExpect(status().isAccepted());
		submit("pending", 15000).andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("PENDING"));
		submit("pending", 20000).andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("IDEMPOTENCY_AMOUNT_MISMATCH"));

		Payment payment = payments.findByOrderId("pending").orElseThrow();
		assertThat(jdbc.sql("SELECT idempotency_key FROM outbox WHERE payment_id = :id")
				.param("id", payment.getId()).query(String.class).single()).isEqualTo(payment.getIdempotencyKey());
		assertThat(UUID.fromString(payment.getIdempotencyKey())).isNotNull();
	}

	@Test
	void replaysFinalStatusesAndRejectsUncertainOrders() throws Exception {
		seed("approved", PaymentStatus.APPROVED);
		submit("approved", 15000).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
		seed("declined", PaymentStatus.DECLINED);
		submit("declined", 15000).andExpect(status().is(422)).andExpect(jsonPath("$.code").value("PG_DECLINED"));
		for (PaymentStatus persisted : new PaymentStatus[]{PaymentStatus.UNKNOWN, PaymentStatus.FAILED}) {
			seed(persisted.name(), persisted);
			submit(persisted.name(), 15000).andExpect(status().isConflict())
					.andExpect(jsonPath("$.status").value(persisted.name()))
					.andExpect(jsonPath("$.code").value("PAYMENT_NOT_RETRYABLE"));
		}
	}

	@Test
	void refusesAnAmbientTransaction() {
		assertThatThrownBy(() -> transactions.executeWithoutResult(
				status -> service.pay(new PaymentRequest("ambient", 15000))))
				.isInstanceOf(IllegalTransactionStateException.class);
		assertThat(payments.findByOrderId("ambient")).isEmpty();
	}

	@Test
	void rollsBackPaymentWhenOutboxInsertFails() {
		doThrow(new DataAccessResourceFailureException("outbox unavailable")).when(outbox).insertReady(any(), any());
		assertThatThrownBy(() -> service.pay(new PaymentRequest("rollback", 15000)))
				.isInstanceOf(DataAccessResourceFailureException.class);
		assertThat(payments.findByOrderId("rollback")).isEmpty();
		assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE order_id = 'rollback'")
				.query(Long.class).single()).isZero();
	}

	@Test
	void concurrentSubmissionsCreateOnePaymentAndOneOutboxEntry() throws Exception {
		var executor = Executors.newFixedThreadPool(2);
		var start = new CountDownLatch(1);
		try {
			var first = executor.submit(() -> {
				assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
				return service.pay(new PaymentRequest("concurrent", 15000));
			});
			var second = executor.submit(() -> {
				assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
				return service.pay(new PaymentRequest("concurrent", 15000));
			});
			start.countDown();
			assertThat(first.get(5, TimeUnit.SECONDS).status()).isEqualTo(PaymentStatus.PENDING);
			assertThat(second.get(5, TimeUnit.SECONDS).status()).isEqualTo(PaymentStatus.PENDING);
			assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE order_id = 'concurrent'")
					.query(Long.class).single()).isOne();
		}
		finally {
			executor.shutdownNow();
		}
	}

	private void seed(String orderId, PaymentStatus status) {
		Payment payment = Payment.pending(orderId, 15000, UUID.randomUUID().toString(), clock.instant());
		payment.markResult(status, clock.instant());
		payments.saveAndFlush(payment);
	}

	private ResultActions submit(String orderId, long amount) throws Exception {
		return mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON)
				.content("{\"orderId\":\"%s\",\"amount\":%d}".formatted(orderId, amount)));
	}
}
