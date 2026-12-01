package io.github.qx57.rag;

class RagException extends RuntimeException {
    private final String code;

    RagException(String code, String message) {
        super(message);
        this.code = code;
    }

    RagException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    String code() {
        return code;
    }

    static RagException invalid(String message) {
        return new RagException("invalid_input", message);
    }
}
