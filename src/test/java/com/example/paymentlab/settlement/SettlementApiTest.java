package com.example.paymentlab.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import com.example.paymentlab.PostgresTestContainerConfig;
import com.example.paymentlab.fakepg.FakePgServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestClient;

@SpringBootTest(properties = "payment.relay.enabled=false")
@AutoConfigureMockMvc
@Import(PostgresTestContainerConfig.class)
class SettlementApiTest {

	private static final Instant PG_TIME = Instant.parse("2026-01-03T15:00:00Z");
	private static FakePgServer pg;

	@BeforeAll
	static void startPg() throws Exception {
		pg = new FakePgServer(0, Duration.ZERO, Clock.fixed(PG_TIME, ZoneOffset.UTC));
		pg.start();
	}

	@AfterAll
	static void stopPg() {
		pg.close();
	}

	@DynamicPropertySource
	static void gateway(DynamicPropertyRegistry registry) {
		registry.add("payment.gateway.base-url", () -> pg.getBaseUrl());
	}

	@Autowired MockMvc mvc;
	@Autowired JdbcTemplate jdbc;

	@Test
	void rerunsWithoutDoubleCountingAndUsesKoreanDayBoundaries() throws Exception {
		insertPayment("before", 500, "APPROVED", "2026-01-01T14:59:59.999999Z");
		insertPayment("start", 500, "APPROVED", "2026-01-01T15:00:00Z");
		insertPayment("last", 500, "APPROVED", "2026-01-02T14:59:59.999999Z");
		insertPayment("end", 500, "APPROVED", "2026-01-02T15:00:00Z");
		insertPayment("unknown", 500, "UNKNOWN", "2026-01-02T00:00:00Z");

		for (int run = 0; run < 2; run++) {
			mvc.perform(post("/settlements/2026-01-02"))
					.andExpect(status().isOk())
					.andExpect(jsonPath("$.paymentCount").value(2))
					.andExpect(jsonPath("$.grossAmount").value(1000))
					.andExpect(jsonPath("$.feeAmount").value(34))
					.andExpect(jsonPath("$.netAmount").value(966));
		}
		assertThat(jdbc.queryForList("""
				SELECT order_id FROM settlement_items WHERE settlement_date = DATE '2026-01-02' ORDER BY order_id
				""", String.class))
				.containsExactly("last", "start");
	}

	@Test
	void recordsAllThreeDiscrepanciesAndReplacesThemOnRerun() throws Exception {
		String todayAtPg = PG_TIME.toString();
		String date = "2026-01-04";
		insertPayment("internal-only", 800, "APPROVED", todayAtPg);
		insertPayment("different", 1000, "APPROVED", todayAtPg);
		insertPayment("same", 1200, "APPROVED", todayAtPg);
		approveAtPg("pg-only", 900);
		approveAtPg("different", 1001);
		approveAtPg("same", 1200);

		for (int run = 0; run < 2; run++) {
			mvc.perform(post("/settlements/" + date))
					.andExpect(status().isOk())
					.andExpect(jsonPath("$.status").value("MISMATCHED"))
					.andExpect(jsonPath("$.discrepancies.length()").value(3));
		}
		assertThat(jdbc.queryForList("""
				SELECT order_id || ':' || type FROM reconciliation_discrepancies
				WHERE order_id IN ('internal-only', 'pg-only', 'different')
				""", String.class)).containsExactlyInAnyOrder(
				"internal-only:MISSING_IN_PG", "pg-only:MISSING_IN_INTERNAL", "different:AMOUNT_MISMATCH");

		approveAtPg("internal-only", 800);
		insertPayment("pg-only", 900, "APPROVED", todayAtPg);
		mvc.perform(post("/settlements/" + date))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.paymentCount").value(4))
				.andExpect(jsonPath("$.discrepancies.length()").value(1))
				.andExpect(jsonPath("$.discrepancies[0].type").value("AMOUNT_MISMATCH"));
		assertThat(jdbc.queryForList("""
				SELECT order_id FROM reconciliation_discrepancies WHERE settlement_date = DATE '2026-01-04'
				""", String.class)).containsExactly("different");
	}

	@Test
	void marksAnEmptyDayMatched() throws Exception {
		mvc.perform(post("/settlements/2026-01-05"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.paymentCount").value(0))
				.andExpect(jsonPath("$.status").value("MATCHED"))
				.andExpect(jsonPath("$.discrepancies").isEmpty());
	}

	private void insertPayment(String orderId, long amount, String status, String at) {
		jdbc.update("""
				INSERT INTO payments(order_id, amount, idempotency_key, status, created_at, updated_at)
				VALUES (?, ?, ?, ?, CAST(? AS timestamptz), CAST(? AS timestamptz))
				""", orderId, amount, orderId, status, at, at);
	}

	private void approveAtPg(String orderId, long amount) {
		RestClient.create().post().uri(URI.create(pg.getBaseUrl() + "/pg/approvals"))
				.body(Map.of("orderId", orderId, "amount", amount))
				.retrieve().toBodilessEntity();
	}
}
