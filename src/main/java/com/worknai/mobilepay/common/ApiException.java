package com.worknai.mobilepay.common;

import org.springframework.http.HttpStatus;

public class ApiException extends RuntimeException {
    private final HttpStatus status;

    public ApiException(HttpStatus status, String code) {
        super(code);
        this.status = status;
    }

    public static class Throttled extends ApiException {
        private final long seconds;

        public Throttled(long milliseconds) {
            super(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED");
            this.seconds = Math.max(1, Math.ceilDiv(milliseconds, 1000L));
        }

        public long seconds() { return seconds; }
    }

    public HttpStatus status() {
        return status;
    }

    public static ApiException invalid(String code) {
        return new ApiException(HttpStatus.BAD_REQUEST, code);
    }

    public static ApiException conflict(String code) {
        return new ApiException(HttpStatus.CONFLICT, code);
    }

    public static ApiException missing() {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND");
    }

    public static ApiException unavailable(String code) {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, code);
    }
}
