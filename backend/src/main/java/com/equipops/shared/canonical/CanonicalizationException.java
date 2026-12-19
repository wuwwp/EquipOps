package com.equipops.shared.canonical;

public class CanonicalizationException extends RuntimeException {

    public enum ErrorKind {
        BOM,
        INVALID_ENCODING,
        DUPLICATE_KEY,
        INVALID_JSON,
        EXPONENT_NOT_ALLOWED,
        DECIMAL_PRECISION_EXCEEDED,
        INVALID_QUERY_ENCODING,
        INVALID_REQUEST_PART
    }

    private final ErrorKind kind;

    public CanonicalizationException(ErrorKind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public CanonicalizationException(ErrorKind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public ErrorKind kind() {
        return kind;
    }
}
