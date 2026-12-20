package dev.ledgerpay.provider;

public class PaymentProviderException extends RuntimeException {

    private final String code;

    public PaymentProviderException(String code, String message) {
        super(message);
        this.code = code;
    }

    public PaymentProviderException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
