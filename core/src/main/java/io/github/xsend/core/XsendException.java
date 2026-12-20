package io.github.xsend.core;

public class XsendException extends Exception {
    private final String code;

    public XsendException(String code, String message) {
        super(message);
        this.code = code;
    }

    public XsendException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
