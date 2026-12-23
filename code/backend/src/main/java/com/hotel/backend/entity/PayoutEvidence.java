package com.hotel.backend.entity;

import java.time.Instant;

/** Evidence recorded at the desk, not a retroactive change to a payer or stay agreement. */
public record PayoutEvidence(String refund, String payment, Long booking, long amount, String channel,
                             String payerKey, String payer, String receiverKey, String receiver,
                             String basis, String mandate, Instant expires, String account,
                             Long verifier, Instant verifiedAt, boolean revoked, Instant revokedAt,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                             Cancellation cancellation) {
    public record Cancellation(String sourceKey, Long decision, Long version, String receipt,
                               String holder, boolean destinationChanged, java.util.Set<String> retiredMandates,
                               @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                               Instant uncertainAt,
                               @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                               Boolean transferredRight) {
        public Cancellation {
            retiredMandates = retiredMandates == null ? java.util.Set.of() : java.util.Set.copyOf(retiredMandates);
        }

        Cancellation changed(boolean value) {
            return new Cancellation(sourceKey, decision, version, receipt, holder, value, retiredMandates, null, transferredRight);
        }
    }

    public PayoutEvidence(String refund, String payment, Long booking, long amount, String channel,
            String payerKey, String payer, String receiverKey, String receiver, String basis, String mandate,
            Instant expires, String account, Long verifier, Instant verifiedAt, boolean revoked, Instant revokedAt) {
        this(refund, payment, booking, amount, channel, payerKey, payer, receiverKey, receiver, basis,
                mandate, expires, account, verifier, verifiedAt, revoked, revokedAt, null);
    }

    public PayoutEvidence withUncertainReport(Instant at) {
        var c = cancellation;
        if (c == null || java.util.Objects.equals(c.uncertainAt(), at)) return this;
        return new PayoutEvidence(refund, payment, booking, amount, channel, payerKey, payer, receiverKey,
                receiver, basis, mandate, expires, account, verifier, verifiedAt, revoked, revokedAt,
                new Cancellation(c.sourceKey(), c.decision(), c.version(), c.receipt(), c.holder(),
                        c.destinationChanged(), c.retiredMandates(), at, c.transferredRight()));
    }

    public PayoutEvidence changeDestination() {
        if (cancellation == null) return invalidate();
        if (revoked) return this;
        return invalidate(cancellation.changed(true));
    }

    public PayoutEvidence invalidate() {
        return invalidate(cancellation == null ? null : cancellation.changed(false));
    }

    private PayoutEvidence invalidate(Cancellation context) {
        return new PayoutEvidence(refund, payment, booking, amount, channel, payerKey, payer, receiverKey,
                receiver, basis, mandate, expires, account, verifier, verifiedAt, true, revokedAt == null ? Instant.now() : revokedAt, context);
    }
}
