package com.example.paymentlab.payment.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;

import com.example.paymentlab.PostgresTestContainerConfig;
import com.example.paymentlab.payment.repository.PaymentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestContainerConfig.class)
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

	@Autowired
	PaymentRepository paymentRepository;

	@BeforeEach
	void cleanUp() {
		paymentRepository.deleteAllInBatch();
	}

	@Test
	void returns503FailedWhenGatewayPortIsClosed() throws Exception {
		mockMvc.perform(post("/payments")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"conn-001\",\"amount\":15000}"))
				.andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.orderId").value("conn-001"))
				.andExpect(jsonPath("$.status").value("FAILED"))
				.andExpect(jsonPath("$.code").value("PG_CONNECTION_FAILED"));

		mockMvc.perform(get("/payments/{orderId}", "conn-001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.orderId").value("conn-001"))
				.andExpect(jsonPath("$.amount").value(15000))
				.andExpect(jsonPath("$.status").value("FAILED"));
	}
}
