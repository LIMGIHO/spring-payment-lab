package com.example.paymentlab.payment.repository;

import java.util.Optional;

import com.example.paymentlab.payment.domain.Payment;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentRepository extends JpaRepository<Payment, Long> {

	Optional<Payment> findByOrderId(String orderId);
}
