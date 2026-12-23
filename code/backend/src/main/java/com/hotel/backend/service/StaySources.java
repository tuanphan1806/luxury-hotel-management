package com.hotel.backend.service;

import com.hotel.backend.constant.*;
import com.hotel.backend.entity.*;
import com.hotel.backend.exception.*;
import java.util.*;
import java.util.stream.Collectors;

/** A point-in-time partition of the existing receipts. No movements are posted here. */
final class StaySources {
    final Map<String, Long> free = new LinkedHashMap<>();
    final Map<Long, Map<String, Long>> privateFunds = new HashMap<>();
    final Map<Long, Map<String, Long>> reserved = new HashMap<>();
    final Map<String, PaymentTransaction> payments = new LinkedHashMap<>();
    final Set<Long> blocked = new HashSet<>();
    final Set<Long> unresolvedTransfers = new HashSet<>();
    final List<Source> sources = new ArrayList<>();
    final List<Claim> claims = new ArrayList<>();
    long gross, returned, held, shared, waiting, pendingAcceptedRefunds;
    boolean groupBlocked;

    record Source(String paymentId, String reference, Long slotId, String originalRoom, Long payerId,
                  String method, String status, String label, String time, Long operatorId, Long shiftId,
                  long expected, long received, long accepted, long refunded, long transferred,
                  long unmatched, long available, long temporary) {}
    record Claim(String id, String paymentId, Long slotId, Long payerId, long amount, String status, String channel,
                 Long recipientId, String recipientName, String payerName, String verifiedReceiver, String cashSource) {}

    StaySources(RoomFolioPayments.Funding funding, List<ReservationRoom> rooms, List<PaymentRefund> refunds,
                Map<Long, Long> costs, PaymentRefundService.CheckoutFunds ledger) {
        var byId = refunds.stream().filter(r -> r.getPaymentTransaction() != null)
                .collect(Collectors.groupingBy(r -> r.getPaymentTransaction().getId()));
        var transfers = new HashMap<String, Long>();
        for (var row : funding.payments()) payments.put(row.getId(), row);
        Set<Long> issued = new HashSet<>();
        for (var room : rooms) {
            if (room.getDeparture() != null && room.getDeparture().getBillingMode() == RoomBillingMode.SEPARATE) {
                issued.add(room.getId());
            }
            for (var move : room.terms().transfers()) {
                // The room can change. The receipt, stay slot and payer cannot.
                var receipt = payments.get(move.paymentId());
                var tender = receipt == null ? null : receipt.getStayTender();
                long moved = transfers.getOrDefault(move.paymentId(), 0L);
                if (tender == null || !room.getId().equals(tender.slotId()) || tender.payerId() != move.guestId()
                        || move.amount() <= 0 || move.amount() > value(receipt.getAcceptedAmount()) - moved) {
                    unresolvedTransfers.add(room.getId());
                    if (tender != null && tender.slotId() != null) unresolvedTransfers.add(tender.slotId());
                    continue;
                }
                transfers.put(move.paymentId(), moved + move.amount());
            }
        }
        blocked.addAll(unresolvedTransfers);
        Set<String> shortPayments = new HashSet<>();
        for (var room : rooms) shortPayments.add(room.terms().shortPaymentId());
        var holds = new LinkedHashMap<Long,Map<String,Long>>();
        long identified = 0;
        for (var payment : funding.payments()) {
            String id = payment.getId();
            var tender = payment.getStayTender();
            Long slot = tender == null ? null : tender.slotId();
            Long payer = tender == null ? null : tender.payerId();
            long excessReturned = 0, completed = 0, pending = 0, groupRefund = 0;
            for (var claim : byId.getOrDefault(id, List.of())) {
                if (claim.isVoidedByRestoration() || claim.getStatus() == RefundStatus.CANCELLED) continue;
                boolean common = claim.getSourceKey() != null && claim.getSourceKey().startsWith("stay-group:");
                boolean outside = claim.getSourceType() == RefundSourceType.UNACCEPTED_PAYMENT
                        || claim.getSourceType() == RefundSourceType.ADDITIONAL_TRANSFER
                        || claim.getSourceType() == RefundSourceType.CHECKOUT_OVERPAYMENT;
                long amount = claim.getAmount();
                if (common) groupRefund += amount;
                claims.add(new Claim(claim.getId(), id, common ? null : slot, payer, amount,
                        claim.getStatus().name(), String.valueOf(claim.getChannel()),
                        StayRefundRights.assigned(claim) ? claim.getRefundDetailJson().path("recipientId").asLong() : null,
                        StayRefundRights.assigned(claim) ? claim.getRefundDetailJson().path("recipientName").asText() : null,
                        payment.getCashOrigin() != null ? payment.getCashOrigin().name()
                                : claim.getPayoutEvidence() != null && PayoutAuthority.valid(claim)
                                    ? claim.getPayoutEvidence().payer() : null,
                        claim.getPayoutEvidence() != null && PayoutAuthority.valid(claim)
                                ? claim.getPayoutEvidence().receiver() : null,
                        claim.requiresCashClaim() && claim.getCashClaimUserId() != null
                                ? claim.getCashClaimShiftId() == null ? "OFF_SHIFT" : "DRAWER" : null));
                if (claim.getStatus() == RefundStatus.SUCCEEDED) {
                    completed += amount;
                    if (outside) excessReturned += amount;
                } else {
                    pending += amount;
                    // Only a completed payout releases capacity. Outside receipts
                    // were never accepted and do not consume it in the first place.
                    if (!outside) pendingAcceptedRefunds += amount;
                    identified += amount;
                    if (common) groupBlocked = true;
                }
            }
            boolean open = payment.getStatus() == PaymentStatus.PENDING;
            long unmatched = Math.max(0, value(payment.getRefundRequiredAmount()) - excessReturned);
            boolean pendingReview = pending > 0 || unmatched > 0;
            if (open || pendingReview) {
                if (slot == null) groupBlocked = true;
                else blocked.add(slot);
            }
            long expected = value(payment.effectiveExpectedAmount());
            long incoming = value(payment.getReceivedAmount());
            long accepted = value(payment.getAcceptedAmount());
            long temporary = 0;
            if (tender != null && (open || (pendingReview && shortPayments.contains(id)))) {
                var increments = StayFunds.increase(tender.before(), tender.requested());
                if (!increments.isEmpty()) {
                    var hold = holds.computeIfAbsent(slot, ignored -> new LinkedHashMap<>());
                    increments.forEach((k,v) -> hold.merge(k,v,Math::addExact));
                }
                temporary = StayFunds.sum(increments);
                held += temporary;
            }
            if (open) waiting += expected;
            gross += incoming;
            returned += completed;
            long moved = transfers.getOrDefault(id, 0L);
            long available = funding.available().getOrDefault(id, 0L);
            long own = 0;
            if (slot != null && !issued.contains(slot)) {
                long privateRefund = completed - excessReturned - groupRefund;
                for (var claim : byId.getOrDefault(id, List.of())) {
                    if (claim.getStatus() != RefundStatus.CANCELLED && claim.getStatus() != RefundStatus.SUCCEEDED
                            && !claim.isVoidedByRestoration() && claim.getSourceType() == RefundSourceType.ACCEPTED_ALLOCATION) {
                        privateRefund += claim.getAmount();
                    }
                }
                own = Math.min(available, Math.max(0, accepted - moved - privateRefund));
                if (own > 0) privateFunds.computeIfAbsent(slot, k -> new LinkedHashMap<>()).put(id, own);
            }
            free.put(id, available - own);
            shared += available - own;
            String label = slot != null ? "Thu riêng căn " + tender.roomName()
                    : payment.getPurpose() == PaymentPurpose.DEPOSIT ? "Đặt cọc"
                    : payment.getPurpose() == PaymentPurpose.WALK_IN ? "Thu lúc nhận phòng"
                    : payment.getRoomFolioCollectionId() != null ? "Thu trên phiếu phòng" : "Thu thêm toàn đơn";
            sources.add(new Source(id, payment.getTxnRef(), slot, tender == null ? null : tender.roomName(), payer,
                    payment.getProvider().name(), payment.getStatus().name(), label,
                    Objects.toString(payment.getPaidAtUtc(), null), tender == null ? null : tender.operatorId(),
                    tender == null ? null : tender.shiftId(), expected, incoming, accepted, completed, moved,
                    unmatched, available, temporary));
        }
        if (ledger.uncovered() != 0 || identified != ledger.reserved()) groupBlocked = true;
        for (var room : rooms) {
            if (room.getDeparture() != null) continue;
            var previous = traceable(room.getId(), room.terms().reserved());
            long cap = StayFunds.cap(costs.getOrDefault(room.getId(), 0L), paid(room.getId()), StayFunds.sum(previous));
            var keep = StayFunds.assign(previous, free, blocked.contains(room.getId()) ? StayFunds.sum(previous) : cap);
            reserved.put(room.getId(), keep);
            consume(keep);
        }
        holds.forEach((slot, amounts) -> consume(traceable(slot, amounts)));
    }

    // A saved allocation or active QR can still refer to a transfer whose receipt
    // is under review. Never replace that allocation with a different receipt.
    private Map<String,Long> traceable(Long slot, Map<String,Long> amounts) {
        if (unresolvedTransfers.isEmpty() || amounts.isEmpty()) return amounts;
        var covered = new LinkedHashMap<String,Long>();
        amounts.forEach((id, amount) -> {
            if (amount <= free.getOrDefault(id, 0L)) {
                covered.put(id, amount);
            } else {
                if (slot == null) groupBlocked = true;
                else {
                    blocked.add(slot);
                    unresolvedTransfers.add(slot);
                }
                // Do not make a partially held balance available to another room.
                free.computeIfPresent(id, (key, value) -> 0L);
            }
        });
        return covered;
    }

    private void consume(Map<String, Long> source) {
        source.forEach((id, amount) -> {
            long left = free.getOrDefault(id, 0L) - amount;
            if (left < 0) throw new AppException(ErrorCode.INVALID_REQUEST, "Nguồn chung đã thay đổi. Cần đối soát lại.");
            free.put(id, left);
        });
    }

    long paid(Long slot) { return StayFunds.sum(privateFunds.getOrDefault(slot, Map.of())); }
    long credit(Long slot) { return StayFunds.sum(reserved.getOrDefault(slot, Map.of())); }
    private static long value(Long input) { return input == null ? 0 : input; }
}
