package com.hotel.backend.service;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.hotel.backend.entity.PaymentRefund;
import com.hotel.backend.entity.ReservationRoom;
import com.hotel.backend.entity.StayTerms;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Only the common remainder of an explicitly assigned receipt changes hands.
 * Private change, excess bank deposits and pre-existing transfers keep their original owner. */
final class StayRefundRights {
    private final Set<String> assigned = new HashSet<>();
    private final Set<String> historical = new HashSet<>();
    private StayTerms.Verification person;
    private boolean disputed;

    StayRefundRights(long reservationId, List<ReservationRoom> rooms) {
        for (var room : rooms) {
            for (var transfer : room.terms().transfers()) {
                var consent = transfer.consent();
                String id = transfer.paymentId();
                if (consent == null) {
                    historical.add(id);
                    continue;
                }
                assigned.add(id);
                if (consent.right() != StayTerms.Right.FINAL_SETTLER || consent.reservationId() != reservationId
                        || consent.slotId() != room.getId() || consent.total() < transfer.amount()) disputed = true;
                if (consent.verified() != null) {
                    if (person != null && !person.equals(consent.verified())) disputed = true;
                    person = consent.verified();
                }
            }
        }
        if (assigned.stream().anyMatch(historical::contains)) disputed = true;
    }

    Set<String> assigned() { return Set.copyOf(assigned); }
    boolean historical(String id) { return historical.contains(id); }
    StayTerms.Verification person() { return person; }

    boolean disputed(List<StaySettlementService.Line> lines) {
        return disputed || person != null && lines.stream().flatMap(l -> l.guests().stream())
                .noneMatch(g -> g.id() == person.guestId() && g.name().equals(person.name()));
    }

    static void bind(PaymentRefund claim, long payer, StayTerms.Verification person) {
        var detail = JsonNodeFactory.instance.objectNode();
        detail.put("role", StayTerms.Right.FINAL_SETTLER.name())
                .put("payerId", payer).put("recipientId", person.guestId()).put("recipientName", person.name())
                .put("basis", person.basis()).put("verifiedBy", person.operatorId())
                .put("verifiedAt", person.verifiedAt()).put("verifiedShift", person.shiftId())
                .put("revision", person.revision());
        claim.setRefundDetailJson(detail);
    }

    static boolean assigned(PaymentRefund claim) {
        var detail = claim.getRefundDetailJson();
        return detail != null && StayTerms.Right.FINAL_SETTLER.name().equals(detail.path("role").asText());
    }

    static boolean matches(PaymentRefund claim, StaySettlementService.View view) {
        var detail = claim.getRefundDetailJson();
        var person = view.finalSettler();
        return !view.disputed() && person != null && assigned(claim)
                && person.id() == detail.path("recipientId").asLong()
                && person.name().equals(detail.path("recipientName").asText());
    }

    static void requireHolder(PaymentRefund claim, String holder) {
        if (!assigned(claim)) return;
        String name = canonical(claim.getRefundDetailJson().path("recipientName").asText());
        if (name.isEmpty() || !name.equals(canonical(holder))) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Tên chủ tài khoản không khớp người quyết toán đã xác minh. Hãy kiểm tra lại trước khi chi.");
        }
    }

    private static String canonical(String name) {
        if (name == null) return "";
        return Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toUpperCase(Locale.ROOT).replace('Đ', 'D').trim().replaceAll("\\s+", " ");
    }
}
