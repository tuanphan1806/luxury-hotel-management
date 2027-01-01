package com.hotel.backend.dto.response;

import java.time.Instant;
import java.util.List;

public record BankDebitReview(String snapshot, String holder, String receiver, String mandate, Instant reported, boolean wrongDestination, boolean reopenAllowed,
        boolean unclassified, long pendingAmount, long unallocated, List<Movement> debits,
        List<Movement> credits, List<Decision> history) {
    public record Movement(String id, Long version, String reference, Long amount, Instant occurred,
                           Instant received, String attempt, boolean eligible, boolean legacy, boolean wrongDestination,
                           boolean awaitingEvidence, boolean supportingNotice) {}
    public record Decision(String finding, Instant at, Long reviewer, String reference, String evidence,
                           long amount, Long revision, Long operator, Instant started, Instant occurred) {}
}
