package com.hotel.backend.dto.response;

/** Safe next action for a booking whose deposit QR response was lost or refused. */
public record DepositRecovery(State state, String transactionId) {
    public enum State { NO_STOCK, EXPIRED, RESUME, RETRY, RECEIVED, CHECK }

    public static DepositRecovery of(State state) {
        return new DepositRecovery(state, null);
    }
}
