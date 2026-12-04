package com.example.paymentlab.bench;

record Metrics(int hikariActive, int hikariIdle, int hikariMax, int hikariPending,
		int tomcatBusy, int tomcatCurrent, int tomcatMax,
		long outboxReady, long outboxInFlight, long outboxCompleted, long outboxFailed, long outboxManualReview) {

	static final Metrics UNAVAILABLE = new Metrics(-1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1);
}
