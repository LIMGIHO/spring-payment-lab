package com.example.paymentlab.payment.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import com.example.paymentlab.fakepg.FakePgServer;
import com.example.paymentlab.payment.api.PaymentRequest;
import com.example.paymentlab.payment.domain.PaymentStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatusCode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class PaymentGatewayFailureClassificationTest {

	@Test
	void classifiesClosedPortAsConnectionFailure() throws IOException {
		int closedPort;
		try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			closedPort = socket.getLocalPort();
		}

		HttpPaymentGateway gateway = createGateway("http://127.0.0.1:" + closedPort, Duration.ofMillis(300));
		assertCode(() -> gateway.lookup("conn-fail-001"), PaymentGatewayErrorCode.PG_CONNECTION_FAILED);

		assertThatThrownBy(() -> gateway.approve(new PaymentRequest("conn-fail-001", 15000), "test-key"))
				.isInstanceOf(PaymentGatewayException.class)
				.satisfies(ex -> {
					PaymentGatewayException pgEx = (PaymentGatewayException) ex;
					assertThat(pgEx.getErrorCode()).isEqualTo(PaymentGatewayErrorCode.PG_CONNECTION_FAILED);
					assertThat(pgEx.getHttpStatus()).isEqualTo(503);
					assertThat(pgEx.getStatus()).isEqualTo(PaymentStatus.FAILED);
					assertThat(pgEx.getCode()).isEqualTo("PG_CONNECTION_FAILED");
				});
	}

	@Test
	void classifiesMidConnectionDropAsUnknownNotConnectionFailure() throws Exception {
		try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			int port = serverSocket.getLocalPort();
			Thread acceptor = new Thread(() -> {
				try (Socket client = serverSocket.accept()) {
					client.getInputStream().read();
					client.close();
				}
				catch (IOException ignored) {
				}
			});
			acceptor.start();

			HttpPaymentGateway gateway = createGateway("http://127.0.0.1:" + port, Duration.ofMillis(500));

			assertThatThrownBy(() -> gateway.approve(new PaymentRequest("drop-001", 15000), "test-key"))
					.isInstanceOf(PaymentGatewayException.class)
					.satisfies(ex -> {
						PaymentGatewayException pgEx = (PaymentGatewayException) ex;
						assertThat(pgEx.getErrorCode()).isEqualTo(PaymentGatewayErrorCode.PG_COMMUNICATION_ERROR);
						assertThat(pgEx.getHttpStatus()).isEqualTo(502);
						assertThat(pgEx.getStatus()).isEqualTo(PaymentStatus.UNKNOWN);
						assertThat(pgEx.getCode()).isEqualTo("PG_COMMUNICATION_ERROR");
					});

			acceptor.join(1000);
		}
	}

	@Test
	void classifiesBodyStallAfterHeadersAsUnknown() throws Exception {
		try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			int port = serverSocket.getLocalPort();
			Thread acceptor = new Thread(() -> {
				try (Socket client = serverSocket.accept()) {
					InputStream in = client.getInputStream();
					byte[] buffer = new byte[1024];
					in.read(buffer);

					OutputStream out = client.getOutputStream();
					out.write(("HTTP/1.1 200 OK\r\n"
							+ "Content-Type: application/json\r\n"
							+ "Content-Length: 50\r\n"
							+ "\r\n"
							+ "{\"orderId\":\"body-").getBytes(StandardCharsets.UTF_8));
					out.flush();

					Thread.sleep(800);
				}
				catch (IOException | InterruptedException ignored) {
				}
			});
			acceptor.start();

			HttpPaymentGateway gateway = createGateway("http://127.0.0.1:" + port, Duration.ofMillis(300));

			// JDK 17 HttpResponseInputStream은 본문 읽기 중 타임아웃 취소 시 HttpTimeoutException 대신
			// IOException("closed")를 던져 502(PG_COMMUNICATION_ERROR)가 될 수 있으나, 반드시 UNKNOWN이어야 한다.
			assertThatThrownBy(() -> gateway.approve(new PaymentRequest("body-delay-001", 15000), "test-key"))
					.isInstanceOf(PaymentGatewayException.class)
					.satisfies(ex -> {
						PaymentGatewayException pgEx = (PaymentGatewayException) ex;
						assertThat(pgEx.getStatus()).isEqualTo(PaymentStatus.UNKNOWN);
						assertThat(pgEx.getErrorCode()).isIn(
								PaymentGatewayErrorCode.PG_COMMUNICATION_ERROR,
								PaymentGatewayErrorCode.PG_READ_TIMEOUT
						);
						assertThat(pgEx.getHttpStatus()).isIn(502, 504);
					});

			acceptor.join(1500);
		}
	}

	@Test
	void lookupReturnsStoredStatusAndEmptyOnlyFor404() throws Exception {
		try (FakePgServer pg = new FakePgServer(0, Duration.ZERO)) {
			pg.start();
			HttpPaymentGateway gateway = createGateway(pg.getBaseUrl(), Duration.ofSeconds(2));
			assertThat(gateway.lookup("missing")).isEmpty();
			assertThat(gateway.approve(new PaymentRequest("order+plus", 15000), "plus-key"))
					.isEqualTo(PaymentStatus.APPROVED);
			assertThat(gateway.lookup("order+plus")).contains(PaymentStatus.APPROVED);
			assertCode(() -> gateway.approve(new PaymentRequest("decline-test", 15000), "decline-key"),
					PaymentGatewayErrorCode.PG_DECLINED);
			assertThat(gateway.lookup("decline-test")).contains(PaymentStatus.DECLINED);
			assertCode(() -> gateway.approve(new PaymentRequest("error-test", 15000), "error-key"),
					PaymentGatewayErrorCode.PG_COMMUNICATION_ERROR);
			assertThat(gateway.approve(new PaymentRequest("after-error", 15000), "error-key"))
					.isEqualTo(PaymentStatus.APPROVED);
		}
	}

	@ParameterizedTest
	@ValueSource(ints = {409, 422, 500})
	void lookupMapsHttpErrorsToUnknown(int code) {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		server.expect(requestTo("/pg/approvals/test")).andRespond(withStatus(HttpStatusCode.valueOf(code)));
		assertCode(() -> new HttpPaymentGateway(builder.build()).lookup("test"),
				PaymentGatewayErrorCode.PG_COMMUNICATION_ERROR);
		server.verify();
	}

	@Test
	void lookupMapsTimeoutAndEofWithoutClaimingNotFound() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		server.expect(requestTo("/pg/approvals/timeout")).andRespond(withException(new SocketTimeoutException()));
		server.expect(requestTo("/pg/approvals/eof")).andRespond(withException(new EOFException()));
		HttpPaymentGateway gateway = new HttpPaymentGateway(builder.build());
		assertCode(() -> gateway.lookup("timeout"), PaymentGatewayErrorCode.PG_READ_TIMEOUT);
		assertCode(() -> gateway.lookup("eof"), PaymentGatewayErrorCode.PG_COMMUNICATION_ERROR);
		server.verify();
	}

	private static void assertCode(Runnable call, PaymentGatewayErrorCode code) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(PaymentGatewayException.class,
				ex -> assertThat(ex.getErrorCode()).isEqualTo(code));
	}

	private static HttpPaymentGateway createGateway(String baseUrl, Duration timeout) {
		PaymentGatewayProperties props = new PaymentGatewayProperties(URI.create(baseUrl), timeout, timeout);
		RestClient restClient = new PaymentGatewayConfig().paymentGatewayRestClient(props);
		return new HttpPaymentGateway(restClient);
	}
}
