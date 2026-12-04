package com.example.paymentlab.bench;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import tools.jackson.databind.ObjectMapper;

public final class BenchRunner {

	private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
	private static final Duration API_TIMEOUT = Duration.ofSeconds(10);
	private static final Duration METRICS_TIMEOUT = Duration.ofSeconds(1);
	private static final List<String> MODES = List.of("tx-inside", "tx-outside", "outbox");

	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
			.version(HttpClient.Version.HTTP_1_1).build();
	private final ObjectMapper json = new ObjectMapper();
	private final Options options;

	private BenchRunner(Options options) {
		this.options = options;
	}

	public static void main(String[] args) throws Exception {
		Options options = Options.parse(args);
		new BenchRunner(options).run();
	}

	private void run() throws Exception {
		var baseline = http.send(request(options.metricsUrl(), METRICS_TIMEOUT).build(), BodyHandlers.ofString());
		if (!successful(baseline.statusCode()) || json.readValue(baseline.body(), Metrics.class).tomcatMax() <= 0) {
			throw new IllegalStateException("Tomcat metrics unavailable. Start the application with the bench profile.");
		}
		var prepare = http.send(api("/bench/reset").POST(HttpRequest.BodyPublishers.noBody()).build(),
				BodyHandlers.discarding());
		var probe = http.send(api("/payments/probe-order").build(), BodyHandlers.discarding());
		if (!successful(prepare.statusCode()) || !successful(probe.statusCode())) {
			throw new IllegalStateException("Could not prepare probe-order. Check the bench profile and base URL.");
		}

		List<Summary> summaries = new ArrayList<>();
		List<String> modes = options.modes();
		for (int index = 0; index < modes.size(); index++) {
			summaries.add(runMode(modes.get(index), index < modes.size() - 1));
		}
		printSummary(summaries);
	}

	private Summary runMode(String mode, boolean followedByAnotherMode) throws Exception {
		var run = new ModeRun(mode);
		ScheduledExecutorService monitor = Executors.newScheduledThreadPool(3);
		try {
			monitor.scheduleAtFixedRate(run::pollMetrics, 0, 250, TimeUnit.MILLISECONDS);
			monitor.scheduleAtFixedRate(run::render, 0, options.ansi() ? 250 : 1000, TimeUnit.MILLISECONDS);
			if (options.warmup() > 0) {
				run.sendLoad(options.warmup(), run.warmup);
			}
			run.phase = "load";
			run.duration = options.duration();
			run.phaseStart = System.nanoTime();
			var probeSchedule = monitor.scheduleAtFixedRate(run::sendProbe, 0, 500, TimeUnit.MILLISECONDS);
			try {
				run.measuredNanos = run.sendLoad(options.duration(), run.api);
			}
			finally {
				probeSchedule.cancel(false);
			}
			run.phase = "finishing requests";
			run.awaitRequests();
			if (followedByAnotherMode) {
				run.awaitIdleTomcat();
			}
			if (run.outbox && options.drain() > 0) {
				run.drain();
			}
		}
		finally {
			monitor.shutdownNow();
			monitor.awaitTermination(1, TimeUnit.SECONDS);
		}
		run.render();
		return new Summary(mode, run.api.snapshot(), run.probe.snapshot(), run.peaks, run.metrics, run.measuredNanos);
	}

	private HttpRequest.Builder api(String path) {
		return request(URI.create(options.baseUrl() + path), API_TIMEOUT);
	}

	private static HttpRequest.Builder request(URI url, Duration timeout) {
		return HttpRequest.newBuilder(url).timeout(timeout);
	}

	private static boolean successful(int status) {
		return status >= 200 && status < 300;
	}

	private final class ModeRun {

		private final String mode;
		private final boolean outbox;
		private final String orderPrefix;
		private final String endpoint;
		private final HttpRequest metricsRequest;
		private final RequestStats warmup = new RequestStats();
		private final RequestStats api = new RequestStats();
		private final RequestStats probe = new RequestStats();
		private final AtomicBoolean metricsPending = new AtomicBoolean();
		private final List<CompletableFuture<?>> requests = new ArrayList<>();
		private final List<CompletableFuture<?>> probes = new ArrayList<>();
		private volatile Metrics metrics = Metrics.UNAVAILABLE;
		private volatile Peaks peaks = new Peaks(-1, -1, -1, -1);
		private volatile String phase = "warmup";
		private volatile int duration = options.warmup();
		private volatile long phaseStart = System.nanoTime();
		private long sequence;
		private long measuredNanos;

		ModeRun(String mode) {
			this.mode = mode;
			this.outbox = "outbox".equals(mode);
			this.orderPrefix = "delay-" + mode + "-" + UUID.randomUUID() + "-";
			this.endpoint = outbox ? "/payments" : "/bench/payments/" + mode;
			URI url = options.metricsUrl();
			if (outbox) {
				url = URI.create(url + (url.getRawQuery() == null ? "?" : "&")
						+ "includeOutbox=true&orderPrefix=" + orderPrefix);
			}
			this.metricsRequest = request(url, METRICS_TIMEOUT).build();
		}

		long sendLoad(int seconds, RequestStats stats) throws InterruptedException {
			long start = System.nanoTime();
			int rps = options.rps();
			long count = (long) seconds * rps;
			for (long i = 0; i < count; i++) {
				long offset = (i / rps) * SECOND + (i % rps) * SECOND / rps;
				sleepUntil(start + offset);
				String body = "{\"orderId\":\"%s%d\",\"amount\":15000}".formatted(orderPrefix, ++sequence);
				var request = BenchRunner.this.api(endpoint).header("Content-Type", "application/json")
						.POST(HttpRequest.BodyPublishers.ofString(body)).build();
				requests.add(send(request, stats));
			}
			sleepUntil(start + seconds * SECOND);
			return System.nanoTime() - start;
		}

		void sendProbe() {
			synchronized (probes) {
				if ("load".equals(phase)) {
					probes.add(send(BenchRunner.this.api("/payments/probe-order").build(), probe));
				}
			}
		}

		void awaitRequests() {
			List<CompletableFuture<?>> all = new ArrayList<>(requests);
			synchronized (probes) {
				all.addAll(probes);
			}
			CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).join();
		}

		private CompletableFuture<Void> send(HttpRequest request, RequestStats stats) {
			long start = System.nanoTime();
			stats.sent();
			return http.sendAsync(request, BodyHandlers.discarding()).handle((response, error) -> {
				stats.finished(error == null && successful(response.statusCode()),
						TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
				return null;
			});
		}

		void pollMetrics() {
			if (!metricsPending.compareAndSet(false, true)) {
				return;
			}
			boolean measured = !"warmup".equals(phase);
			http.sendAsync(metricsRequest, BodyHandlers.ofString()).whenComplete((response, error) -> {
				try {
					if (error == null && successful(response.statusCode())) {
						Metrics sample = json.readValue(response.body(), Metrics.class);
						metrics = sample;
						if (measured) {
							peaks = peaks.include(sample);
						}
					}
					else {
						metrics = Metrics.UNAVAILABLE;
					}
				}
				catch (RuntimeException ex) {
					metrics = Metrics.UNAVAILABLE;
				}
				finally {
					metricsPending.set(false);
				}
			});
		}

		void drain() throws InterruptedException {
			duration = options.drain();
			phaseStart = System.nanoTime();
			phase = "outbox drain";
			long accepted = api.snapshot().ok() + warmup.snapshot().ok();
			long end = phaseStart + duration * SECOND;
			while (System.nanoTime() < end) {
				Metrics sample = metrics;
				if (sample.outboxReady() == 0 && sample.outboxInFlight() == 0
						&& sample.outboxCompleted() + sample.outboxFailed() + sample.outboxManualReview() >= accepted) {
					break;
				}
				TimeUnit.MILLISECONDS.sleep(250);
			}
		}

		void awaitIdleTomcat() throws InterruptedException {
			// Client timeouts can settle our futures while Tomcat is still processing the requests.
			phase = "waiting for Tomcat";
			Metrics previous = metrics;
			int idleSamples = 0;
			// A saturated server can still have a socket backlog after the last client timeout.
			long graceSeconds = API_TIMEOUT.toSeconds() + requests.size();
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(graceSeconds);
			while (System.nanoTime() < deadline) {
				Metrics current = metrics;
				if (current != previous) {
					idleSamples = current.tomcatBusy() == 0 ? idleSamples + 1 : 0;
					if (idleSamples == 2) {
						return;
					}
					previous = current;
				}
				TimeUnit.MILLISECONDS.sleep(100);
			}
			throw new IllegalStateException("Tomcat did not become idle before the next mode. Check for ongoing traffic.");
		}

		void render() {
			String currentPhase = phase;
			int total = duration;
			long elapsed = Math.max(0, Math.min(total * SECOND, System.nanoTime() - phaseStart));
			int progress = total > 0 ? (int) (elapsed * 100.0 / (total * SECOND)) : 0;
			Stats load = ("warmup".equals(currentPhase) ? warmup : api).snapshot();
			Stats query = probe.snapshot();
			Metrics sample = metrics;
			String outboxLine = outbox
					? String.format("%nOutbox   : READY=%s  IN_FLIGHT=%s  COMPLETED=%s  FAILED=%s  MANUAL_REVIEW=%s",
							value(sample.outboxReady()), value(sample.outboxInFlight()), value(sample.outboxCompleted()),
							value(sample.outboxFailed()), value(sample.outboxManualReview()))
					: "";
			String frame = String.format(Locale.ROOT, """
					=== Payment Lab Benchmark [mode=%s] (%s, %.1fs / %ds, %d rps) ===
					Progress : %s %3d%%  sent=%d  ok=%d  err=%d  inflight=%d
					HikariCP : %s %s/%s  active=%s  idle=%s  pending=%s%s
					Tomcat   : %s %s/%s  busy=%s  current=%s
					Latency  : API p50=%s  p95=%s | GET probe p95=%s (err=%d)%s
					""",
					mode, currentPhase, (double) elapsed / SECOND, total, options.rps(),
					gauge(progress, 100), progress, load.sent(), load.ok(), load.errors(), load.inflight(),
					gauge(sample.hikariActive(), sample.hikariMax()), value(sample.hikariActive()),
					value(sample.hikariMax()), value(sample.hikariActive()), value(sample.hikariIdle()),
					value(sample.hikariPending()), sample.hikariMax() > 0 && sample.hikariActive() >= sample.hikariMax()
							? "  [FULL]" : "",
					gauge(sample.tomcatBusy(), sample.tomcatMax()), value(sample.tomcatBusy()),
					value(sample.tomcatMax()), value(sample.tomcatBusy()), value(sample.tomcatCurrent()),
					ms(load.p50()), ms(load.p95()), ms(query.p95()), query.errors(), outboxLine);
			System.out.print((options.ansi() ? "\033[H\033[2J" : "") + frame);
			System.out.flush();
		}
	}

	private void printSummary(List<Summary> summaries) {
		System.out.println("\nPayment Lab Benchmark results");
		String format = "%-10s %5s %5s %6s %7s %7s %8s %8s %8s %7s %7s %7s %7s %7s%n";
		System.out.printf(format, "Mode", "Sent", "OK", "Errors", "Err %", "RPS", "API p50", "API p95",
				"GET p95", "GET err", "Pool A", "Pool P", "Busy", "READY");
		for (Summary run : summaries) {
			Stats api = run.api();
			double errorRate = api.sent() == 0 ? 0 : 100.0 * api.errors() / api.sent();
			System.out.printf(format, run.mode(), api.sent(), api.ok(), api.errors(),
					String.format(Locale.ROOT, "%.1f%%", errorRate),
					String.format(Locale.ROOT, "%.2f", (double) api.sent() * SECOND / run.measuredNanos()),
					ms(api.p50()), ms(api.p95()), ms(run.probe().p95()), run.probe().errors(),
					value(run.peaks().active()), value(run.peaks().pending()), value(run.peaks().busy()),
					value(run.peaks().ready()));
			if ("outbox".equals(run.mode())) {
				Metrics end = run.finalMetrics();
				System.out.printf("Outbox at end   READY=%s  IN_FLIGHT=%s  COMPLETED=%s  FAILED=%s  MANUAL_REVIEW=%s%n",
						value(end.outboxReady()), value(end.outboxInFlight()), value(end.outboxCompleted()),
						value(end.outboxFailed()), value(end.outboxManualReview()));
			}
		}
		System.out.println("Pool A/P = peak active/pending connections. Busy = peak Tomcat threads. READY = peak outbox READY.");
	}

	private static void sleepUntil(long deadline) throws InterruptedException {
		long remaining;
		while ((remaining = deadline - System.nanoTime()) > 0) {
			TimeUnit.NANOSECONDS.sleep(remaining);
		}
	}

	static String gauge(long amount, long max) {
		int full = max > 0 ? (int) Math.round(20 * Math.max(0, Math.min(1, (double) amount / max))) : 0;
		return "[" + "█".repeat(full) + "░".repeat(20 - full) + "]";
	}

	static long percentile(List<Long> samples, int percentile) {
		if (samples.isEmpty()) {
			return -1;
		}
		List<Long> sorted = new ArrayList<>(samples);
		sorted.sort(Long::compare);
		return sorted.get((int) Math.ceil(percentile / 100.0 * sorted.size()) - 1);
	}

	private static String value(long number) {
		return number < 0 ? "-" : Long.toString(number);
	}

	private static String ms(long number) {
		return number < 0 ? "-" : number + "ms";
	}

	private static final class RequestStats {

		private final List<Long> latencies = new ArrayList<>();
		private int sent;
		private int errors;

		synchronized void sent() {
			sent++;
		}

		synchronized void finished(boolean success, long millis) {
			if (success) {
				latencies.add(millis);
			}
			else {
				errors++;
			}
		}

		synchronized Stats snapshot() {
			int ok = latencies.size();
			return new Stats(sent, ok, errors, sent - ok - errors,
					percentile(latencies, 50), percentile(latencies, 95));
		}
	}

	private record Stats(int sent, int ok, int errors, int inflight, long p50, long p95) {}

	private record Peaks(int active, int pending, int busy, long ready) {

		Peaks include(Metrics sample) {
			return new Peaks(Math.max(active, sample.hikariActive()), Math.max(pending, sample.hikariPending()),
					Math.max(busy, sample.tomcatBusy()), Math.max(ready, sample.outboxReady()));
		}
	}

	private record Summary(String mode, Stats api, Stats probe, Peaks peaks, Metrics finalMetrics, long measuredNanos) {}

	private record Options(List<String> modes, String baseUrl, URI metricsUrl, int rps, int duration,
			int warmup, int drain, boolean ansi) {

		static Options parse(String[] args) {
			Map<String, String> values = new HashMap<>();
			Map<String, String> defaults = Map.of("mode", "all", "base-url", "http://127.0.0.1:8080",
					"metrics-url", "http://127.0.0.1:8082/bench/metrics",
					"rps", "8", "duration", "15", "warmup", "2", "drain", "10");
			defaults.forEach((key, fallback) -> values.put(key, System.getProperty("bench." + key, fallback)));
			boolean ansi = System.console() != null;
			for (String arg : args) {
				if ("--ansi".equals(arg) || "--plain".equals(arg)) {
					ansi = "--ansi".equals(arg);
					continue;
				}
				String[] option = arg.split("=", 2);
				if (option.length != 2 || !option[0].startsWith("--")
						|| !defaults.containsKey(option[0].substring(2))) {
					throw new IllegalArgumentException("Unknown benchmark option: " + arg);
				}
				values.put(option[0].substring(2), option[1]);
			}
			String mode = values.get("mode");
			if (!"all".equals(mode) && !MODES.contains(mode)) {
				throw new IllegalArgumentException("Mode must be all, tx-inside, tx-outside or outbox");
			}
			return new Options("all".equals(mode) ? MODES : List.of(mode),
					values.get("base-url").replaceFirst("/+$", ""), URI.create(values.get("metrics-url")),
					number(values, "rps", 1), number(values, "duration", 1),
					number(values, "warmup", 0), number(values, "drain", 0), ansi);
		}

		private static int number(Map<String, String> values, String key, int minimum) {
			int value = Integer.parseInt(values.get(key));
			if (value < minimum) {
				throw new IllegalArgumentException("--" + key + " must be at least " + minimum);
			}
			return value;
		}
	}
}
