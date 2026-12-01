package com.example.paymentlab.payment.api;

import com.example.paymentlab.payment.application.PaymentService;
import com.example.paymentlab.payment.domain.PaymentStatus;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.util.UriComponentsBuilder;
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
	public ResponseEntity<PaymentResponse> pay(@Valid @RequestBody PaymentRequest request) {
		PaymentResponse response = paymentService.pay(request);
		if (response.status() == PaymentStatus.PENDING) {
			return ResponseEntity.accepted()
					.location(UriComponentsBuilder.fromPath("/payments/{orderId}")
							.encode().buildAndExpand(response.orderId()).toUri())
					.body(response);
		}
		return ResponseEntity.ok(response);
	}

	@GetMapping("/payments/{orderId}")
	public PaymentDetailResponse getPayment(@PathVariable String orderId) {
		return paymentService.getPayment(orderId);
	}
}
