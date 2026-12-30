package com.hotel.backend.dto.request;

import jakarta.validation.constraints.*;

public record ReviewBankDebitRequest(@NotNull Long version, @NotBlank String eventId,
        @NotNull Long eventVersion, Long revision, @NotBlank String recipientId,
        @NotNull Long recipientVersion, @NotBlank @Size(max=64) String snapshot,
        @NotNull Finding finding, @NotBlank @Size(max=160) String evidence, Confirmation confirmation) {
    public enum Confirmation {
        ORIGINAL_PAYMENT_AND_DESTINATION, REJECTED_NO_LATE_DEBIT, RETURN_FINAL_NO_LATE_DEBIT, VERIFIED_MISDIRECTED
    }
    // Structured results of the operator's bank check. A free-text note cannot set a result.
    public enum Finding { PENDING, WRONG_DESTINATION, BANK_DELAY, NOT_DEBITED, RETURNED }
}
