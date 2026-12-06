package com.example.paymentlab.settlement;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;

public record SettlementDay(LocalDate date) {

	private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

	public OffsetDateTime start() {
		return date.atStartOfDay(ZONE).toOffsetDateTime();
	}

	public OffsetDateTime end() {
		return date.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime();
	}
}
