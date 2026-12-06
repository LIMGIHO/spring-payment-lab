package com.example.paymentlab.payment.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.LocalDate;

import com.example.paymentlab.ClockTestConfig;
import com.example.paymentlab.ClockTestConfig.MutableClock;
import com.example.paymentlab.PostgresTestContainerConfig;
import com.example.paymentlab.payment.application.PaymentRelay;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = "payment.relay.enabled=false")
@AutoConfigureMockMvc
@Import({PostgresTestContainerConfig.class, ClockTestConfig.class})
class PaymentApiConnectionFailureTest {

	private static int closedPort() {
		try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			return socket.getLocalPort();
		}
		catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	@DynamicPropertySource
	static void configureClosedGateway(DynamicPropertyRegistry registry) {
		registry.add("payment.gateway.base-url", () -> "http://127.0.0.1:" + closedPort());
		registry.add("payment.gateway.connect-timeout", () -> "300ms");
		registry.add("payment.gateway.read-timeout", () -> "600ms");
	}

	@Autowired
	MockMvc mockMvc;

	@Autowired PaymentRelay relay;
	@Autowired MutableClock clock;
	@Autowired JdbcClient jdbc;

	@Test
	void rollsBackSettlementWhenPgIsUnreachable() throws Exception {
		jdbc.sql("""
				INSERT INTO payments (order_id, amount, idempotency_key, status, created_at, updated_at)
				VALUES ('settlement-conn-001', 500, 'settlement-conn-001', 'APPROVED',
				        TIMESTAMPTZ '2026-01-10 00:00:00+09', TIMESTAMPTZ '2026-01-10 00:00:00+09')
				""").update();

		mockMvc.perform(post("/settlements/2026-01-10"))
				.andExpect(status().isBadGateway());

		assertThat(jdbc.sql("SELECT settlement_date FROM settlement_batches WHERE settlement_date = DATE '2026-01-10'")
				.query(LocalDate.class).list()).isEmpty();
		assertThat(jdbc.sql("SELECT order_id FROM settlement_items WHERE order_id = 'settlement-conn-001'")
				.query(String.class).list()).isEmpty();
	}

	@Test
	void retriesClosedPortAndFailsOnlyAtLimit() throws Exception {
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"conn-001\",\"amount\":15000}"))
				.andExpect(status().isAccepted())
				.andExpect(jsonPath("$.status").value("PENDING"));

		for (int attempt = 1; attempt <= 5; attempt++) {
			assertThat(relay.runOnce()).isTrue();
			assertThat(relay.runOnce()).isFalse();
			if (attempt < 5) {
				mockMvc.perform(get("/payments/{orderId}", "conn-001"))
						.andExpect(jsonPath("$.status").value("PENDING"));
				clock.advance(Duration.ofSeconds(1));
			}
		}
		assertThat(jdbc.sql("SELECT status FROM outbox WHERE order_id = 'conn-001'")
				.query(String.class).single()).isEqualTo("FAILED");
		assertThat(jdbc.sql("SELECT error_code FROM pg_history WHERE order_id = 'conn-001'")
				.query(String.class).list()).containsExactlyElementsOf(
						java.util.Collections.nCopies(5, "PG_CONNECTION_FAILED"));

		mockMvc.perform(get("/payments/{orderId}", "conn-001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.orderId").value("conn-001"))
				.andExpect(jsonPath("$.amount").value(15000))
				.andExpect(jsonPath("$.status").value("FAILED"));
	}
}
