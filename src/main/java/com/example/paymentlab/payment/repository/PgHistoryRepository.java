package com.example.paymentlab.payment.repository;

import static java.time.ZoneOffset.UTC;

import java.sql.Types;
import java.time.Instant;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PgHistoryRepository {

	public enum PgAction { APPROVE, LOOKUP }

	public enum Result {
		ATTEMPTING, APPROVED, DECLINED, FAILED, UNKNOWN, NOT_FOUND, SUPERSEDED;

		public boolean isUncertain() {
			return this == ATTEMPTING || this == UNKNOWN || this == SUPERSEDED;
		}
	}

	public record History(PgAction action, Result result) {
	}

	private final JdbcClient jdbc;

	public PgHistoryRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public List<History> findByOutboxIdOrderByIdAsc(long outboxId) {
		return jdbc.sql("SELECT action, status FROM pg_history WHERE outbox_id = :id ORDER BY id")
				.param("id", outboxId)
				.query((rs, rowNum) -> new History(PgAction.valueOf(rs.getString("action")),
						Result.valueOf(rs.getString("status"))))
				.list();
	}

	public long insertAttempt(OutboxRepository.Entry entry, PgAction action, Instant now) {
		return jdbc.sql("""
				INSERT INTO pg_history (outbox_id, payment_id, order_id, idempotency_key, action,
				                        status, created_at, updated_at)
				VALUES (:outboxId, :paymentId, :orderId, :key, :action, 'ATTEMPTING', :now, :now)
				RETURNING id
				""")
				.param("outboxId", entry.id())
				.param("paymentId", entry.paymentId())
				.param("orderId", entry.orderId())
				.param("key", entry.idempotencyKey())
				.param("action", action.name())
				.param("now", now.atOffset(UTC))
				.query(Long.class)
				.single();
	}

	public void finish(long id, Result result, String errorCode, String errorMessage, Instant now) {
		jdbc.sql("""
				UPDATE pg_history
				SET status = :status, error_code = :errorCode, error_message = :errorMessage, updated_at = :now
				WHERE id = :id
				""")
				.param("id", id)
				.param("status", result.name())
				.param("errorCode", errorCode, Types.VARCHAR)
				.param("errorMessage", errorMessage, Types.VARCHAR)
				.param("now", now.atOffset(UTC))
				.update();
	}
}
