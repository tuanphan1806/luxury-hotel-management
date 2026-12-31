package com.hotel.backend.integration;

import java.util.concurrent.atomic.AtomicInteger;

final class ReservationPhoneFixture {
    // Share the eight-digit suffix sequence across scenarios, including concurrent users.
    private static final AtomicInteger NEXT_SUFFIX = new AtomicInteger(64_000_000);

    private ReservationPhoneFixture() {}

    static String uniquePhone() {
        return "09" + NEXT_SUFFIX.getAndIncrement();
    }
}
