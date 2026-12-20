package dev.ledgerpay.webhooks;

import dev.ledgerpay.api.WebhookDeliveryResponse;
import dev.ledgerpay.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class WebhookDeliveryService {

    private static final Set<String> STATUSES = Set.of("PENDING", "DELIVERED", "DEAD");

    private final JdbcClient jdbc;

    public WebhookDeliveryService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<WebhookDeliveryResponse> listDeliveries(String status) {
        String filter = status == null || status.isBlank() ? null : status.toUpperCase();
        if (filter != null && !STATUSES.contains(filter)) {
            throw new ApiException("invalid_request", HttpStatus.BAD_REQUEST,
                    "status must be PENDING, DELIVERED or DEAD");
        }
        if (filter == null) {
            return jdbc.sql("""
                            SELECT id, event_id, event_sequence, event_type, aggregate_id,
                                   endpoint_id, status, attempts, last_error, created_at, updated_at
                            FROM webhook_deliveries
                            ORDER BY created_at, id
                            """)
                    .query((rs, rowNum) -> map(rs))
                    .list();
        }
        return jdbc.sql("""
                        SELECT id, event_id, event_sequence, event_type, aggregate_id,
                               endpoint_id, status, attempts, last_error, created_at, updated_at
                        FROM webhook_deliveries
                        WHERE status = ?
                        ORDER BY created_at, id
                        """)
                .param(filter)
                .query((rs, rowNum) -> map(rs))
                .list();
    }

    private static WebhookDeliveryResponse map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new WebhookDeliveryResponse(
                rs.getObject("id", UUID.class),
                rs.getObject("event_id", UUID.class),
                rs.getLong("event_sequence"),
                rs.getString("event_type"),
                rs.getString("aggregate_id"),
                rs.getObject("endpoint_id", UUID.class),
                rs.getString("status"),
                rs.getInt("attempts"),
                rs.getString("last_error"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
