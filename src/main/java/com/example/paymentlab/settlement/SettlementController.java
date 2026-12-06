package com.example.paymentlab.settlement;

import java.time.LocalDate;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SettlementController {

	private final SettlementService settlements;

	SettlementController(SettlementService settlements) {
		this.settlements = settlements;
	}

	@PostMapping("/settlements/{date}")
	SettlementService.Result run(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
		return settlements.run(date);
	}
}
