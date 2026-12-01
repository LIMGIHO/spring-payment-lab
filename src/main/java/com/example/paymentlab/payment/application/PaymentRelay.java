package com.example.paymentlab.payment.application;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import com.example.paymentlab.payment.api.PaymentRequest;
import com.example.paymentlab.payment.domain.Payment;
import com.example.paymentlab.payment.domain.PaymentStatus;
import com.example.paymentlab.payment.gateway.PaymentGateway;
import com.example.paymentlab.payment.gateway.PaymentGatewayException;
import com.example.paymentlab.payment.repository.OutboxRepository;
import com.example.paymentlab.payment.repository.OutboxRepository.Entry;
import com.example.paymentlab.payment.repository.OutboxRepository.Status;
import com.example.paymentlab.payment.repository.PaymentRepository;
import com.example.paymentlab.payment.repository.PgHistoryRepository;
import com.example.paymentlab.payment.repository.PgHistoryRepository.History;
import com.example.paymentlab.payment.repository.PgHistoryRepository.PgAction;
import com.example.paymentlab.payment.repository.PgHistoryRepository.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PaymentRelay {

	private static final Logger log = LoggerFactory.getLogger(PaymentRelay.class);

	private final OutboxRepository outbox;
	private final PgHistoryRepository history;
	private final PaymentRepository payments;
	private final PaymentGateway gateway;
	private final TransactionTemplate transactions;
	private final Clock clock;
	private final PaymentRelayProperties properties;

	public PaymentRelay(OutboxRepository outbox, PgHistoryRepository history, PaymentRepository payments,
			PaymentGateway gateway, TransactionTemplate transactions, Clock clock, PaymentRelayProperties properties) {
		this.outbox = outbox;
		this.history = history;
		this.payments = payments;
		this.gateway = gateway;
		this.transactions = transactions;
		this.clock = clock;
		this.properties = properties;
	}

	@Transactional(propagation = Propagation.NEVER)
	public boolean runOnce() {
		ClaimOutcome claimed = transactions.execute(status -> claim());
		if (claimed == null || !claimed.handled()) {
			return false;
		}
		if (claimed.attempt() == null) {
			return true;
		}

		Attempt attempt = claimed.attempt();
		GatewayOutcome outcome = callPg(attempt);
		transactions.executeWithoutResult(status -> {
			if (!finish(attempt, outcome)) {
				status.setRollbackOnly();
			}
		});
		return true;
	}

	private ClaimOutcome claim() {
		Instant now = clock.instant();
		return outbox.lockNext(now).map(entry -> {
			List<History> previous = history.findByOutboxIdOrderByIdAsc(entry.id());
			boolean everUncertain = previous.stream().anyMatch(row -> row.result().isUncertain());
			if (entry.attemptCount() >= properties.maxAttempts()) {
				Status finalOutbox = everUncertain ? Status.MANUAL_REVIEW : Status.FAILED;
				PaymentStatus finalPayment = everUncertain ? PaymentStatus.UNKNOWN : PaymentStatus.FAILED;
				outbox.exhaust(entry.id(), finalOutbox, now);
				updatePaymentIfOpen(entry.paymentId(), finalPayment, now);
				return new ClaimOutcome(true, null);
			}

			boolean needsLookup = false;
			for (History row : previous) {
				if (row.result().isUncertain()) {
					needsLookup = true;
				}
				else if (row.action() == PgAction.LOOKUP && row.result() == Result.NOT_FOUND) {
					needsLookup = false;
				}
			}
			PgAction action = needsLookup ? PgAction.LOOKUP : PgAction.APPROVE;
			long attemptId = history.insertAttempt(entry, action, now);
			outbox.claim(entry.id(), attemptId, now.plus(properties.leaseDuration()), now);
			return new ClaimOutcome(true, new Attempt(entry, attemptId, action, everUncertain));
		}).orElse(new ClaimOutcome(false, null));
	}

	private GatewayOutcome callPg(Attempt attempt) {
		Entry entry = attempt.entry();
		long started = System.nanoTime();
		Result result = null;
		PaymentGatewayException error = null;
		log.info("PG call start orderId={} amount={} action={}", entry.orderId(), entry.amount(), attempt.action());
		try {
			Optional<PaymentStatus> paymentStatus = attempt.action() == PgAction.LOOKUP
					? gateway.lookup(entry.orderId())
					: Optional.of(gateway.approve(new PaymentRequest(entry.orderId(), entry.amount()), entry.idempotencyKey()));
			result = paymentStatus.map(status -> Result.valueOf(status.name())).orElse(Result.NOT_FOUND);
		}
		catch (PaymentGatewayException e) {
			error = e;
			result = Result.valueOf(e.getStatus().name());
		}
		finally {
			log.info("PG call end orderId={} action={} result={} errorCode={} elapsedMs={}",
					entry.orderId(), attempt.action(), result, error == null ? null : error.getCode(),
					TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
		}
		return new GatewayOutcome(result, error);
	}

	private boolean finish(Attempt attempt, GatewayOutcome outcome) {
		Instant now = clock.instant();
		Entry entry = attempt.entry();
		Decision decision = decide(attempt, outcome.result());
		Instant nextAttempt = decision.outboxStatus() == Status.READY && outcome.result() != Result.NOT_FOUND
				? now.plus(properties.retryDelay()) : now;
		if (!outbox.finish(entry.id(), entry.fencingToken() + 1, decision.outboxStatus(), nextAttempt, now)) {
			log.info("PG result discarded after losing lease ownership orderId={} attemptId={}", entry.orderId(), attempt.id());
			return false;
		}

		PaymentGatewayException error = outcome.error();
		String message = error == null ? null : error.getMessage();
		if (message != null && message.length() > 500) {
			message = message.substring(0, message.offsetByCodePoints(0,
					Math.min(500, message.codePointCount(0, message.length()))));
		}
		history.finish(attempt.id(), outcome.result(), error == null ? null : error.getCode(), message, now);
		if (decision.paymentStatus() != null) {
			updatePaymentIfOpen(entry.paymentId(), decision.paymentStatus(), now);
		}
		return true;
	}

	private void updatePaymentIfOpen(long paymentId, PaymentStatus status, Instant now) {
		Payment payment = payments.findById(paymentId).orElseThrow();
		if (!payment.isTerminal() && payment.getStatus() != status) {
			payment.markResult(status, now);
		}
	}

	private Decision decide(Attempt attempt, Result result) {
		if (result == Result.APPROVED || result == Result.DECLINED) {
			return new Decision(Status.COMPLETED, PaymentStatus.valueOf(result.name()));
		}

		boolean uncertain = attempt.everUncertain() || result == Result.UNKNOWN || result == Result.NOT_FOUND;
		boolean exhausted = attempt.entry().attemptCount() + 1 >= properties.maxAttempts();
		if (exhausted) {
			return uncertain ? new Decision(Status.MANUAL_REVIEW, PaymentStatus.UNKNOWN)
					: new Decision(Status.FAILED, PaymentStatus.FAILED);
		}
		return new Decision(Status.READY, uncertain ? PaymentStatus.UNKNOWN : null);
	}

	private record ClaimOutcome(boolean handled, Attempt attempt) {
	}

	private record Attempt(Entry entry, long id, PgAction action, boolean everUncertain) {
	}

	private record GatewayOutcome(Result result, PaymentGatewayException error) {
	}

	private record Decision(Status outboxStatus, PaymentStatus paymentStatus) {
	}
}
