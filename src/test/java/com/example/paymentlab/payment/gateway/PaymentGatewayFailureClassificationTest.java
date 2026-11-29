package com.example.paymentlab.payment.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import com.example.paymentlab.payment.api.PaymentRequest;
import com.example.paymentlab.payment.application.PaymentService;
import com.example.paymentlab.payment.domain.Payment;
import com.example.paymentlab.payment.domain.PaymentStatus;
import com.example.paymentlab.payment.repository.PaymentRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

@ExtendWith(OutputCaptureExtension.class)
class PaymentGatewayFailureClassificationTest {

	@Test
	void classifiesClosedPortAsConnectionFailure() throws IOException {
		int closedPort;
		try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			closedPort = socket.getLocalPort();
		}

		HttpPaymentGateway gateway = createGateway("http://127.0.0.1:" + closedPort, Duration.ofMillis(300));

		assertThatThrownBy(() -> gateway.approve(new PaymentRequest("conn-fail-001", 15000)))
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

			assertThatThrownBy(() -> gateway.approve(new PaymentRequest("drop-001", 15000)))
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
			assertThatThrownBy(() -> gateway.approve(new PaymentRequest("body-delay-001", 15000)))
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
	void logsElapsedMsAndCauseEvenWhenGatewayThrowsTimeout(CapturedOutput output) {
		PaymentGateway timeoutGateway = request -> {
			throw new PaymentGatewayException(
					request.orderId(),
					PaymentGatewayErrorCode.PG_READ_TIMEOUT,
					"timeout",
					null
			);
		};
		PaymentRepository paymentRepository = mock(PaymentRepository.class);
		Payment pending = Payment.pending("delay-log-001", 15000, Instant.now());
		when(paymentRepository.saveAndFlush(any(Payment.class))).thenReturn(pending);
		when(paymentRepository.findById(any())).thenReturn(Optional.of(pending));
		TransactionTemplate transactionTemplate = new TransactionTemplate(mock(PlatformTransactionManager.class));

		PaymentService service = new PaymentService(timeoutGateway, paymentRepository, transactionTemplate);

		assertThatThrownBy(() -> service.pay(new PaymentRequest("delay-log-001", 15000)))
				.isInstanceOf(PaymentGatewayException.class);

		assertThat(output.getOut())
				.contains("PG call start orderId=delay-log-001 amount=15000")
				.contains("PG call end orderId=delay-log-001 outcome=UNKNOWN(PG_READ_TIMEOUT) cause=PaymentGatewayException elapsedMs=");
	}

	private static HttpPaymentGateway createGateway(String baseUrl, Duration timeout) {
		PaymentGatewayProperties props = new PaymentGatewayProperties(URI.create(baseUrl), timeout, timeout);
		RestClient restClient = new PaymentGatewayConfig().paymentGatewayRestClient(props);
		return new HttpPaymentGateway(restClient);
	}
}
