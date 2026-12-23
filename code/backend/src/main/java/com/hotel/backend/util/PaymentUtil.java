package com.hotel.backend.util;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * Shared helpers for payment records that are independent from any provider.
 */
public final class PaymentUtil {

    public static final ZoneId HOTEL_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private PaymentUtil() {
    }

    /** Legacy payment and hold columns store hotel wall time without an offset. */
    public static LocalDateTime hotelNow() {
        return LocalDateTime.now(HOTEL_ZONE);
    }

    public static String generateTxnRef(String scope) {
        return scope + "_" + System.currentTimeMillis();
    }
}
