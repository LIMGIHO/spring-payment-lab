package com.example.paymentlab.payment.gateway;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.TimeoutException;

import com.example.paymentlab.payment.api.PaymentRequest;
import com.example.paymentlab.payment.domain.PaymentStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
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
	public PaymentStatus approve(PaymentRequest request) {
		try {
			PgApprovalResponse response = restClient.post()
					.uri("/pg/approvals")
					.contentType(MediaType.APPLICATION_JSON)
					.body(request)
					.retrieve()
					.body(PgApprovalResponse.class);

			if (response == null || response.status() == null) {
				throw new PaymentGatewayException(
						request.orderId(),
						PaymentGatewayErrorCode.PG_COMMUNICATION_ERROR,
						"PG 승인 응답 본문이 비어 있어 결과를 확인할 수 없습니다.",
						null
				);
			}
			if ("APPROVED".equals(response.status())) {
				return PaymentStatus.APPROVED;
			}
			if ("DECLINED".equals(response.status())) {
				throw new PaymentGatewayException(
						request.orderId(),
						PaymentGatewayErrorCode.PG_DECLINED,
						"결제사가 승인을 거절했습니다.",
						null
				);
			}
			throw new PaymentGatewayException(
					request.orderId(),
					PaymentGatewayErrorCode.PG_COMMUNICATION_ERROR,
					"예상하지 못한 PG 응답 상태입니다: " + response.status(),
					null
			);
		}
		catch (PaymentGatewayException e) {
			throw e;
		}
		catch (HttpClientErrorException e) {
			if (e.getStatusCode().value() == 422) {
				throw new PaymentGatewayException(
						request.orderId(),
						PaymentGatewayErrorCode.PG_DECLINED,
						"결제사가 승인을 거절했습니다.",
						e
				);
			}
			throw new PaymentGatewayException(
					request.orderId(),
					PaymentGatewayErrorCode.PG_COMMUNICATION_ERROR,
					"PG 응답 오류(HTTP " + e.getStatusCode().value() + ")로 승인 여부를 확인할 수 없습니다.",
					e
			);
		}
		catch (RestClientResponseException e) {
			throw new PaymentGatewayException(
					request.orderId(),
					PaymentGatewayErrorCode.PG_COMMUNICATION_ERROR,
					"PG 서버 오류(HTTP " + e.getStatusCode().value() + ")로 승인 여부를 확인할 수 없습니다.",
					e
			);
		}
		catch (RestClientException e) {
			throw classifyClientException(request.orderId(), e);
		}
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
