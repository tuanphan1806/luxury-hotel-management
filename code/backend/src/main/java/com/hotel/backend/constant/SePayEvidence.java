package com.hotel.backend.constant;

import java.util.Set;

/** Review reasons for which no bank movement has been established. */
public final class SePayEvidence {
    private SePayEvidence() {}

    public static final String INVALID_WEBHOOK = "SEPAY_INVALID_WEBHOOK";
    public static final String SUPERSEDED_PARTIAL = "SEPAY_SUPERSEDED_PARTIAL";
    public static final String LEGACY_DEBIT = "SEPAY_LEGACY_DEBIT_NEEDS_ORIGINAL";
    public static final String NEEDS_ORIGINAL = "SEPAY_NEEDS_ORIGINAL";
    public static final String CONFLICT = "SEPAY_RECEIPT_CONFLICT";
    public static final String PENDING_COMPLETION = "SEPAY_PENDING_COMPLETION";
    public static final Set<String> WITHHELD = Set.of(
            INVALID_WEBHOOK, LEGACY_DEBIT, NEEDS_ORIGINAL, CONFLICT, PENDING_COMPLETION);

    public static boolean withheld(String reason) {
        return reason != null && WITHHELD.contains(reason);
    }
}
