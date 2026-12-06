package com.example.paymentlab.settlement;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@Service
class SettlementService {

	private final JdbcTemplate jdbc;
	private final RestClient pg;

	SettlementService(JdbcTemplate jdbc, @Qualifier("paymentGatewayRestClient") RestClient pg) {
		this.jdbc = jdbc;
		this.pg = pg;
	}

	@Transactional
	public Result run(LocalDate date) {
		SettlementDay day = new SettlementDay(date);
		jdbc.update("""
				INSERT INTO settlement_batches (settlement_date) VALUES (?)
				ON CONFLICT (settlement_date) DO NOTHING
				""", date);
		// Serialize reruns of a date so an older PG report cannot overwrite a newer result.
		jdbc.queryForObject("SELECT 1 FROM settlement_batches WHERE settlement_date = ? FOR UPDATE",
				Integer.class, date);
		Map<String, Long> pgAmounts = fetchPgAmounts(date);

		// The approval transition writes updated_at and APPROVED is terminal.
		jdbc.update("""
				INSERT INTO settlement_items (payment_id, settlement_date, order_id, gross_amount, fee_amount, net_amount)
				SELECT id, ?, order_id, amount, fee, amount - fee
				FROM (
				    SELECT id, order_id, amount, ROUND(amount * 0.033)::bigint AS fee
				    FROM payments
				    WHERE status = 'APPROVED' AND updated_at >= ? AND updated_at < ?
				) approved
				ON CONFLICT (payment_id) DO NOTHING
				""", date, day.start(), day.end());

		List<Discrepancy> discrepancies = new ArrayList<>();
		List<PgSettlementEntry> items = jdbc.query("""
				SELECT order_id, gross_amount FROM settlement_items WHERE settlement_date = ?
				""", (rs, row) -> new PgSettlementEntry(rs.getString("order_id"), rs.getLong("gross_amount")), date);
		for (PgSettlementEntry item : items) {
			Long pgAmount = pgAmounts.remove(item.orderId());
			if (pgAmount == null) {
				discrepancies.add(new Discrepancy(item.orderId(), Type.MISSING_IN_PG, item.amount(), null));
			}
			else if (pgAmount != item.amount()) {
				discrepancies.add(new Discrepancy(item.orderId(), Type.AMOUNT_MISMATCH, item.amount(), pgAmount));
			}
		}
		pgAmounts.forEach((orderId, amount) ->
				discrepancies.add(new Discrepancy(orderId, Type.MISSING_IN_INTERNAL, null, amount)));
		discrepancies.sort(Comparator.comparing(Discrepancy::orderId));
		saveDiscrepancies(date, discrepancies);

		Status status = discrepancies.isEmpty() ? Status.MATCHED : Status.MISMATCHED;
		return jdbc.queryForObject("""
				UPDATE settlement_batches AS batch
				SET payment_count = totals.payment_count, gross_amount = totals.gross_amount,
				    fee_amount = totals.fee_amount, net_amount = totals.net_amount, status = ?
				FROM (
				    SELECT COUNT(*) AS payment_count, COALESCE(SUM(gross_amount), 0) AS gross_amount,
				           COALESCE(SUM(fee_amount), 0) AS fee_amount, COALESCE(SUM(net_amount), 0) AS net_amount
				    FROM settlement_items WHERE settlement_date = ?
				) totals
				WHERE batch.settlement_date = ?
				RETURNING batch.payment_count, batch.gross_amount, batch.fee_amount, batch.net_amount
				""", (rs, row) -> new Result(date, rs.getLong("payment_count"), rs.getLong("gross_amount"),
				rs.getLong("fee_amount"), rs.getLong("net_amount"), status, discrepancies), status.name(), date, date);
	}

	private Map<String, Long> fetchPgAmounts(LocalDate date) {
		PgSettlementEntry[] report;
		try {
			report = pg.get().uri("/pg/settlements?date={date}", date).retrieve().body(PgSettlementEntry[].class);
		}
		catch (RestClientException e) {
			throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "PG 정산 내역 조회에 실패했습니다.", e);
		}
		if (report == null) {
			throw invalidReport();
		}
		Map<String, Long> amounts = new HashMap<>();
		for (PgSettlementEntry entry : report) {
			if (entry == null || entry.orderId() == null || entry.orderId().isBlank()
					|| entry.orderId().length() > 100 || entry.amount() <= 0
					|| amounts.putIfAbsent(entry.orderId(), entry.amount()) != null) {
				throw invalidReport();
			}
		}
		return amounts;
	}

	private void saveDiscrepancies(LocalDate date, List<Discrepancy> discrepancies) {
		jdbc.update("DELETE FROM reconciliation_discrepancies WHERE settlement_date = ?", date);
		jdbc.batchUpdate("""
				INSERT INTO reconciliation_discrepancies (settlement_date, order_id, type, internal_amount, pg_amount)
				VALUES (?, ?, ?, ?, ?)
				""", discrepancies.stream().map(row ->
				new Object[]{date, row.orderId(), row.type().name(), row.internalAmount(), row.pgAmount()}).toList());
	}

	private static ResponseStatusException invalidReport() {
		return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "PG 정산 내역의 형식이 올바르지 않습니다.");
	}

	enum Status { MATCHED, MISMATCHED }

	enum Type { MISSING_IN_PG, MISSING_IN_INTERNAL, AMOUNT_MISMATCH }

	record Discrepancy(String orderId, Type type, Long internalAmount, Long pgAmount) {
	}

	record Result(LocalDate settlementDate, long paymentCount, long grossAmount, long feeAmount,
			long netAmount, Status status, List<Discrepancy> discrepancies) {
	}
}
