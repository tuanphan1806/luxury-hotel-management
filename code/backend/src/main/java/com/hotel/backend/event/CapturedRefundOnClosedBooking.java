package com.hotel.backend.event;

/** A separately captured transfer needs to be returned after the booking was closed. */
public record CapturedRefundOnClosedBooking(long reservationId, String refundId) {}
