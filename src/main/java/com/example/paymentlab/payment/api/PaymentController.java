package com.example.paymentlab.payment.api;

import com.example.paymentlab.payment.application.PaymentService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PaymentController {

	private final PaymentService paymentService;

	public PaymentController(PaymentService paymentService) {
		this.paymentService = paymentService;
	}

	@PostMapping("/payments")
	public PaymentResponse pay(@Valid @RequestBody PaymentRequest request) {
		return paymentService.pay(request);
	}

	@GetMapping("/payments/{orderId}")
	public PaymentDetailResponse getPayment(@PathVariable String orderId) {
		return paymentService.getPayment(orderId);
	}
}
