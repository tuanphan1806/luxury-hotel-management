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
    // Missing consent is the historical use-only agreement. Never infer it from a comment or a payer.
    public enum Right { FINAL_SETTLER }
    // A recorded zero is the administrator's no-drawer context. Missing evidence must stay absent.
    public record Verification(long guestId, String name, long operatorId, Long shiftId, String verifiedAt,
                               String basis, String revision) {}
    public record Consent(Right right, long reservationId, long slotId, long roomId, String roomName,
                          Long shiftId, long total, String revision, Verification verified) {
        public Consent verify(Verification person) {
            return new Consent(right, reservationId, slotId, roomId, roomName, shiftId, total, revision, person);
        }
    }
    public record Transfer(String paymentId, long amount, long guestId, long operatorId, String confirmedAt,
                           Consent consent) {
        public Transfer verify(Verification person) {
            return consent == null ? this : new Transfer(paymentId, amount, guestId, operatorId, confirmedAt,
                    consent.verify(person));
        }
    }
    public StayTerms verify(Verification person) {
        return new StayTerms(reserved, services, fee, handedOverAt, shortPaymentId,
                transfers.stream().map(t -> t.verify(person)).toList(), handoverPrice);
    }
    public static StayTerms empty() { return new StayTerms(Map.of(), List.of(), 0, null, null, List.of()); }

    public StayTerms withCredit(Map<String, Long> next) {
        return new StayTerms(Map.copyOf(next), services, fee, handedOverAt, shortPaymentId, transfers, handoverPrice);
    }
}
