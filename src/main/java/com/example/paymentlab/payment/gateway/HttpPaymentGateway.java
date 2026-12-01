package com.example.paymentlab.payment.gateway;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.Optional;
import java.util.concurrent.TimeoutException;

import com.example.paymentlab.payment.api.PaymentRequest;
import com.example.paymentlab.payment.domain.PaymentStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Component
public class HttpPaymentGateway implements PaymentGateway {

	private final RestClient restClient;

	public HttpPaymentGateway(RestClient paymentGatewayRestClient) {
		this.restClient = paymentGatewayRestClient;
	}

	@Override
	public PaymentStatus approve(PaymentRequest request, String idempotencyKey) {
		try {
			PaymentStatus status = readStatus(request.orderId(), restClient.post()
					.uri("/pg/approvals")
					.header("Idempotency-Key", idempotencyKey)
					.contentType(MediaType.APPLICATION_JSON)
					.body(request)
					.retrieve()
					.body(PgApprovalResponse.class));
			if (status == PaymentStatus.DECLINED) {
				throw declined(request.orderId(), null);
			}
			return status;
		}
		catch (RestClientException e) {
			throw mapException(request.orderId(), e, true);
		}
	}

	@Override
	public Optional<PaymentStatus> lookup(String orderId) {
		try {
			return Optional.of(readStatus(orderId, restClient.get()
					.uri("/pg/approvals/{orderId}", orderId)
					.retrieve()
					.body(PgApprovalResponse.class)));
		}
		catch (RestClientResponseException e) {
			if (e.getStatusCode().value() == 404) {
				return Optional.empty();
			}
			throw mapException(orderId, e, false);
		}
		catch (RestClientException e) {
			throw mapException(orderId, e, false);
		}
	}

	private static PaymentStatus readStatus(String orderId, PgApprovalResponse response) {
		String status = response == null ? null : response.status();
		if ("APPROVED".equals(status)) {
			return PaymentStatus.APPROVED;
		}
		if ("DECLINED".equals(status)) {
			return PaymentStatus.DECLINED;
		}
		throw new PaymentGatewayException(orderId, PaymentGatewayErrorCode.PG_COMMUNICATION_ERROR,
				"예상하지 못한 PG 응답 상태입니다: " + status, null);
	}

	private static PaymentGatewayException mapException(String orderId, RestClientException e, boolean approving) {
		if (e instanceof RestClientResponseException responseError) {
			int status = responseError.getStatusCode().value();
			if (approving && status == 422) {
				return declined(orderId, e);
			}
			return new PaymentGatewayException(orderId, PaymentGatewayErrorCode.PG_COMMUNICATION_ERROR,
					"PG 응답 오류(HTTP " + status + ")로 승인 여부를 확인할 수 없습니다.", e);
		}
		return classifyClientException(orderId, e);
	}

	private static PaymentGatewayException declined(String orderId, Throwable cause) {
		return new PaymentGatewayException(orderId, PaymentGatewayErrorCode.PG_DECLINED,
				"결제사가 승인을 거절했습니다.", cause);
	}

	private static PaymentGatewayException classifyClientException(String orderId, RestClientException e) {
		if (hasCause(e, HttpConnectTimeoutException.class) || hasCause(e, ConnectException.class)) {
			return new PaymentGatewayException(
					orderId,
					PaymentGatewayErrorCode.PG_CONNECTION_FAILED,
					"이번 시도에서 PG 서버에 연결하지 못했습니다.",
					e
			);
		}
		if (hasCause(e, HttpTimeoutException.class)
				|| hasCause(e, SocketTimeoutException.class)
				|| hasCause(e, TimeoutException.class)) {
			return new PaymentGatewayException(
					orderId,
					PaymentGatewayErrorCode.PG_READ_TIMEOUT,
					"PG 응답 대기 시간이 초과되어 승인 여부를 확인할 수 없습니다.",
					e
			);
		}
		return new PaymentGatewayException(
				orderId,
				PaymentGatewayErrorCode.PG_COMMUNICATION_ERROR,
				"PG 통신 중 오류가 발생해 승인 여부를 확인할 수 없습니다.",
				e
		);
	}

	private static boolean hasCause(Throwable throwable, Class<? extends Throwable> targetType) {
		Throwable current = throwable;
		while (current != null) {
			if (targetType.isInstance(current)) {
				return true;
			}
			current = current.getCause();
		}
		return false;
	}

	private record PgApprovalResponse(String orderId, long amount, String status, String reason) {
	}
}
