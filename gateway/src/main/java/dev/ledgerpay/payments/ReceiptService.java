package dev.ledgerpay.payments;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.common.LedgerPayProperties;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

@Service
public class ReceiptService {

    private final ObjectMapper objectMapper;
    private final byte[] secret;

    public ReceiptService(ObjectMapper objectMapper, LedgerPayProperties properties) {
        if (properties.getReceiptSecret() == null || properties.getReceiptSecret().isBlank()) {
            throw new IllegalStateException("ledgerpay.receipt-secret must be set");
        }
        this.objectMapper = objectMapper;
        this.secret = properties.getReceiptSecret().getBytes(StandardCharsets.UTF_8);
    }

    public String issue(UUID invoiceId, String resourceId, Instant expiresAt) {
        ReceiptPayload payload = new ReceiptPayload(invoiceId, resourceId, expiresAt.getEpochSecond());
        try {
            byte[] json = objectMapper.writeValueAsBytes(payload);
            String payloadPart = Base64.getUrlEncoder().withoutPadding().encodeToString(json);
            String signaturePart = Base64.getUrlEncoder().withoutPadding().encodeToString(sign(payloadPart));
            return "v1." + payloadPart + "." + signaturePart;
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not serialize receipt payload", exception);
        }
    }

    public Optional<ReceiptPayload> verify(String token) {
        if (token == null) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || !"v1".equals(parts[0])) {
            return Optional.empty();
        }
        try {
            byte[] providedSignature = Base64.getUrlDecoder().decode(parts[2]);
            byte[] expectedSignature = sign(parts[1]);
            if (!MessageDigest.isEqual(expectedSignature, providedSignature)) {
                return Optional.empty();
            }
            byte[] json = Base64.getUrlDecoder().decode(parts[1]);
            ReceiptPayload payload = objectMapper.readValue(json, ReceiptPayload.class);
            if (!Instant.ofEpochSecond(payload.exp()).isAfter(Instant.now())) {
                return Optional.empty();
            }
            return Optional.of(payload);
        } catch (IOException | RuntimeException exception) {
            return Optional.empty();
        }
    }

    private byte[] sign(String payloadPart) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(payloadPart.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException | InvalidKeyException exception) {
            throw new IllegalStateException("HmacSHA256 is not available", exception);
        }
    }

    public record ReceiptPayload(UUID invoiceId, String resourceId, long exp) {
    }
}
