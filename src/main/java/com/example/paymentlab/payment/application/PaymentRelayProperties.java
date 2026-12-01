package com.example.paymentlab.payment.application;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "payment.relay")
public record PaymentRelayProperties(
		@DefaultValue("true") boolean enabled,
		@DefaultValue("500ms") Duration pollDelay,
		@DefaultValue("10s") Duration leaseDuration,
		@DefaultValue("1s") Duration retryDelay,
		@DefaultValue("5") int maxAttempts
) {
}
