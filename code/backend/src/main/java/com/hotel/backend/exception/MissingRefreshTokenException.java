package com.hotel.backend.exception;

/** An anonymous session check has no refresh cookie. Keep the existing 401 response. */
public final class MissingRefreshTokenException extends InvalidDataException {
    public MissingRefreshTokenException() {
        super("Invalid refresh token format");
    }
}
