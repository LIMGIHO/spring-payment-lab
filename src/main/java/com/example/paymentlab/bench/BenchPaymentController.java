package com.example.paymentlab.bench;

import com.example.paymentlab.payment.api.PaymentRequest;
import com.example.paymentlab.payment.api.PaymentResponse;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("bench")
public class BenchPaymentController {

	private final BenchPaymentService service;

	public BenchPaymentController(BenchPaymentService service) {
		this.service = service;
	}

	@PostMapping("/bench/payments/tx-inside")
	public PaymentResponse txInside(@Valid @RequestBody PaymentRequest request) {
		return service.txInside(request);
	}

	@PostMapping("/bench/payments/tx-outside")
	public PaymentResponse txOutside(@Valid @RequestBody PaymentRequest request) {
		return service.txOutside(request);
	}

	@PostMapping("/bench/reset")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void prepareProbe() {
		service.prepareProbe();
	}
}
