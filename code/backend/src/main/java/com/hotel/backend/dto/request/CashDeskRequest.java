package com.hotel.backend.dto.request;

import jakarta.validation.constraints.*;

/** The page nonce is never returned to another screen or used as an operator identity. */
public record CashDeskRequest(@NotNull Long version,
        @NotBlank @Pattern(regexp="[a-zA-Z0-9_-]{32,64}") String screen,
        @Pattern(regexp="DRAWER|OFF_SHIFT") String source,
        boolean confirmedUnpaid, @Size(max=500) String reason, Long expectedDrawer,
        @jakarta.validation.Valid VerifyPayoutRequest verification) {
    public CashDeskRequest(Long version, String screen, String source, boolean confirmedUnpaid,
                           String reason, Long expectedDrawer) {
        this(version, screen, source, confirmedUnpaid, reason, expectedDrawer, null);
    }

    public boolean verifiedStop() {
        return confirmedUnpaid && reason != null && reason.strip().length() >= 5;
    }
}
