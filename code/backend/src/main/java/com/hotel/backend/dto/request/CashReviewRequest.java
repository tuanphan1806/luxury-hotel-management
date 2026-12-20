package com.hotel.backend.dto.request;

import jakarta.validation.constraints.*;
import java.time.Instant;

/** Reconciliation is a record of an earlier event. It never authorizes a handover. */
public record CashReviewRequest(@NotNull Long version, @NotNull Action action,
        @NotBlank @Size(min=5,max=255) String evidence,
        @PastOrPresent Instant deliveredAt, boolean verified) {
    public enum Action { REPORT, RECORD, UNPAID, REPRICE }
}
