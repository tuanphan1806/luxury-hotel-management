package com.hotel.backend.dto.response;

import java.time.LocalDateTime;
import java.util.List;

/** Server-calculated values shown to the operator, in whole VND. */
public record ExtensionPreview(
        Long reservationId, Long version, String status, List<String> rooms,
        LocalDateTime oldCheckOut, LocalDateTime newCheckOut,
        long oldTotal, long pricingDelta, long serviceDelta, long newTotal, long paid, long remaining) {}
