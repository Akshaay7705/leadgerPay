package dev.ledgerpay.receiver;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReceiverController {

    private final ReceiverEventService receiverEventService;

    public ReceiverController(ReceiverEventService receiverEventService) {
        this.receiverEventService = receiverEventService;
    }

    @PostMapping("/hooks")
    public ResponseEntity<ReceiverEventService.WebhookAck> receiveHook(
            @RequestHeader(value = "Ledgerpay-Signature", required = false) String signatureHeader,
            @RequestBody(required = false) String rawBody) {
        ReceiverEventService.WebhookAck ack = receiverEventService.receive(
                signatureHeader, rawBody == null ? "" : rawBody);
        return ResponseEntity.ok(ack);
    }
}
