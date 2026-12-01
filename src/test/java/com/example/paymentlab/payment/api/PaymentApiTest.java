package com.example.paymentlab.payment.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.time.Duration;

import com.example.paymentlab.ClockTestConfig;
import com.example.paymentlab.ClockTestConfig.MutableClock;
import com.example.paymentlab.PostgresTestContainerConfig;
import com.example.paymentlab.fakepg.FakePgServer;
import com.example.paymentlab.payment.application.PaymentRelay;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest(properties = "payment.relay.enabled=false")
@AutoConfigureMockMvc
@Import({PostgresTestContainerConfig.class, ClockTestConfig.class})
class PaymentApiTest {

	private static FakePgServer fakePgServer;

	@BeforeAll
	static void startFakePg() throws IOException {
		fakePgServer = new FakePgServer(0, Duration.ofMillis(1600));
		fakePgServer.start();
	}

	@AfterAll
	static void stopFakePg() {
		fakePgServer.close();
	}

	@DynamicPropertySource
	static void configureGateway(DynamicPropertyRegistry registry) {
		registry.add("payment.gateway.base-url", () -> fakePgServer.getBaseUrl());
		registry.add("payment.gateway.read-timeout", () -> "800ms");
	}

	@Autowired MockMvc mvc;
	@Autowired PaymentRelay relay;
	@Autowired MutableClock clock;

	@Test
	void acceptsAndApprovesPayment() throws Exception {
		accept("order-001");
		assertThat(fakePgServer.getApprovalCallCount("order-001")).isZero();
		assertThat(relay.runOnce()).isTrue();
		assertStatus("order-001", "APPROVED");
	}

	@Test
	void acceptsAndDeclinesPayment() throws Exception {
		accept("decline-001");
		assertThat(relay.runOnce()).isTrue();
		assertStatus("decline-001", "DECLINED");
	}

	@Test
	void exposesUnknownAndThenRecoversWithLookup() throws Exception {
		accept("delay-001");
		assertThat(relay.runOnce()).isTrue();
		assertStatus("delay-001", "UNKNOWN");

		clock.advance(Duration.ofSeconds(1));
		assertThat(relay.runOnce()).isTrue();
		assertStatus("delay-001", "APPROVED");
		assertThat(fakePgServer.getApprovalCallCount("delay-001")).isOne();
		assertThat(fakePgServer.getLookupCallCount("delay-001")).isOne();
	}

	@Test
	void rejectsInvalidInput() throws Exception {
		submit(" ", 15000).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		submit("order-bad", 0).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
	}

	@Test
	void missingOrderReturns404() throws Exception {
		mvc.perform(get("/payments/{orderId}", "missing")).andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));
	}

	private void accept(String orderId) throws Exception {
		submit(orderId, 15000).andExpect(status().isAccepted())
				.andExpect(header().string("Location", "/payments/" + orderId))
				.andExpect(jsonPath("$.status").value("PENDING"));
	}

	private ResultActions submit(String orderId, long amount) throws Exception {
		return mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON)
				.content("{\"orderId\":\"%s\",\"amount\":%d}".formatted(orderId, amount)));
	}

	private void assertStatus(String orderId, String statusValue) throws Exception {
		mvc.perform(get("/payments/{orderId}", orderId))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.orderId").value(orderId))
				.andExpect(jsonPath("$.amount").value(15000))
				.andExpect(jsonPath("$.status").value(statusValue));
	}
}
