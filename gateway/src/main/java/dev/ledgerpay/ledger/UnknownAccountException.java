package dev.ledgerpay.ledger;

public class UnknownAccountException extends RuntimeException {

    public UnknownAccountException(String message) {
        super(message);
    }
}
