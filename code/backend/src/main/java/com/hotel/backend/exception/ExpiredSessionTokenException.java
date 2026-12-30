package com.hotel.backend.exception;

/** Distinguishes an expired, verified session from an invalid token. */
public final class ExpiredSessionTokenException extends InvalidDataException {
    public ExpiredSessionTokenException() {
        super("Phiên đăng nhập đã hết hạn, vui lòng đăng nhập lại");
    }
}
