package com.example.paymentlab.payment.gateway;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "payment.gateway")
public record PaymentGatewayProperties(
		URI baseUrl,
		Duration connectTimeout,
		Duration readTimeout
) {
	public PaymentGatewayProperties {
		if (baseUrl == null) {
			baseUrl = URI.create("http://127.0.0.1:8081");
		}
		if (connectTimeout == null) {
			connectTimeout = Duration.ofMillis(500);
		}
		if (readTimeout == null) {
			readTimeout = Duration.ofSeconds(1);
		}
	}
}
