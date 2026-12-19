package com.equipops.shared.idempotency;

public record CommandResult<T>(int status, T body) {

    public boolean isSuccess() {
        return status >= 200 && status < 300;
    }
}
