package com.hotel.backend.exception;

/** A newer session may already own the browser's cookie. Reject without overwriting it. */
public final class SupersededRefreshTokenException extends InvalidDataException {
    public SupersededRefreshTokenException(String message) {
        super(message);
    }
}
