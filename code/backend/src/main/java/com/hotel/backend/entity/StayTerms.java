package com.hotel.backend.entity;

import com.hotel.backend.dto.request.RoomFolioSelection;
import java.util.List;
import java.util.Map;

/** The stay's current choices. Changes are audited on the reservation, never posted as receipts. */
public record StayTerms(Map<String, Long> reserved, List<RoomFolioSelection.Units> services,
                        long fee, String handedOverAt, String shortPaymentId, List<Transfer> transfers, Price handoverPrice) {
    public record Price(long room, long extra, long late, int guests, int extras, long operatorId) {}

    public StayTerms(Map<String, Long> reserved, List<RoomFolioSelection.Units> services,
                     long fee, String handedOverAt, String shortPaymentId, List<Transfer> transfers) {
        this(reserved, services, fee, handedOverAt, shortPaymentId, transfers, null);
    }
    public record Transfer(String paymentId, long amount, long guestId, long operatorId, String confirmedAt) {}
    public static StayTerms empty() { return new StayTerms(Map.of(), List.of(), 0, null, null, List.of()); }

    public StayTerms withCredit(Map<String, Long> next) {
        return new StayTerms(Map.copyOf(next), services, fee, handedOverAt, shortPaymentId, transfers, handoverPrice);
    }
}
