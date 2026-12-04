package com.example.paymentlab.bench;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.management.JMException;
import javax.management.MBeanServer;
import javax.management.ObjectName;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@Profile("bench")
public class BenchMetricsServer implements DisposableBean {

	private static final Logger log = LoggerFactory.getLogger(BenchMetricsServer.class);
	private static final String PATH = "/bench/metrics";
	private static final OutboxCounts UNAVAILABLE = new OutboxCounts(-1, -1, -1, -1, -1);

	private final HikariDataSource dataSource;
	private final JdbcClient jdbc;
	private final ObjectMapper json;
	private final MBeanServer mbeans = ManagementFactory.getPlatformMBeanServer();
	private final ObjectName threadPools = ObjectName.getInstance("Tomcat:type=ThreadPool,*");
	private final HttpServer server;
	private final ExecutorService outboxSampler = Executors.newSingleThreadExecutor();
	private final AtomicBoolean sampling = new AtomicBoolean();
	private volatile OutboxSample latest;

	public BenchMetricsServer(HikariDataSource dataSource, JdbcClient jdbc, ObjectMapper json,
			@Value("${payment.bench.metrics-port}") int port) throws IOException, JMException {
		this.dataSource = dataSource;
		this.jdbc = jdbc;
		this.json = json;
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
		server.createContext(PATH, this::handle);
		server.start();
	}

	public int getPort() {
		return server.getAddress().getPort();
	}

	private void handle(HttpExchange exchange) throws IOException {
		try (exchange) {
			if (!PATH.equals(exchange.getRequestURI().getPath())) {
				exchange.sendResponseHeaders(404, -1);
				return;
			}
			if (!"GET".equals(exchange.getRequestMethod())) {
				exchange.getResponseHeaders().set("Allow", "GET");
				exchange.sendResponseHeaders(405, -1);
				return;
			}
			Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
			byte[] body = json.writeValueAsBytes(snapshot(query));
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			exchange.getResponseBody().write(body);
		}
	}

	private Metrics snapshot(Map<String, String> query) {
		var pool = dataSource.getHikariPoolMXBean();
		int active = pool == null ? 0 : pool.getActiveConnections();
		int idle = pool == null ? 0 : pool.getIdleConnections();
		int pending = pool == null ? 0 : pool.getThreadsAwaitingConnection();
		int max = dataSource.getMaximumPoolSize();
		TomcatCounts tomcat = tomcatCounts();
		OutboxCounts outbox = UNAVAILABLE;
		if ("true".equals(query.get("includeOutbox")) && pending == 0 && active < max) {
			outbox = sampleOutbox(query.getOrDefault("orderPrefix", ""));
		}
		return new Metrics(active, idle, max, pending, tomcat.busy(), tomcat.current(), tomcat.max(),
				outbox.ready(), outbox.inFlight(), outbox.completed(), outbox.failed(), outbox.manualReview());
	}

	private OutboxCounts sampleOutbox(String prefix) {
		OutboxSample cached = latest;
		// A connection can become unavailable after the pool check. Keep JDBC off the HTTP thread.
		if (sampling.compareAndSet(false, true)) {
			outboxSampler.execute(() -> {
				try {
					var pool = dataSource.getHikariPoolMXBean();
					if (pool != null && pool.getThreadsAwaitingConnection() == 0
							&& pool.getActiveConnections() < dataSource.getMaximumPoolSize()) {
						latest = new OutboxSample(prefix, queryOutbox(prefix));
					}
				}
				catch (RuntimeException ex) {
					latest = new OutboxSample(prefix, UNAVAILABLE);
					log.debug("Outbox metrics query failed", ex);
				}
				finally {
					sampling.set(false);
				}
			});
		}
		return cached != null && cached.prefix().equals(prefix) ? cached.counts() : UNAVAILABLE;
	}

	private OutboxCounts queryOutbox(String prefix) {
		return jdbc.sql("""
				SELECT count(*) FILTER (WHERE status = 'READY') AS ready,
				       count(*) FILTER (WHERE status = 'IN_FLIGHT') AS in_flight,
				       count(*) FILTER (WHERE status = 'COMPLETED') AS completed,
				       count(*) FILTER (WHERE status = 'FAILED') AS failed,
				       count(*) FILTER (WHERE status = 'MANUAL_REVIEW') AS manual_review
				FROM outbox
				WHERE starts_with(order_id, :prefix)
				""")
				.param("prefix", prefix)
				.query((row, index) -> new OutboxCounts(row.getLong("ready"), row.getLong("in_flight"),
						row.getLong("completed"), row.getLong("failed"), row.getLong("manual_review")))
				.single();
	}

	private TomcatCounts tomcatCounts() {
		try {
			ObjectName connector = mbeans.queryNames(threadPools, null).stream()
					.filter(name -> name.getKeyProperty("name").contains("http-nio"))
					.sorted(java.util.Comparator.comparing((ObjectName name) ->
							!name.getKeyProperty("name").replace("\"", "").equals("http-nio-8080"))
							.thenComparing(ObjectName::getCanonicalName))
					.findFirst().orElse(null);
			if (connector != null) {
				return new TomcatCounts((int) mbeans.getAttribute(connector, "currentThreadsBusy"),
						(int) mbeans.getAttribute(connector, "currentThreadCount"),
						(int) mbeans.getAttribute(connector, "maxThreads"));
			}
		}
		catch (JMException ex) {
			log.debug("Tomcat metrics unavailable", ex);
		}
		return new TomcatCounts(-1, -1, -1);
	}

	private static Map<String, String> parseQuery(String rawQuery) {
		Map<String, String> query = new HashMap<>();
		if (rawQuery != null) {
			for (String entry : rawQuery.split("&")) {
				String[] pair = entry.split("=", 2);
				if (pair.length == 2) {
					query.put(pair[0], URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
				}
			}
		}
		return query;
	}

	@Override
	public void destroy() {
		server.stop(0);
		outboxSampler.shutdownNow();
	}

	private record TomcatCounts(int busy, int current, int max) {}
	private record OutboxCounts(long ready, long inFlight, long completed, long failed, long manualReview) {}
	private record OutboxSample(String prefix, OutboxCounts counts) {}
}
