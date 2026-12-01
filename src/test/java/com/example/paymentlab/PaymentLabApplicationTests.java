package com.example.paymentlab;

import static org.assertj.core.api.Assertions.assertThat;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
@Import(PostgresTestContainerConfig.class)
class PaymentLabApplicationTests {

	@Autowired DataSource dataSource;
	@Autowired JdbcClient jdbc;

	@Test
	void contextLoads() {
	}

	@Test
	void upgradesV1OrdersIncludingIdsLongerThanThePgKey() {
		String schema = "legacy";
		Flyway.configure().dataSource(dataSource).schemas(schema).target("1").load().migrate();
		String longOrderId = "legacy-" + "x".repeat(93);
		for (String orderId : new String[]{"legacy-short", longOrderId}) {
			jdbc.sql("""
					INSERT INTO legacy.payments (order_id, amount, status, created_at, updated_at)
					VALUES (:id, 15000, 'APPROVED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
					""").param("id", orderId).update();
		}

		Flyway.configure().dataSource(dataSource).schemas(schema).load().migrate();

		assertThat(jdbc.sql("SELECT idempotency_key FROM legacy.payments WHERE order_id = 'legacy-short'")
				.query(String.class).single()).isEqualTo("legacy-short");
		assertThat(jdbc.sql("SELECT idempotency_key FROM legacy.payments WHERE order_id = :id")
				.param("id", longOrderId).query(String.class).single()).isNotBlank().hasSizeLessThanOrEqualTo(64);
	}
}
