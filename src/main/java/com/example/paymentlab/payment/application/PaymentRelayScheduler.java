package com.example.paymentlab.payment.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "payment.relay.enabled", havingValue = "true", matchIfMissing = true)
class PaymentRelayScheduler {

	private final PaymentRelay relay;

	PaymentRelayScheduler(PaymentRelay relay) {
		this.relay = relay;
	}

	@Scheduled(fixedDelayString = "${payment.relay.poll-delay:500ms}")
	void poll() {
		relay.runOnce();
	}
}
