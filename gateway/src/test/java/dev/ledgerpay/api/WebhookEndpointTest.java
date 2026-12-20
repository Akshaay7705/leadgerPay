package dev.ledgerpay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ledgerpay.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WebhookEndpointTest extends PostgresIntegrationTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcClient jdbc;

    @Test
    void createEndpointReturnsSecretOnceAndReplaysIdempotently() throws Exception {
        String key = "webhook-endpoint-" + java.util.UUID.randomUUID();
        String body = "{\"url\":\"http://localhost:9999/hooks\"}";

        MvcResult first = mockMvc.perform(post("/v1/webhook-endpoints")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.endpoint_id").isString())
                .andExpect(jsonPath("$.url").value("http://localhost:9999/hooks"))
                .andExpect(jsonPath("$.secret").isString())
                .andReturn();
        String firstBody = first.getResponse().getContentAsString();
        JsonNode json = objectMapper.readTree(firstBody);
        String endpointId = json.get("endpoint_id").asText();
        String secret = json.get("secret").asText();
        assertThat(secret).startsWith("whsec_").hasSizeGreaterThan(20);

        assertThat(jdbc.sql("SELECT secret FROM webhook_endpoints WHERE id = ?")
                .param(java.util.UUID.fromString(endpointId))
                .query(String.class)
                .single()).isEqualTo(secret);

        MvcResult replay = mockMvc.perform(post("/v1/webhook-endpoints")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        assertThat(replay.getResponse().getContentAsString()).isEqualTo(firstBody);
        assertThat(jdbc.sql("SELECT count(*) FROM webhook_endpoints WHERE id = ?")
                .param(java.util.UUID.fromString(endpointId))
                .query(Long.class)
                .single()).isEqualTo(1);

        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"http://localhost:9998/hooks\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("idempotency_key_conflict"));
    }

    @Test
    void createEndpointRequiresIdempotencyKeyAndValidHttpUrl() throws Exception {
        mockMvc.perform(post("/v1/webhook-endpoints")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"http://localhost:9999/hooks\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("idempotency_key_required"));

        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header("Idempotency-Key", "webhook-bad-" + java.util.UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"ftp://localhost/hooks\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("invalid_request"));

        mockMvc.perform(post("/v1/webhook-endpoints")
                        .header("Idempotency-Key", "webhook-missing-" + java.util.UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("invalid_request"));
    }
}
