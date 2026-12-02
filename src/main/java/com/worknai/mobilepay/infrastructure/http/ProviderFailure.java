package com.worknai.mobilepay.infrastructure.http;

import com.worknai.mobilepay.common.ApiException;
import org.springframework.http.HttpStatus;

public class ProviderFailure extends RuntimeException {
    private final int status;
    private final boolean unsent;

    public ProviderFailure(int status, String code, boolean unsent) {
        super(code);
        this.status = status;
        this.unsent = unsent;
    }

    public boolean unsent() {
        return unsent;
    }

    public boolean notFound() {
        return status == 404;
    }

    public boolean transientFailure() {
        return status == 0 || status == 408 || status == 429 || status >= 500;
    }

    public ApiException onRead() {
        if (status == 429) {
            return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "PROVIDER_RATE_LIMITED");
        }
        if (status == 404 || status == 400 || status == 422) {
            return new ApiException(HttpStatus.valueOf(status), getMessage());
        }
        return ApiException.unavailable("PROVIDER_UNAVAILABLE");
    }
}
