package com.hotel.backend.entity;

import java.util.Map;

/** Immutable instruction. Null slot means an intentional payment to the order.
 * A null instruction belongs to the pre-existing payment workflows. */
public record StayTender(Long slotId, Long roomId, String roomName, long payerId, long operatorId, long shiftId,
                         Map<String, Long> before, Map<String, Long> requested) {}
