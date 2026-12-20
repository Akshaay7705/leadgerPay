package dev.ledgerpay.webhooks;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.api.WebhookEndpointRequest;
import dev.ledgerpay.api.WebhookEndpointResponse;
import dev.ledgerpay.common.ApiException;
import dev.ledgerpay.common.JsonResponse;
import dev.ledgerpay.idempotency.IdempotencyClaim;
import dev.ledgerpay.idempotency.IdempotencyService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

@Service
public class WebhookEndpointService {

    static final String CREATE_ENDPOINT_ENDPOINT = "POST /v1/webhook-endpoints";

    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;
    private final IdempotencyService idempotencyService;
    private final TransactionTemplate transactionTemplate;
    private final SecureRandom secureRandom = new SecureRandom();

    public WebhookEndpointService(JdbcClient jdbc,
                                  ObjectMapper objectMapper,
                                  IdempotencyService idempotencyService,
                                  PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.idempotencyService = idempotencyService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public JsonResponse createEndpoint(String idempotencyKey, WebhookEndpointRequest request) {
        String url = validateUrl(request);
        String canonicalRequest = writeJson(new WebhookEndpointRequest(url));
        IdempotencyClaim claim = idempotencyService.claim(
                CREATE_ENDPOINT_ENDPOINT, idempotencyKey,
                IdempotencyService.requestHash(canonicalRequest),
                IdempotencyService.UNKNOWN_CURRENCY);
        if (claim.replayed()) {
            return new JsonResponse(claim.responseStatus(), claim.responseBody());
        }

        try {
            return transactionTemplate.execute(status -> {
                UUID endpointId = UUID.randomUUID();
                String secret = generateSecret();
                jdbc.sql("""
                                INSERT INTO webhook_endpoints (id, url, secret)
                                VALUES (?, ?, ?)
                                """)
                        .params(endpointId, url, secret)
                        .update();

                String responseBody = writeJson(
                        new WebhookEndpointResponse(endpointId.toString(), url, secret));
                idempotencyService.complete(CREATE_ENDPOINT_ENDPOINT, idempotencyKey,
                        claim.ownerToken(), HttpStatus.CREATED.value(), responseBody);
                return new JsonResponse(HttpStatus.CREATED.value(), responseBody);
            });
        } catch (RuntimeException exception) {
            idempotencyService.release(CREATE_ENDPOINT_ENDPOINT, idempotencyKey, claim.ownerToken());
            throw exception;
        }
    }

    private static String validateUrl(WebhookEndpointRequest request) {
        if (request == null || request.url() == null || request.url().isBlank()) {
            throw new ApiException("invalid_request", HttpStatus.BAD_REQUEST, "url is required");
        }
        String url = request.url();
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException exception) {
            throw new ApiException("invalid_request", HttpStatus.BAD_REQUEST, "url is not valid");
        }
        if (uri.getScheme() == null
                || (!"http".equalsIgnoreCase(uri.getScheme())
                && !"https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null) {
            throw new ApiException("invalid_request", HttpStatus.BAD_REQUEST,
                    "url must be an http or https URL");
        }
        return url;
    }

    private String generateSecret() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return "whsec_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not serialize response", exception);
        }
    }
}
