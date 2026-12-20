package com.hotel.backend.entity;

import java.time.Instant;

/** Evidence recorded at the desk, not a retroactive change to a payer or stay agreement. */
public record PayoutEvidence(String refund, String payment, Long booking, long amount, String channel,
                             String payerKey, String payer, String receiverKey, String receiver,
                             String basis, String mandate, Instant expires, String account,
                             Long verifier, Instant verifiedAt, boolean revoked, Instant revokedAt) {
    public PayoutEvidence invalidate() {
        return new PayoutEvidence(refund, payment, booking, amount, channel, payerKey, payer, receiverKey,
                receiver, basis, mandate, expires, account, verifier, verifiedAt, true, revokedAt == null ? Instant.now() : revokedAt);
    }
}
