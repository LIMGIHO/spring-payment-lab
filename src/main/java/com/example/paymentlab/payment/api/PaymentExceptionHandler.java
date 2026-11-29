package com.example.paymentlab.payment.api;

import java.util.stream.Collectors;

import com.example.paymentlab.payment.application.PaymentConflictException;
import com.example.paymentlab.payment.application.PaymentNotFoundException;
import com.example.paymentlab.payment.application.PaymentPersistenceException;
import com.example.paymentlab.payment.domain.PaymentStatus;
import com.example.paymentlab.payment.gateway.PaymentGatewayException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class PaymentExceptionHandler {

	@ExceptionHandler(MethodArgumentNotValidException.class)
	public ResponseEntity<PaymentErrorResponse> handleValidation(MethodArgumentNotValidException ex) {
		String message = ex.getBindingResult().getFieldErrors().stream()
				.map(error -> error.getField() + ": " + error.getDefaultMessage())
				.collect(Collectors.joining(", "));
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new PaymentErrorResponse(null, PaymentStatus.FAILED, "INVALID_REQUEST", message));
	}

	@ExceptionHandler(HttpMessageNotReadableException.class)
	public ResponseEntity<PaymentErrorResponse> handleUnreadableBody(HttpMessageNotReadableException ex) {
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new PaymentErrorResponse(null, PaymentStatus.FAILED, "INVALID_REQUEST", "요청 본문 JSON 형식이 올바르지 않습니다."));
	}

	@ExceptionHandler(PaymentGatewayException.class)
	public ResponseEntity<PaymentErrorResponse> handlePaymentGateway(PaymentGatewayException ex) {
		return ResponseEntity.status(ex.getHttpStatus())
				.body(new PaymentErrorResponse(ex.getOrderId(), ex.getStatus(), ex.getCode(), ex.getMessage()));
	}

	@ExceptionHandler(PaymentNotFoundException.class)
	public ResponseEntity<PaymentErrorResponse> handlePaymentNotFound(PaymentNotFoundException ex) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(new PaymentErrorResponse(ex.getOrderId(), PaymentStatus.FAILED, "PAYMENT_NOT_FOUND", ex.getMessage()));
	}

	@ExceptionHandler(PaymentConflictException.class)
	public ResponseEntity<PaymentErrorResponse> handlePaymentConflict(PaymentConflictException ex) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new PaymentErrorResponse(ex.getOrderId(), ex.getExistingStatus(), ex.getCode(), ex.getMessage()));
	}

	@ExceptionHandler(PaymentPersistenceException.class)
	public ResponseEntity<PaymentErrorResponse> handlePaymentPersistence(PaymentPersistenceException ex) {
		return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
				.body(new PaymentErrorResponse(
						ex.getOrderId(),
						PaymentStatus.UNKNOWN,
						"PAYMENT_RESULT_PERSISTENCE_FAILED",
						ex.getMessage()
				));
	}
}
