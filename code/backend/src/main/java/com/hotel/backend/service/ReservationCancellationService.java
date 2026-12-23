package com.hotel.backend.service;

import com.hotel.backend.util.PaymentUtil;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.hotel.backend.constant.*;
import com.hotel.backend.entity.*;
import com.hotel.backend.event.CancellationNoticeEvent;
import com.hotel.backend.event.CapturedRefundOnClosedBooking;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import static com.hotel.backend.constant.ReservationCancellationReasonCode.*;
import static com.hotel.backend.entity.ReservationRestoration.Status.*;

@Service
@RequiredArgsConstructor
@Transactional
public class ReservationCancellationService {
    private static final DateTimeFormatter HOTEL_TIME = DateTimeFormatter.ofPattern("HH:mm 'ngày' dd/MM/yyyy")
            .withZone(ZoneId.of("Asia/Ho_Chi_Minh"));
    private final ReservationRepository reservations;
    private final ReservationCancellationRepository decisions;
    private final ReservationRestorationRepository requests;
    private final RoomHoldRepository holds;
    private final ReservationCapacityCheck capacity;
    private final ReservationRoomTypeRepository lines;
    private final ReservationAuditLogRepository logs;
    private final PaymentRefundRepository refunds;
    private final PaymentTransactionRepository payments;
    private final PaymentProviderEventRepository bankEvents;
    private final PaymentRefundService ledger;
    private final ReservationAuditService audit;
    private final ApplicationEventPublisher events;

    @org.springframework.beans.factory.annotation.Value("${app.reservation.no-show-grace-minutes:360}")
    private long noShowGraceMinutes;

    @org.springframework.beans.factory.annotation.Value("${app.reservation.restoration-valid-hours:48}")
    private long restorationValidHours;

    public ReservationCancellation capture(Reservation booking, String kind, String reason, String actor, boolean legacy) {
        var decision = new ReservationCancellation();
        decision.setReservationId(booking.getId());
        decision.setKind(kind);
        decision.setPreviousStatus(booking.getStatus() == ReservationStatus.CANCELLATION_PENDING
                ? booking.getStatusBeforeCancellation() : booking.getStatus());
        decision.setActor(actor);
        decision.setReason(reason == null || reason.isBlank() ? kind : reason);
        decision.setDecidedAt(Instant.now());
        decision.setLegacy(legacy);
        if (!legacy) {
            decision.setPreviousFee(booking.getCancellationFee());
            decision.setPreviousRefundable(booking.getRefundableAmount());
            var snapshot = JsonNodeFactory.instance.objectNode();
            holds.findByReservationIdForUpdate(booking.getId()).forEach(h ->
                    snapshot.put(h.getId().toString(), h.getStatus().name()));
            decision.setHoldSnapshot(snapshot);
        }
        return decisions.save(decision);
    }

    public void finish(Reservation booking, ReservationCancellation decision) {
        holds.findByReservationIdForUpdate(booking.getId()).stream()
                .filter(h -> h.getStatus() == HoldStatus.ACTIVE || h.getStatus() == HoldStatus.CONVERTED)
                .forEach(h -> h.setStatus(HoldStatus.RELEASED));
        booking.setStatus(ReservationStatus.CANCELLED);
        booking.setStatusBeforeCancellation(null);
        booking.setCancellationReasonCode(decision.getKind());
        reservations.save(booking);
        boolean needsAccount = false;
        for (var refund : refunds.findByReservationId(booking.getId())) {
            if (refund.getCancellationId() == null && separateTransfer(refund)
                    && refund.getStatus() == RefundStatus.AWAITING_CUSTOMER_INFO) {
                refund.setCancellationId(decision.getId());
            }
            if (decision.getId().equals(refund.getCancellationId())
                    && refund.getStatus() == RefundStatus.AWAITING_CUSTOMER_INFO
                    && refund.getChannel() == RefundChannel.MANUAL_BANK_TRANSFER) {
                events.publishEvent(new CancellationNoticeEvent(decision.getId(), refund.getId(), "REFUND_ACCOUNT"));
                needsAccount = true;
            }
        }
        if (!needsAccount) events.publishEvent(new CancellationNoticeEvent(decision.getId(), null, "BOOKING_CANCELLED"));
    }

    private boolean separateTransfer(PaymentRefund refund) {
        return refund.getSourceType() == RefundSourceType.UNACCEPTED_PAYMENT
                || refund.getSourceType() == RefundSourceType.CHECKOUT_OVERPAYMENT
                || refund.getSourceType() == RefundSourceType.ADDITIONAL_TRANSFER;
    }

    @EventListener
    public void notifyCapturedRefund(CapturedRefundOnClosedBooking event) {
        var booking = locked(event.reservationId());
        var refund = refunds.findByIdForUpdate(event.refundId()).orElseThrow();
        if (booking.getStatus() != ReservationStatus.CANCELLED || !separateTransfer(refund)
                || refund.getStatus() != RefundStatus.AWAITING_CUSTOMER_INFO || refund.getCancellationId() != null) return;
        var decision = decisions.findFirstByReservationIdOrderByIdDesc(booking.getId())
                .filter(d -> d.getRestoredAt() == null)
                .orElseGet(() -> {
                    var context = capture(booking, "PAYMENT_CANCELLED", booking.getCancellationReason(), "SYSTEM", true);
                    context.setPreviousStatus(null);
                    return context;
                });
        refund.setCancellationId(decision.getId());
        events.publishEvent(new CancellationNoticeEvent(decision.getId(), refund.getId(), "REFUND_ACCOUNT"));
    }

    public void finishLegacy(long id, String reason, String actor) {
        var booking = locked(id);
        if (booking.getStatus() == ReservationStatus.CANCELLED
                && decisions.findFirstByReservationIdOrderByIdDesc(id).filter(ReservationCancellation::isLegacy).isPresent()) return;
        var matching = legacyObligations(booking);
        String kind = finalReasonCode(booking.getCancellationReasonCode());
        var decision = capture(booking, kind, booking.getCancellationReason(), actor, true);
        matching.forEach(r -> r.setCancellationId(decision.getId()));
        finish(booking, decision);
        audit.record(booking, ReservationAuditAction.CANCEL, "Chốt quyết định hủy cũ, giữ nguyên khoản hoàn. " + reason);
    }

    private List<PaymentRefund> legacyObligations(Reservation booking) {
        String kind = finalReasonCode(booking.getCancellationReasonCode());
        if (!isRefundPending(booking.getCancellationReasonCode())
                || !List.of(STAFF_CANCELLED, STAFF_REJECTED, CANCELLATION_APPROVED).contains(kind)
                || booking.getActualCheckIn() != null
                || !List.of(ReservationStatus.DRAFT, ReservationStatus.CONFIRMED, ReservationStatus.CANCELLATION_PENDING)
                        .contains(booking.getStatus())) throw invalid("Cần rà soát quyết định hủy cũ trước khi chốt");
        var matching = refunds.findByReservationId(booking.getId()).stream().filter(r -> r.getCancellationId() == null
                && r.getPaymentTransaction() != null && r.getSourceType() == RefundSourceType.ACCEPTED_ALLOCATION
                && ("reservation-cancellation:" + booking.getId() + ":" + r.getPaymentTransaction().getId()).equals(r.getSourceKey())).toList();
        if (matching.isEmpty()) throw invalid("Thiếu liên kết khoản hoàn của lần hủy cũ. Cần rà soát thủ công.");
        long linkedAmount = matching.stream().filter(r -> r.getStatus() != RefundStatus.CANCELLED)
                .mapToLong(PaymentRefund::getAmount).sum();
        if (linkedAmount <= 0 || booking.getRefundableAmount() == null
                || booking.getRefundableAmount().compareTo(BigDecimal.valueOf(linkedAmount)) != 0)
            throw invalid("Số tiền phải hoàn của quyết định cũ chưa khớp sổ. Cần rà soát thủ công.");
        return matching;
    }

    public ReservationRestoration request(long id, long decisionId, String reason, String contact,
            boolean consent, String actor) {
        var booking = locked(id);
        var decision = current(booking, decisionId);
        if (!consent) throw invalid("Cần xác nhận khách vẫn muốn giữ phòng");
        basicEligibility(booking, decision);
        var latest = requests.findFirstByCancellationIdOrderByIdDesc(decisionId);
        if (latest.isPresent() && latest.get().getStatus() == PENDING && !expireIfDue(booking, latest.get())) return latest.get();
        requests.flush();
        var request = new ReservationRestoration();
        request.setCancellationId(decisionId);
        request.setReason(reason);
        request.setContactMethod(contact);
        request.setRequestedBy(actor);
        request.setRequestedAt(Instant.now());
        request.setExpiresAt(request.getRequestedAt().plus(Duration.ofHours(Math.max(1, restorationValidHours))));
        request.setStatus(PENDING);
        requests.save(request);
        audit.record(booking, ReservationAuditAction.CANCEL,
                "Yêu cầu khôi phục #" + request.getId() + ". Đã xác nhận với khách qua " + contact + ". " + reason);
        return request;
    }

    public ReservationRestoration decide(long id, long requestId, String action, String evidence, String actor) {
        var booking = locked(id);
        var decision = decisions.findFirstByReservationIdOrderByIdDesc(id).orElseThrow(() -> invalid("Thiếu sự kiện hủy"));
        var request = requests.findById(requestId).filter(r -> r.getCancellationId().equals(decision.getId()))
                .orElseThrow(() -> invalid("Yêu cầu không thuộc lần hủy hiện tại"));
        var status = switch (action) {
            case "approve" -> APPROVED;
            case "reject" -> REJECTED;
            case "withdraw" -> WITHDRAWN;
            default -> throw invalid("Quyết định không hợp lệ");
        };
        if (expireIfDue(booking, request) || request.getStatus() == EXPIRED || request.getStatus() == status) return request;
        if (request.getStatus() != PENDING) throw invalid("Yêu cầu đã được xử lý");
        if (status == WITHDRAWN && !actor.equals(request.getRequestedBy())) throw invalid("Chỉ người gửi được rút yêu cầu");
        if (status == APPROVED) {
            basicEligibility(booking, decision);
            var related = related(id, decision.getId());
            checkInventory(booking, decision, true);
            for (var refund : related) {
                refund.setStatus(RefundStatus.CANCELLED);
                refund.setRecipientContactPaused(false);
                refund.setVoidedByRestoration(true);
                if (CancellationPayee.applies(refund) && refund.getPayoutEvidence() != null)
                    refund.setPayoutEvidence(refund.getPayoutEvidence().invalidate());
                refund.setCancelledAtUtc(Instant.now());
                refund.setCancelledBy(actor);
                refund.setCancellationReason("Khôi phục đặt phòng theo yêu cầu #" + requestId);
                if (refund.getPaymentTransaction() != null) ledger.syncLegacyPaymentState(refund.getPaymentTransaction());
                audit.record(booking, ReservationAuditAction.REFUND, "Dừng khoản hoàn " + refund.getRefundCode()
                        + " do khôi phục, " + refund.getAmount() + " VND");
            }
            BigDecimal required = booking.getRequiredInitialPayment();
            if (required == null || required.signum() == 0) required = booking.getTotalAmount()
                    .multiply(new BigDecimal("0.5")).setScale(0, RoundingMode.CEILING);
            if (decision.getPreviousStatus() == ReservationStatus.CONFIRMED && ledger.getNetPaidAmount(id) < required.longValue())
                throw invalid("Tiền thực giữ không đủ mức cọc của đơn. Cần đối soát trước khi khôi phục.");
            booking.setStatus(decision.getPreviousStatus());
            booking.setCancellationReason(null);
            booking.setCancellationReasonCode(null);
            booking.setStatusBeforeCancellation(null);
            booking.setCancellationFee(decision.getPreviousFee());
            booking.setRefundableAmount(decision.getPreviousRefundable());
            decision.setRestoredAt(Instant.now());
            events.publishEvent(new CancellationNoticeEvent(decision.getId(), null, "BOOKING_RESTORED"));
        }
        request.setStatus(status);
        request.setDecidedBy(actor);
        request.setDecidedAt(Instant.now());
        request.setDecisionReason(evidence);
        String message = switch (status) {
            case APPROVED -> "Đã khôi phục đặt phòng. " + evidence;
            case REJECTED -> "Từ chối khôi phục. " + evidence;
            default -> "Rút yêu cầu khôi phục. " + evidence;
        };
        var original = logs.findByDedupKey("STAFF_CANCELLATION:" + decision.getId());
        if (status == APPROVED && original.isPresent()) {
            audit.recordCorrection(booking, original.get(), ReservationStatus.CANCELLED, message, evidence);
        } else {
            audit.record(booking, ReservationAuditAction.CANCEL, message);
        }
        return request;
    }

    public void expireDueRequest(long bookingId) {
        var booking = locked(bookingId);
        decisions.findFirstByReservationIdOrderByIdDesc(bookingId)
                .flatMap(d -> requests.findFirstByCancellationIdOrderByIdDesc(d.getId()))
                .ifPresent(request -> expireIfDue(booking, request));
    }

    private boolean expireIfDue(Reservation booking, ReservationRestoration request) {
        if (request.getStatus() != PENDING || request.getExpiresAt().isAfter(Instant.now())) return false;
        request.setStatus(EXPIRED);
        request.setDecidedAt(Instant.now());
        request.setDecidedBy("SYSTEM");
        request.setDecisionReason("Đã hết thời hạn phê duyệt khôi phục. Cần xác nhận lại với khách.");
        audit.recordSystem(booking, "RESERVATION_RESTORATION", request.getId().toString(), ReservationAuditAction.CANCEL,
                request.getDecisionReason(), null, null, Map.of("expiresAt", request.getExpiresAt().toString()), null,
                "restoration-expired:" + request.getId());
        return true;
    }

    private void basicEligibility(Reservation booking, ReservationCancellation decision) {
        checkBookingEligibility(booking, decision);
        checkFunds(related(booking.getId(), decision.getId()));
    }

    private void checkBookingEligibility(Reservation booking, ReservationCancellation decision) {
        if (booking.getStatus() != ReservationStatus.CANCELLED || booking.getActualCheckIn() != null
                || decision.getReplacementId() != null || decision.isLegacy() || decision.getRestoredAt() != null
                || !(STAFF_CANCELLED.equals(decision.getKind()) || (STAFF_REJECTED.equals(decision.getKind())
                        && decision.getPreviousStatus() == ReservationStatus.DRAFT))
                || !(decision.getPreviousStatus() == ReservationStatus.DRAFT || decision.getPreviousStatus() == ReservationStatus.CONFIRMED))
            throw invalid("Chỉ có thể khôi phục khi biết trạng thái đơn trước lần nhân viên hủy hoặc từ chối này.");
        // Stay times and hold expirations use the same local clock as check-in and no-show processing.
        var now = LocalDateTime.now();
        if (!booking.getCheckOut().isAfter(now) || !booking.getCheckIn().plusMinutes(Math.max(0, noShowGraceMinutes)).isAfter(now))
            throw invalid("Đã hết thời hạn nhận phòng của đơn. Cần thỏa thuận đặt phòng mới.");
    }

    private void checkFunds(List<PaymentRefund> related) {
        for (var r : related) {
            String reason = payoutBlocker(r);
            if (reason != null) throw invalid("Khoản " + r.getRefundCode() + ". " + reason + " Chưa thể khôi phục đơn này.");
        }
    }

    private String payoutBlocker(PaymentRefund r) {
        if (r.getStatus() == RefundStatus.SUCCEEDED) return "Đã xác nhận hoàn tiền.";
        if (r.getCompletionProviderEvent() != null) return "Ngân hàng đã xác nhận giao dịch tiền ra.";
        if (r.disbursedAmount() > 0) return "Đã ghi nhận tiền trả cho khách.";
        boolean legacyHold = bankEvents.legacyPayoutHold(r);
        if (bankEvents.blocksPayout(r))
            return "Ngân hàng đã báo có giao dịch tiền ra. Hãy kiểm tra số tiền và tài khoản nhận.";
        if (r.isPayoutReconciliationRequired() || legacyHold || r.getManualTransferredAtUtc() != null || r.getProviderRefundTxnId() != null)
            return "Chưa xác định được kết quả trả tiền. Hãy kiểm tra giao dịch trước khi tiếp tục.";
        boolean verifiedUnpaid = r.getStatus() == RefundStatus.FAILED && r.getNoPayoutVerifiedAt() != null;
        if (!verifiedUnpaid && (r.getManualFallbackOpenedAtUtc() != null || r.getProofAsset() != null))
            return "Đang kiểm tra biên lai hoàn tiền. Hãy xác minh giao dịch trước khi tiếp tục.";
        if (r.getPayoutStartedAt() != null) {
            String when = HOTEL_TIME.format(r.getPayoutStartedAt()) + " (giờ Việt Nam). ";
            if (r.getChannel() == RefundChannel.CASH_AT_COUNTER)
                return "Đã bắt đầu trả tiền tại quầy lúc " + when + "Đang chờ xác nhận đã giao tiền.";
            return "Đã bắt đầu chuyển khoản lúc " + when + "Đang chờ ngân hàng xác nhận.";
        }
        return switch (r.getStatus()) {
            case AWAITING_CUSTOMER_INFO, REQUESTED, READY_FOR_MANUAL_TRANSFER -> null;
            case FAILED -> verifiedUnpaid ? null : "Chưa xác nhận được khách đã nhận tiền. Hãy kiểm tra lại giao dịch.";
            default -> "Hãy kiểm tra kết quả trả tiền trước khi tiếp tục.";
        };
    }

    private String unstartedPayoutStatus(PaymentRefund refund) {
        if (refund.isRecipientContactPaused()) return "Tạm đóng · Chưa hoàn tiền. Đang chờ khách gửi tài khoản.";
        if (refund.isWaitingForRecipientCorrection()) return "Đang chờ khách sửa tài khoản. Mã QR tạm khóa.";
        if (refund.getStatus() == RefundStatus.AWAITING_CUSTOMER_INFO) return "Đang chờ khách cung cấp tài khoản nhận tiền.";
        if (refund.getNoPayoutVerifiedAt() != null) return "Đã kiểm tra và xác nhận chưa trả tiền.";
        return refund.getChannel() == RefundChannel.CASH_AT_COUNTER ? "Chưa trả tiền tại quầy." : "Chưa bắt đầu chuyển khoản.";
    }

    private void checkInventory(Reservation booking, ReservationCancellation decision, boolean acquire) {
        var items = lines.findDetailsByReservationId(booking.getId());
        var now = LocalDateTime.now();
        capacity.requireCapacity(booking, items, booking.getCheckIn(), now, acquire);
        for (var item : items) {
            var hold = item.getRoomHold();
            if (hold == null) continue; // An unheld draft does not acquire a hold until its payment session starts.
            if (decision.getHoldSnapshot() == null || hold.getStatus() != HoldStatus.RELEASED)
                throw invalid("Không xác minh được dữ liệu giữ phòng trước khi hủy");
            String original = decision.getHoldSnapshot().path(hold.getId().toString()).asText();
            if (!"CONVERTED".equals(original) && !("ACTIVE".equals(original) && hold.getExpiresAt().isAfter(PaymentUtil.hotelNow())))
                throw invalid("Lượt giữ phòng ban đầu không còn hiệu lực");
            if (acquire) hold.setStatus(HoldStatus.valueOf(original));
        }
    }

    public void verifyNoPayout(long id, String refundId, String evidence, String actor) {
        var booking = locked(id);
        var refund = refunds.findByIdForUpdate(refundId).filter(r -> !r.isVoidedByRestoration()
                && refunds.findAggregateReservationId(r.getId()).filter(booking.getId()::equals).isPresent()).orElseThrow(() -> invalid("Khoản hoàn không thuộc đơn"));
        if (refund.getDebitReviewSequence()!=null && bankEvents.blocksPayout(refund))
            throw invalid("Đang có báo nợ cần đối soát trên phiếu hoàn.");
        if (refund.getNoPayoutVerifiedAt() != null && refund.getStatus() == RefundStatus.FAILED) return;
        if ((booking.getStatus() != ReservationStatus.CANCELLED && !refund.isPayoutReconciliationRequired())
                || refund.getStatus() == RefundStatus.CANCELLED || refund.getStatus() == RefundStatus.SUCCEEDED
                || refund.getCompletionProviderEvent() != null || refund.getProviderRefundTxnId() != null
                || refund.getActualRefundAmount() != null || refund.getManualTransferredAtUtc() != null
                || bankEvents.legacyPayoutHold(refund)
                || bankEvents.blocksPayout(refund))
            throw invalid("Đã có chứng cứ chi hoặc sự kiện ngân hàng cần đối soát");
        if (refund.getPayoutStartedAt() == null && !refund.isManualFallbackOpen() && refund.getProofAsset() == null
                && !refund.isPayoutReconciliationRequired() && refund.getStatus() != RefundStatus.FAILED
                && refund.getStatus() != RefundStatus.PROCESSING && refund.getStatus() != RefundStatus.MANUAL_REVIEW)
            throw invalid("Khoản hoàn chưa có thao tác chi cần xác minh");
        if (refund.hasCashResponsibility())
            throw invalid("Đối soát khoản tiền mặt đang phụ trách trên đúng phiếu giao tiền.");
        refund.setCashScreenHash(null);
        refund.setCashSource(null);
        refund.setCashReadyAt(null);
        refund.setStatus(RefundStatus.FAILED);
        refund.setPayoutReconciliationRequired(false);
        if (refund.cancellationAllocation() && refund.getPayoutEvidence() != null)
            refund.setPayoutEvidence(refund.getPayoutEvidence().withUncertainReport(null));
        refund.setNoPayoutVerifiedAt(Instant.now());
        refund.setPayoutStartedAt(null);
        refund.setBankPayoutUserId(null);
        refund.setCashClaimUserId(null);
        refund.setCashClaimShiftId(null);
        audit.record(booking, ReservationAuditAction.REFUND, "Đã xác minh giao dịch không chi tiền, khoản " + refund.getRefundCode()
                + ". Người đối soát " + actor + ". Căn cứ " + evidence);
    }

    public void resumeVerifiedPayout(long id, String refundId, String reason) {
        resumeVerifiedPayout(id, refundId, reason, null, null);
    }

    public void resumeVerifiedPayout(long id, String refundId, String reason, Long version, User user) {
        var booking = locked(id);
        var r = refunds.findByIdForUpdate(refundId).filter(row ->
                refunds.findAggregateReservationId(row.getId()).filter(booking.getId()::equals).isPresent())
                .orElseThrow(() -> invalid("Khoản hoàn không thuộc đơn"));
        if (r.hasCashResponsibility() || r.getStatus() != RefundStatus.FAILED
                || r.getNoPayoutVerifiedAt() == null || r.isVoidedByRestoration())
            throw invalid("Chỉ thử lại sau khi xác minh chưa chi");
        if (r.cancellationAllocation() && (r.isPayoutReconciliationRequired() || ledger.hasOutgoingEvidence(r)))
            throw invalid("Có báo nợ mới cần đối soát trước khi mở lại khoản hoàn.");
        checkFunds(List.of(r));
        if (r.getDebitReviewSequence()!=null && r.cancellationAllocation()) {
            if (!CancellationPayee.linked(r) || r.getCompletionProviderEvent()!=null || r.getActualRefundAmount()!=null ||
                    r.getManualTransferredAtUtc()!=null || r.getProviderRefundTxnId()!=null)
                throw invalid("Kiểm tra lại kết quả chuyển tiền.");
            ledger.recordCancellationReopen(r, version, user);
            r.setRecipientQrVersion(Math.max(r.getVersion(), Objects.requireNonNullElse(r.getRecipientQrVersion(),0L))+1);
            r.setPayoutStartedAt(null);
            r.setCashScreenHash(null);
            r.setBankPayoutUserId(null);
            r.setMessage("Đã mở lại, kiểm tra người nhận và tài khoản trước khi chuyển.");
        }
        r.setNoPayoutVerifiedAt(null);
        r.setPayoutStartedBy(null);
        r.setManualFallbackOpenedAtUtc(null);
        r.setManualFallbackOpenedBy(null);
        r.setManualFallbackReason(null);
        if (r.getProofAsset() != null) {
            audit.record(booking, "PAYMENT_REFUND", r.getId(), ReservationAuditAction.REFUND,
                    "Lưu biên lai của lần chi đã xác minh thất bại", Map.of("proofAssetId", r.getProofAsset().getId()),
                    null, Map.of("reason", reason), null, null);
            r.setProofAsset(null);
        }
        r.setStatus(r.getChannel() == RefundChannel.MANUAL_BANK_TRANSFER && r.getRecipient() == null
                ? RefundStatus.AWAITING_CUSTOMER_INFO : RefundStatus.REQUESTED);
        audit.record(booking, ReservationAuditAction.REFUND, "Cho phép thử lại khoản " + r.getRefundCode() + ". " + reason);
    }

    private boolean canManageRecipientContact(Reservation booking, PaymentRefund refund, String payoutBlocker) {
        return (booking.getStatus() == ReservationStatus.CANCELLED || refund.isRecipientContactPaused()) && refund.getCancellationId() != null
                && refund.getChannel() == RefundChannel.MANUAL_BANK_TRANSFER
                && refund.getStatus() == RefundStatus.AWAITING_CUSTOMER_INFO && refund.getRecipient() == null
                && !refund.isVoidedByRestoration() && !refund.isRecipientLocked()
                && refund.getManualTransferredAt() == null && payoutBlocker == null;
    }

    public void changeRecipientContact(long bookingId, String refundId, long version, boolean paused, String reason) {
        var booking = locked(bookingId);
        if (refunds.findAggregateReservationId(refundId).filter(booking.getId()::equals).isEmpty())
            throw new AppException(ErrorCode.RESOURCE_NOT_FOUND);
        var refund = refunds.findByIdForUpdate(refundId).orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
        String blocker = payoutBlocker(refund);
        if (!canManageRecipientContact(booking, refund, blocker))
            throw new AppException(ErrorCode.RESERVATION_CORRECTION_CONFLICT, blocker != null ? blocker
                    : "Khoản hoàn không còn chờ khách gửi tài khoản. Hãy xem lại hồ sơ.");
        if (refund.isRecipientContactPaused() == paused) return;
        if (!Objects.equals(refund.getVersion(), version))
            throw new AppException(ErrorCode.RESERVATION_CORRECTION_CONFLICT, "Khoản hoàn vừa thay đổi. Hãy xem lại hồ sơ.");
        String note = paused ? Objects.toString(reason, "").strip() : "Tiếp tục xử lý khoản hoàn.";
        if (note.isEmpty() || note.length() > 500) throw invalid("Hãy ghi lý do tạm đóng, tối đa 500 ký tự.");
        refund.setRecipientContactPaused(paused);
        if (paused) {
            // A later transfer must match the QR for the account the customer eventually supplies.
            refund.setRecipientQrVersion(version + 1);
            notices.supersede(bookingId, refundId);
        }
        audit.record(booking, "PAYMENT_REFUND", refundId, ReservationAuditAction.REFUND,
                (paused ? "Tạm đóng khoản hoàn " : "Mở lại khoản hoàn ") + refund.getRefundCode() + ". " + note,
                Map.of("recipientContactPaused", !paused), Map.of("recipientContactPaused", paused),
                Map.of("refundCode", refund.getRefundCode(), "reason", note), null, null);
    }

    public record ContactAction(boolean paused, long version) {}
    public record Details(Long cancellationId, String kind, String previousStatus, String reason,
            String actor, Instant cancelledAt, boolean legacyPending, String blocker,
            ReservationRestoration restoration, Long replacementId, List<BookingNoticeService.DeliveryView> notices,
            long totalPaid, Map<String, String> payoutStatuses, Instant noticesCheckedAt, Map<String, ContactAction> contactActions) {}

    private final BookingNoticeService notices;

    @Transactional(readOnly = true)
    public Details details(long id) {
        var booking = reservations.findById(id).orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        var decision = decisions.findFirstByReservationIdOrderByIdDesc(id).orElse(null);
        var bookingRefunds = refunds.findByReservationId(id);
        var payoutStatuses = new LinkedHashMap<String, String>();
        var contactActions = new LinkedHashMap<String, ContactAction>();
        String fundsBlocker = null;
        for (var refund : bookingRefunds) {
            String reason = payoutBlocker(refund);
            if (canManageRecipientContact(booking, refund, reason))
                contactActions.put(refund.getId(), new ContactAction(refund.isRecipientContactPaused(), refund.getVersion()));
            if (!refund.isVoidedByRestoration() && refund.getStatus() != RefundStatus.CANCELLED)
                payoutStatuses.put(refund.getId(), reason != null ? reason : unstartedPayoutStatus(refund));
            if (reason != null && fundsBlocker == null && decision != null && belongsToDecision(refund, decision.getId()))
                fundsBlocker = "Hãy xử lý khoản " + refund.getRefundCode() + " trước khi khôi phục đơn này.";
        }
        if (decision == null) {
            boolean pending = isRefundPending(booking.getCancellationReasonCode());
            String review = null;
            if (pending) {
                try { legacyObligations(booking); }
                catch (AppException error) { review = error.getMessage(); }
            }
            return new Details(null, null, null, booking.getCancellationReason(), null, null,
                    pending, review, null, null, List.of(), payments.totalAcceptedForBooking(id), payoutStatuses, Instant.now(), contactActions);
        }
        boolean cancellationRefundPaid = booking.getStatus() == ReservationStatus.CANCELLED
                && bookingRefunds.stream().anyMatch(r -> belongsToDecision(r, decision.getId()) && r.disbursedAmount() > 0);
        String blocker = fundsBlocker;
        if (cancellationRefundPaid) {
            blocker = "Đơn đã có tiền hoàn cho khách nên không thể khôi phục.";
        } else {
            try {
                checkBookingEligibility(booking, decision);
                if (blocker == null) checkInventory(booking, decision, false);
            } catch (AppException e) { blocker = e.getMessage(); }
        }
        var checkedAt = Instant.now();
        return new Details(decision.getId(), decision.getKind(), Objects.toString(decision.getPreviousStatus(), null),
                decision.getReason(), decision.getActor(), decision.getDecidedAt(), false, blocker,
                requests.findFirstByCancellationIdOrderByIdDesc(decision.getId()).orElse(null), decision.getReplacementId(),
                notices.deliveries(id, checkedAt), payments.totalAcceptedForBooking(id), payoutStatuses, checkedAt, contactActions);
    }

    @Transactional(readOnly = true)
    public Map<String,List<Long>> index() {
        return Map.of("pending", pending(), "history", decisions.reservationIds(), "contact", notices.overdueReservations());
    }

    @Transactional(readOnly = true)
    public List<Long> pending() {
        return requests.reservationIdsByStatus(PENDING);
    }

    private List<PaymentRefund> related(long booking, long decision) {
        return refunds.findByReservationId(booking).stream().filter(r -> belongsToDecision(r, decision)).toList();
    }
    private boolean belongsToDecision(PaymentRefund refund, long decision) {
        return Objects.equals(decision, refund.getCancellationId()) && refund.getSourceType() == RefundSourceType.ACCEPTED_ALLOCATION;
    }
    private Reservation locked(long id) {
        return reservations.findByIdForUpdate(id).orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
    }
    private ReservationCancellation current(Reservation booking, long id) {
        return decisions.findFirstByReservationIdOrderByIdDesc(booking.getId())
                .filter(d -> d.getId() == id && d.getRestoredAt() == null).orElseThrow(() -> invalid("Lần hủy đã thay đổi"));
    }
    private AppException invalid(String message) { return new AppException(ErrorCode.INVALID_REQUEST, message); }
}
