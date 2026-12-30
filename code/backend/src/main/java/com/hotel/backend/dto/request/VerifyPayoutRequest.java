package com.hotel.backend.dto.request;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;

public record VerifyPayoutRequest(@NotNull Long version, @NotBlank String paymentId, @NotNull Long amount,
        @NotBlank String channel, @Size(max=80) String payerKey, @Size(max=100) String payer,
        @Size(max=100) String receiver, @Size(max=100) String receiverKey, @Size(max=220) String basis,
        @Size(max=220) String mandate, Instant expires, boolean verified, boolean revoke,
        @Valid RefundRecipientRequest account,
        boolean verifiedUnpaid, @Size(max=220) String reason) {}
