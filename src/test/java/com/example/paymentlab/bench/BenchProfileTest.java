package com.example.paymentlab.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Duration;

import com.example.paymentlab.PostgresTestContainerConfig;
import com.example.paymentlab.fakepg.FakePgServer;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@ActiveProfiles("bench")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = {"payment.bench.metrics-port=0", "payment.relay.enabled=false"})
@AutoConfigureMockMvc
@Import(PostgresTestContainerConfig.class)
class BenchProfileTest {

	private static FakePgServer fakePg;
	private final HttpClient http = HttpClient.newHttpClient();
	private final ObjectMapper json = new ObjectMapper();

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired BenchMetricsServer metricsServer;
	@Autowired HikariDataSource dataSource;

	@BeforeAll
	static void startFakePg() throws IOException {
		fakePg = new FakePgServer(0, Duration.ofMillis(20));
		fakePg.start();
	}

	@AfterAll
	static void stopFakePg() {
		fakePg.close();
	}

	@DynamicPropertySource
	static void configureGateway(DynamicPropertyRegistry registry) {
		registry.add("payment.gateway.base-url", () -> fakePg.getBaseUrl());
	}

	@ParameterizedTest
	@CsvSource({"tx-inside, APPROVED, approve", "tx-outside, APPROVED, approve",
			"tx-inside, DECLINED, decline", "tx-outside, DECLINED, decline"})
	void storesSynchronousResultWithoutOutbox(String mode, String result, String prefix) throws Exception {
		String orderId = prefix + "-" + mode;
		mvc.perform(post("/bench/payments/" + mode).contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"%s\",\"amount\":15000}".formatted(orderId)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value(result));
		assertThat(jdbc.sql("SELECT status FROM payments WHERE order_id = :id")
				.param("id", orderId).query(String.class).single()).isEqualTo(result);
		assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE order_id = :id")
				.param("id", orderId).query(Long.class).single()).isZero();
	}

	@Test
	void metricsExposePoolLimitsAndOutboxCounts() throws Exception {
		mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON)
						.content("{\"orderId\":\"metrics-test-ready\",\"amount\":15000}"))
				.andExpect(status().isAccepted());
		String url = "http://127.0.0.1:" + metricsServer.getPort() + "/bench/metrics";
		JsonNode snapshot = metrics(url);
		assertThat(snapshot.path("hikariMax").asInt()).isEqualTo(4);
		assertThat(snapshot.path("tomcatMax").asInt()).isEqualTo(16);
		assertThat(snapshot.path("outboxReady").asInt()).isEqualTo(-1);

		long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
		do {
			snapshot = metrics(url + "?includeOutbox=true&orderPrefix=metrics-test-");
			if (snapshot.path("outboxReady").asInt() >= 0) {
				break;
			}
			Thread.sleep(25);
		}
		while (System.nanoTime() < deadline);
		assertThat(snapshot.path("outboxReady").asInt(-2)).isOne();
		for (String field : new String[]{"outboxInFlight", "outboxCompleted",
				"outboxFailed", "outboxManualReview"}) {
			assertThat(snapshot.path(field).asInt(-2)).as(field).isZero();
		}
	}

	@Test
	void metricsRespondWhileEveryDatabaseConnectionIsBorrowed() throws Exception {
		try (Connection first = dataSource.getConnection();
				Connection second = dataSource.getConnection();
				Connection third = dataSource.getConnection();
				Connection fourth = dataSource.getConnection()) {
			JsonNode snapshot = metrics("http://127.0.0.1:" + metricsServer.getPort()
					+ "/bench/metrics?includeOutbox=true");
			assertThat(snapshot.path("hikariActive").asInt()).isEqualTo(4);
			assertThat(snapshot.path("outboxReady").asInt(-2)).isEqualTo(-1);
		}
	}

	private JsonNode metrics(String url) throws Exception {
		var response = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(2)).build(),
				HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).isEqualTo(200);
		return json.readTree(response.body());
	}
}
