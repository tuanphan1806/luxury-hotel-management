package com.hotel.backend.dto.response;

import com.hotel.backend.constant.RefundCompletionMethod;
import java.time.Instant;

/** Staff-only view. Never put this on a public reservation or customer receipt. */
public record CancellationReceipt(Long decision, String reference, Long version, String payer,
        String method, String holder, String receiver, boolean proxy, String mandate,
        Long verifier, Instant verifiedAt, String deliveredTo, Long operator, Instant transferredAt,
        RefundCompletionMethod result, Long drawer, String cashSource, boolean paid, boolean linked,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean roleUnconfirmed) {}
