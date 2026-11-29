package com.example.paymentlab.fakepg;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;

public class FakePgMain {

	public static void main(String[] args) throws Exception {
		int port = 8081;
		Duration delay = Duration.ofSeconds(2);

		for (String arg : args) {
			if (arg.startsWith("--port=")) {
				port = Integer.parseInt(arg.substring("--port=".length()));
			}
			else if (arg.startsWith("--delay-ms=")) {
				delay = Duration.ofMillis(Long.parseLong(arg.substring("--delay-ms=".length())));
			}
		}

		FakePgServer server = new FakePgServer(port, delay);
		CountDownLatch shutdown = new CountDownLatch(1);
		Runtime.getRuntime().addShutdownHook(new Thread(() -> {
			server.close();
			shutdown.countDown();
		}));

		server.start();
		shutdown.await();
	}
}
