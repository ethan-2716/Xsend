package io.github.xsend.core.web;

final class WebHttpException extends Exception {
    private final int status;
    private final String code;

    WebHttpException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    int getStatus() { return status; }
    String getCode() { return code; }
}
