package com.example.paymentlab.payment.repository;

import static java.time.ZoneOffset.UTC;

import java.time.Instant;
import java.util.Optional;

import com.example.paymentlab.payment.domain.Payment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class OutboxRepository {

	public enum Status { READY, IN_FLIGHT, COMPLETED, FAILED, MANUAL_REVIEW }

	public record Entry(long id, long paymentId, String orderId, long amount, String idempotencyKey,
			int attemptCount, long fencingToken) {
	}

	private final JdbcClient jdbc;

	public OutboxRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public void insertReady(Payment payment, Instant now) {
		jdbc.sql("""
				INSERT INTO outbox (payment_id, order_id, amount, idempotency_key, status,
				                    next_attempt_at, created_at, updated_at)
				VALUES (:paymentId, :orderId, :amount, :key, 'READY', :now, :now, :now)
				""")
				.param("paymentId", payment.getId())
				.param("orderId", payment.getOrderId())
				.param("amount", payment.getAmount())
				.param("key", payment.getIdempotencyKey())
				.param("now", now.atOffset(UTC))
				.update();
	}

	public Optional<Entry> lockNext(Instant now) {
		return jdbc.sql("""
				SELECT id, payment_id, order_id, amount, idempotency_key, attempt_count, fencing_token
				FROM outbox
				WHERE (status = 'READY' AND next_attempt_at <= :now)
				   OR (status = 'IN_FLIGHT' AND lease_until < :now)
				ORDER BY id
				FOR UPDATE SKIP LOCKED
				LIMIT 1
				""")
				.param("now", now.atOffset(UTC))
				.query((rs, rowNum) -> new Entry(rs.getLong("id"), rs.getLong("payment_id"),
						rs.getString("order_id"), rs.getLong("amount"), rs.getString("idempotency_key"),
						rs.getInt("attempt_count"), rs.getLong("fencing_token")))
				.optional();
	}

	public void claim(long id, long attemptId, Instant leaseUntil, Instant now) {
		jdbc.sql("""
				UPDATE outbox
				SET status = 'IN_FLIGHT', fencing_token = fencing_token + 1,
				    attempt_count = attempt_count + 1, current_attempt_id = :attemptId,
				    lease_until = :leaseUntil, updated_at = :now
				WHERE id = :id
				""")
				.param("id", id)
				.param("attemptId", attemptId)
				.param("leaseUntil", leaseUntil.atOffset(UTC))
				.param("now", now.atOffset(UTC))
				.update();
	}

	public boolean finish(long id, long expectedToken, Status status, Instant nextAttemptAt, Instant now) {
		return jdbc.sql("""
				UPDATE outbox
				SET status = :status, lease_until = NULL, next_attempt_at = :nextAttemptAt, updated_at = :now
				WHERE id = :id AND fencing_token = :expectedToken AND status = 'IN_FLIGHT'
				""")
				.param("id", id)
				.param("expectedToken", expectedToken)
				.param("status", status.name())
				.param("nextAttemptAt", nextAttemptAt.atOffset(UTC))
				.param("now", now.atOffset(UTC))
				.update() == 1;
	}

	public void exhaust(long id, Status status, Instant now) {
		jdbc.sql("""
				UPDATE outbox
				SET status = :status, fencing_token = fencing_token + 1, lease_until = NULL, updated_at = :now
				WHERE id = :id
				""")
				.param("id", id)
				.param("status", status.name())
				.param("now", now.atOffset(UTC))
				.update();
	}
}
