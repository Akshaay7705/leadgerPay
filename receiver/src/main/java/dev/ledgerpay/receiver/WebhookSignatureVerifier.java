package dev.ledgerpay.receiver;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;

@Component
public class WebhookSignatureVerifier {

    private final String secret;
    private final Duration timestampTolerance;

    public WebhookSignatureVerifier(
            @Value("${receiver.webhook-secret}") String secret,
            @Value("${receiver.timestamp-tolerance:PT5M}") Duration timestampTolerance) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("receiver.webhook-secret must be set");
        }
        this.secret = secret;
        this.timestampTolerance = timestampTolerance;
    }

    public void verify(String signatureHeader, String rawBody) {
        verify(signatureHeader, rawBody, Instant.now().getEpochSecond());
    }

    void verify(String signatureHeader, String rawBody, long nowEpochSeconds) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw invalid("Missing Ledgerpay-Signature header");
        }
        Long timestamp = null;
        String providedSignature = null;
        for (String part : signatureHeader.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("t=")) {
                if (timestamp != null) {
                    throw invalid("Duplicate timestamp in signature header");
                }
                try {
                    timestamp = Long.parseLong(trimmed.substring(2));
                } catch (NumberFormatException exception) {
                    throw invalid("Invalid timestamp in signature header");
                }
            } else if (trimmed.startsWith("v1=")) {
                if (providedSignature != null) {
                    throw invalid("Duplicate v1 signature in signature header");
                }
                providedSignature = trimmed.substring(3).trim();
            }
        }
        if (timestamp == null || providedSignature == null) {
            throw invalid("Signature header must contain t and v1");
        }
        if (Math.abs(nowEpochSeconds - timestamp) > timestampTolerance.toSeconds()) {
            throw invalid("Signature timestamp is outside the allowed tolerance");
        }

        String expectedSignature = sign(timestamp, rawBody);
        boolean matches = MessageDigest.isEqual(
                expectedSignature.getBytes(StandardCharsets.US_ASCII),
                providedSignature.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
        if (!matches) {
            throw invalid("Signature does not match the request body");
        }
    }

    private String sign(long timestampSeconds, String rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(
                    (timestampSeconds + "." + rawBody).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException | InvalidKeyException exception) {
            throw new IllegalStateException("HMAC-SHA256 is not available", exception);
        }
    }

    private static ApiException invalid(String message) {
        return new ApiException("invalid_signature", HttpStatus.UNAUTHORIZED, message);
    }
}
