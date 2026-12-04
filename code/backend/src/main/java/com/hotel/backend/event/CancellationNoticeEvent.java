package com.hotel.backend.event;

/** Published inside the transaction that changes the reservation or refund. */
public record CancellationNoticeEvent(Long cancellationId, String refundId, String type) {}
