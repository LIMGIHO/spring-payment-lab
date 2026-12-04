package com.example.paymentlab.bench;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BenchRunnerTest {

	@Test
	void drawsGaugeWithinItsWidth() {
		assertThat(BenchRunner.gauge(15, 16)).isEqualTo("[███████████████████░]");
		assertThat(BenchRunner.gauge(20, 16)).isEqualTo("[████████████████████]");
		assertThat(BenchRunner.gauge(-1, -1)).isEqualTo("[░░░░░░░░░░░░░░░░░░░░]");
	}

	@Test
	void computesNearestRankPercentileFromUnsortedSamples() {
		List<Long> samples = List.of(300L, 10L, 70L, 40L, 100L);
		assertThat(BenchRunner.percentile(samples, 50)).isEqualTo(70);
		assertThat(BenchRunner.percentile(samples, 95)).isEqualTo(300);
		assertThat(BenchRunner.percentile(List.of(), 95)).isEqualTo(-1);
	}
}
