package dev.ledgerpay.api;

import dev.ledgerpay.common.JsonResponse;
import dev.ledgerpay.payments.WalletService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class WalletController {

    private final WalletService walletService;

    public WalletController(WalletService walletService) {
        this.walletService = walletService;
    }

    @PostMapping("/v1/wallets")
    public ResponseEntity<String> createWallet(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) WalletRequest request) {
        return toResponse(walletService.createWallet(idempotencyKey, request));
    }

    @GetMapping("/v1/wallets/{id}")
    public WalletResponse getWallet(@PathVariable String id) {
        return walletService.getWallet(id);
    }

    static ResponseEntity<String> toResponse(JsonResponse response) {
        return ResponseEntity.status(response.status())
                .contentType(MediaType.APPLICATION_JSON)
                .body(response.body());
    }
}
