package com.example.paymentlab.payment.domain;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "payments")
public class Payment {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "order_id", nullable = false, length = 100, unique = true)
	private String orderId;

	@Column(name = "amount", nullable = false)
	private long amount;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 32)
	private PaymentStatus status;

	@Column(name = "created_at", nullable = false)
	private Instant createdAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	protected Payment() {
	}

	private Payment(String orderId, long amount, PaymentStatus status, Instant createdAt, Instant updatedAt) {
		this.orderId = orderId;
		this.amount = amount;
		this.status = status;
		this.createdAt = createdAt;
		this.updatedAt = updatedAt;
	}

	public static Payment pending(String orderId, long amount, Instant now) {
		return new Payment(orderId, amount, PaymentStatus.PENDING, now, now);
	}

	public void markResult(PaymentStatus nextStatus, Instant now) {
		if (this.status != PaymentStatus.PENDING) {
			throw new IllegalStateException("Cannot transition payment from " + this.status + " to " + nextStatus);
		}
		if (nextStatus == null || nextStatus == PaymentStatus.PENDING) {
			throw new IllegalArgumentException("nextStatus must be a non-pending status");
		}
		this.status = nextStatus;
		this.updatedAt = now;
	}

	public Long getId() {
		return id;
	}

	public String getOrderId() {
		return orderId;
	}

	public long getAmount() {
		return amount;
	}

	public PaymentStatus getStatus() {
		return status;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}

	public Instant getUpdatedAt() {
		return updatedAt;
	}
}
