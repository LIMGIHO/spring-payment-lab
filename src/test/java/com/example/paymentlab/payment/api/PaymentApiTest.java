package com.example.paymentlab.payment.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.time.Duration;

import com.example.paymentlab.PostgresTestContainerConfig;
import com.example.paymentlab.fakepg.FakePgServer;
import com.example.paymentlab.payment.repository.PaymentRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestClient;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestContainerConfig.class)
class PaymentApiTest {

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

	@Autowired
	MockMvc mockMvc;

	@Autowired
	PaymentRepository paymentRepository;

	@BeforeEach
	void cleanUp() {
		paymentRepository.deleteAllInBatch();
	}

	@Test
	void approvesPayment() throws Exception {
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"order-001\",\"amount\":15000}"))
				.andExpect(status().isOk())
				.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
				.andExpect(jsonPath("$.orderId").value("order-001"))
				.andExpect(jsonPath("$.status").value("APPROVED"));

		assertThat(fakePgServer.findApproval("order-001")).isNotNull();
		assertThat(fakePgServer.findApproval("order-001").status()).isEqualTo("APPROVED");
	}

	@Test
	void rejectsBlankOrderIdAndNonPositiveAmount() throws Exception {
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\" \",\"amount\":15000}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.status").value("FAILED"))
				.andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"order-bad\",\"amount\":0}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.status").value("FAILED"))
				.andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
	}

	@Test
	void returns422DeclinedWhenPgDeclines() throws Exception {
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"decline-001\",\"amount\":15000}"))
				.andExpect(status().is(422))
				.andExpect(jsonPath("$.orderId").value("decline-001"))
				.andExpect(jsonPath("$.status").value("DECLINED"))
				.andExpect(jsonPath("$.code").value("PG_DECLINED"));

		assertThat(fakePgServer.findApproval("decline-001")).isNotNull();
		assertThat(fakePgServer.findApproval("decline-001").status()).isEqualTo("DECLINED");
	}

	@Test
	void returns504UnknownOnReadTimeoutWhilePgAlreadyApproved() throws Exception {
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"delay-001\",\"amount\":15000}"))
				.andExpect(status().isGatewayTimeout())
				.andExpect(jsonPath("$.orderId").value("delay-001"))
				.andExpect(jsonPath("$.status").value("UNKNOWN"))
				.andExpect(jsonPath("$.code").value("PG_READ_TIMEOUT"));

		FakePgServer.FakePgApproval lookup = RestClient.create(fakePgServer.getBaseUrl())
				.get()
				.uri("/pg/approvals/{orderId}", "delay-001")
				.retrieve()
				.body(FakePgServer.FakePgApproval.class);

		assertThat(lookup).isNotNull();
		assertThat(lookup.orderId()).isEqualTo("delay-001");
		assertThat(lookup.status()).isEqualTo("APPROVED");
	}

	@Test
	void returns502UnknownWhenPgReturnsInternalServerError() throws Exception {
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"error-001\",\"amount\":15000}"))
				.andExpect(status().isBadGateway())
				.andExpect(jsonPath("$.orderId").value("error-001"))
				.andExpect(jsonPath("$.status").value("UNKNOWN"))
				.andExpect(jsonPath("$.code").value("PG_COMMUNICATION_ERROR"));
	}

	@Test
	void looksUpOrderIdContainingPlusSign() throws Exception {
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"order+plus-001\",\"amount\":15000}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.orderId").value("order+plus-001"))
				.andExpect(jsonPath("$.status").value("APPROVED"));

		ResponseEntity<FakePgServer.FakePgApproval> response = RestClient.create(fakePgServer.getBaseUrl())
				.get()
				.uri("/pg/approvals/{orderId}", "order+plus-001")
				.retrieve()
				.toEntity(FakePgServer.FakePgApproval.class);

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertThat(response.getBody()).isNotNull();
		assertThat(response.getBody().orderId()).isEqualTo("order+plus-001");
		assertThat(response.getBody().status()).isEqualTo("APPROVED");
	}
}
