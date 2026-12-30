package com.hotel.backend.service;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.hotel.backend.constant.*;
import com.hotel.backend.dto.request.RefundRecipientRequest;
import com.hotel.backend.dto.response.RefundRecipientResponse;
import com.hotel.backend.dto.response.ManualRefundDetailsResponse.CorrectionEmail;
import com.hotel.backend.entity.*;
import com.hotel.backend.event.CancellationNoticeEvent;
import com.hotel.backend.exception.*;
import com.hotel.backend.repository.*;
import com.hotel.backend.scheduled.MaintenancePollGate;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import static com.hotel.backend.util.SecurityTokenHasher.sha256;
import java.time.*;
import java.util.*;

@Service
@RequiredArgsConstructor
@Transactional
public class BookingNoticeService {
    static final String CORRECTION = "REFUND_ACCOUNT_CORRECTION";
    private static final SecureRandom RANDOM = new SecureRandom();
    private final AuditNotificationOutboxRepository outbox;
    private final ReservationRepository bookings;
    private final ReservationCancellationRepository decisions;
    private final PaymentRefundRepository refunds;
    private final RefundRecipientService recipients;
    private final PaymentRefundService ledger;
    private final ReservationAuditService audit;
    private final EmailOutboxCodec codec;
    private final EmailService mail;
    private final MaintenancePollGate poll;
    private final BookingNoticeResends resends;
    @Value("${app.refund.notice-link-days:14}") private int linkDays;
    @Value("${app.refund.notice-first-hours:48}") private long firstHours;
    @Value("${app.refund.notice-second-hours:168}") private long secondHours;
    @Value("${app.refund.contact-after-days:30}") private long contactDays;

    public record DeliveryView(long id, String type, String refundId, String status, int attempts, Instant created,
            Instant sent, String error, boolean canResend, Instant resendAvailableAt, boolean awaitingDeliveryResult) {}
    public record GuestView(long reservationId, String reservationCode, String status, String type, String refundId,
            Long amount, String refundStatus, boolean canEdit, RefundRecipientResponse recipient,
            java.time.LocalDateTime checkIn, java.time.LocalDateTime checkOut, boolean correctionRequested, Instant payoutStartedAt,
            boolean payoutReconciliationRequired) {}

    public record CorrectionResult(boolean mailNeedsAttention, Long refundVersion, CorrectionEmail correctionEmail) {}

    public CorrectionResult requestCorrection(long bookingId, String refundId, long version, boolean confirmedUnpaid, String note) {
        var booking = bookings.findByIdForUpdate(bookingId).orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
        var refund = refunds.findByIdForUpdate(refundId)
                .filter(r -> refunds.findAggregateReservationId(refundId).filter(booking.getId()::equals).isPresent())
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!confirmedUnpaid) throw new AppException(ErrorCode.INVALID_REQUEST,
                "Hãy kiểm tra ngân hàng và xác nhận chưa chuyển tiền.");
        if (refund.isWaitingForRecipientCorrection()) {
            var email = resends.currentCorrection(bookingId, refund);
            return new CorrectionResult(email == null || email.status() == AuditNotificationStatus.PERMANENT_FAILURE,
                    refund.getVersion(), email);
        }
        if (!Objects.equals(version, refund.getVersion())) throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                "Thông tin đã thay đổi. Hãy mở lại khoản hoàn và kiểm tra.");
        if (!refund.canRequestRecipientCorrection() || ledger.hasOutgoingEvidence(refund))
            throw new AppException(ErrorCode.INVALID_REQUEST, "Khoản hoàn cần kiểm tra lại. Chưa thể cho khách đổi tài khoản.");
        boolean needsEvidence = refund.isPayoutReconciliationRequired() || (refund.getPayoutStartedAt() != null && !ledger.ownsPayout(refund));
        if (needsEvidence && (note == null || note.isBlank()))
            throw new AppException(ErrorCode.INVALID_REQUEST, "Hãy ghi kết quả kiểm tra giao dịch tại ngân hàng.");
        if (refund.getPayoutEvidence() != null) refund.setPayoutEvidence(refund.getPayoutEvidence().changeDestination());
        refund.setRecipientCorrectionRequestedAt(Instant.now());
        refund.setPayoutStartedAt(null);
        refund.setBankPayoutUserId(null);
        refund.setPayoutStartedBy(null);
        refund.setPayoutReconciliationRequired(false);
        refund.setStatus(RefundStatus.REQUESTED);
        refund.setMessage("Đang chờ khách sửa tài khoản. Mã QR tạm khóa.");
        refunds.saveAndFlush(refund);
        audit.record(booking, "PAYMENT_REFUND", refundId, ReservationAuditAction.REFUND,
                "Đã xác nhận chưa chuyển tiền và yêu cầu khách sửa tài khoản.", null, null,
                Map.of("refundCode", refund.getRefundCode(), "note", note == null ? "" : note.trim()), null, null);
        var decision = refund.getCancellationId() == null ? null : decisions.findById(refund.getCancellationId()).orElseThrow();
        for (var old : outbox.findByReservationIdOrderByIdDesc(bookingId)) {
            if (refundId.equals(old.getRefundId()) && accountNotice(old)
                    && (old.getStatus() == AuditNotificationStatus.PENDING || old.getStatus() == AuditNotificationStatus.FAILED)) {
                old.setStatus(AuditNotificationStatus.SUPERSEDED);
                old.setUpdatedAtUtc(Instant.now());
            }
        }
        var mailRow = enqueue(booking, decision, refundId, CORRECTION, "v" + version);
        return new CorrectionResult(mailRow != null && mailRow.getStatus() == AuditNotificationStatus.PERMANENT_FAILURE,
                refund.getVersion(), resends.currentCorrection(bookingId, refund));
    }

    static boolean isBookingNotice(AuditNotificationOutbox row) {
        return row.getCancellationId() != null || CORRECTION.equals(row.getNotificationType());
    }

    @EventListener
    public void onDecision(CancellationNoticeEvent event) {
        var decision = decisions.findById(event.cancellationId()).orElseThrow();
        var booking = bookings.findById(decision.getReservationId()).orElseThrow();
        if ("BOOKING_RESTORED".equals(event.type())) supersede(booking.getId());
        enqueue(booking, decision, event.refundId(), event.type(), "initial");
    }

    void supersede(long bookingId) {
        supersede(bookingId, null);
    }

    void supersede(long bookingId, String refundId) {
        for (var row : outbox.findByReservationIdOrderByIdDesc(bookingId)) {
            if ((refundId == null || refundId.equals(row.getRefundId())) && isBookingNotice(row) && (row.getStatus() == AuditNotificationStatus.PENDING
                    || row.getStatus() == AuditNotificationStatus.FAILED) && !isRelevant(row)) {
                row.setStatus(AuditNotificationStatus.SUPERSEDED);
                row.setUpdatedAtUtc(Instant.now());
            }
        }
    }

    public boolean isRelevant(AuditNotificationOutbox row) {
        if (CORRECTION.equals(row.getNotificationType())) return refunds.findById(row.getRefundId())
                .filter(r -> r.isWaitingForRecipientCorrection() && recipients.canEditRecipient(r)
                        && !row.getCreatedAtUtc().isBefore(r.getRecipientCorrectionRequestedAt())
                        && Objects.equals(r.getCancellationId(), row.getCancellationId())).isPresent();
        if (row.getCancellationId() == null) return false;
        var d = decisions.findById(row.getCancellationId()).orElse(null);
        if (d == null) return false;
        if ("REFUND_COMPLETED".equals(row.getNotificationType())) return true;
        if ("BOOKING_RESTORED".equals(row.getNotificationType())) return d.getRestoredAt() != null
                && decisions.findFirstByReservationIdOrderByIdDesc(d.getReservationId()).map(last -> last.getId().equals(d.getId())).orElse(false);
        if ("REFUND_ACCOUNT_ACCESS".equals(row.getNotificationType())) return editableRefund(row);
        if (!accountNotice(row)) return d.getRestoredAt() == null;
        return refunds.findById(row.getRefundId()).filter(r -> Objects.equals(r.getCancellationId(), d.getId())
                && !r.isRecipientContactPaused() && !r.isPayoutReconciliationRequired()
                && r.getStatus() == RefundStatus.AWAITING_CUSTOMER_INFO && r.getRecipient() == null).isPresent();
    }

    private static boolean accountNotice(AuditNotificationOutbox row) {
        return accountNoticeType(row.getNotificationType());
    }

    static boolean accountNoticeType(String type) {
        return Set.of("REFUND_ACCOUNT", "REFUND_REMINDER", "REFUND_ACCOUNT_ACCESS", CORRECTION).contains(type);
    }

    private boolean editableRefund(AuditNotificationOutbox row) {
        return row.getRefundId() != null && refunds.findById(row.getRefundId()).filter(r ->
                Objects.equals(r.getCancellationId(), row.getCancellationId()) && !r.isRecipientContactPaused()
                    && recipients.canEditRecipient(r)).isPresent();
    }

    private String resendType(AuditNotificationOutbox row) {
        if (isRelevant(row)) return row.getNotificationType();
        if (CORRECTION.equals(row.getNotificationType())) return null;
        if (accountNotice(row) && editableRefund(row)) return "REFUND_ACCOUNT_ACCESS";
        return null;
    }

    private AuditNotificationOutbox enqueue(Reservation booking, ReservationCancellation d, String refundId, String type, String occurrence) {
        Long decisionId = d == null ? null : d.getId();
        String key = type + ":" + Objects.toString(decisionId, "-") + ":" + Objects.toString(refundId, "-") + ":" + occurrence;
        if (outbox.existsByBusinessKey(key)) return null;
        var profile = booking.getCustomerProfile();
        var owner = profile.getLinkedUser();
        String email = owner != null && owner.getEmail() != null ? owner.getEmail() : profile.getEmail();
        var now = Instant.now();
        var row = outbox.save(AuditNotificationOutbox.builder().reservationId(booking.getId()).cancellationId(decisionId)
                .refundId(refundId).businessKey(key).notificationType(type).recipientEmail(email == null ? "" : email)
                .payloadJson(JsonNodeFactory.instance.objectNode()).nextAttemptAtUtc(now).createdAtUtc(now).updatedAtUtc(now).build());
        if (email == null || email.isBlank()) {
            row.setStatus(AuditNotificationStatus.PERMANENT_FAILURE);
            row.setLastError("Chưa có địa chỉ email của khách");
            recordDelivery(row);
            return row;
        }
        String path = "/booking/notice?id=" + row.getId();
        if (owner == null) {
            byte[] entropy = new byte[32];
            RANDOM.nextBytes(entropy);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
            row.setLinkDigest(sha256(token));
            row.setLinkExpiresAt(now.plus(Duration.ofDays(Math.max(1, linkDays))));
            path += "#token=" + token;
        }
        var refund = refundId == null ? null : refunds.findById(refundId).orElseThrow();
        Long amount = refund == null ? null : refund.getAmount();
        String status = switch (booking.getStatus()) {
            case CANCELLED -> d != null && "STAFF_REJECTED".equals(d.getKind()) ? "Đã từ chối" : "Đã hủy";
            case CONFIRMED -> "Đã xác nhận";
            case DRAFT -> "Chờ xác nhận";
            default -> booking.getStatus().name();
        };
        String subject, body, button = "Xem chi tiết đặt phòng";
        switch (type) {
            case CORRECTION -> {
                subject = "Vui lòng sửa tài khoản nhận tiền hoàn";
                body = "Khách sạn đang chờ bạn kiểm tra và sửa tài khoản cho khoản " + refund.getRefundCode()
                        + ". Hãy bấm nút bên dưới, nhập thông tin đúng rồi chọn Lưu thông tin nhận tiền.";
                button = "Sửa tài khoản nhận tiền";
            }
            case "REFUND_ACCOUNT", "REFUND_REMINDER" -> {
                subject = "Bổ sung tài khoản nhận hoàn tiền";
                body = "Khoản "
                        + refund.getRefundCode() + " đang chờ thông tin nhận tiền. Vui lòng mở liên kết để cung cấp tài khoản.";
                button = "Bổ sung tài khoản nhận hoàn tiền";
            }
            case "REFUND_ACCOUNT_ACCESS" -> {
                subject = "Liên kết tài khoản nhận hoàn tiền";
                body = "Mở khoản " + refund.getRefundCode() + " để xem thông tin nhận tiền hiện tại.";
                button = "Xem tài khoản nhận hoàn";
            }
            case "BOOKING_RESTORED" -> {
                subject = "Đã khôi phục đặt phòng";
                status = booking.getStatus() == ReservationStatus.CONFIRMED ? "Đã xác nhận" : "Chờ xác nhận";
                amount = ledger.getNetPaidAmount(booking.getId());
                body = "Khách sạn đã giữ lại phòng và số tiền thanh toán ghi dưới đây. Những khoản hoàn do lần hủy nhầm đã dừng. Khách sạn xin lỗi Quý khách về sự bất tiện này.";
            }
            case "REFUND_COMPLETED" -> {
                subject = "Đã xác nhận hoàn tiền";
                amount = refund.getActualRefundAmount();
                body = "Khách sạn đã xác nhận khoản " + refund.getRefundCode() + " được hoàn thành.";
            }
            default -> { subject = "Thông báo đặt phòng " + status.toLowerCase(Locale.ROOT);
                body = "Khách sạn đã ghi nhận quyết định đối với đặt phòng của Quý khách. Vui lòng mở chi tiết để xem trạng thái."; }
        }
        try {
            var message = mail.bookingNotice(email, booking, subject, body, button, path, amount, status);
            row.setEncryptedMessage(codec.encode(message));
        } catch (RuntimeException error) {
            row.setStatus(AuditNotificationStatus.PERMANENT_FAILURE);
            row.setLastError("Không thể chuẩn bị email. Kiểm tra cấu hình rồi gửi lại.");
            recordDelivery(row);
            return row;
        }
        audit.record(booking, ReservationAuditAction.CANCEL, "Đã xếp hàng email " + subject + " (#" + row.getId() + ")");
        poll.wakeAfterCommit();
        return row;
    }

    private AuditNotificationOutbox notice(long id) {
        return outbox.findById(id).filter(BookingNoticeService::isBookingNotice)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_OWNER));
    }

    private void authorize(AuditNotificationOutbox row, Reservation booking, User user, String token) {
        var owner = booking.getCustomerProfile().getLinkedUser();
        if (owner != null) {
            if (user != null && owner.getId().equals(user.getId())) return;
        } else if (Objects.equals(booking.getCustomerProfile().getEmail(), row.getRecipientEmail()) && token != null && token.length() <= 100 && row.getLinkDigest() != null
                && row.getLinkExpiresAt().isAfter(Instant.now()) && MessageDigest.isEqual(
                    row.getLinkDigest().getBytes(StandardCharsets.US_ASCII), sha256(token).getBytes(StandardCharsets.US_ASCII))) return;
        throw new AppException(ErrorCode.RESERVATION_NOT_OWNER, "Liên kết không hợp lệ hoặc đã hết hạn. Vui lòng đăng nhập đúng tài khoản hoặc liên hệ khách sạn để cấp lại.");
    }

    @Transactional(readOnly = true)
    public GuestView view(long id, User user, String token) {
        var row = notice(id);
        var booking = bookings.findById(row.getReservationId()).orElseThrow();
        authorize(row, booking, user, token);
        var r = row.getRefundId() == null ? null : refunds.findById(row.getRefundId()).orElseThrow();
        boolean editable = r != null && accountNotice(row) && Objects.equals(r.getCancellationId(), row.getCancellationId())
                && recipients.canEditRecipient(r);
        String visibleStatus = booking.getStatus() == ReservationStatus.CANCELLED && "STAFF_REJECTED".equals(booking.getCancellationReasonCode())
                ? "STAFF_REJECTED" : booking.getStatus().name();
        return new GuestView(booking.getId(), booking.getReservationCode(), visibleStatus, row.getNotificationType(),
                row.getRefundId(), r == null ? null : r.getAmount(), r == null ? null : r.getStatus().name(), editable,
                r == null || r.getRecipient() == null || (editable && r.needsRecipientConfirmation())
                        ? null : recipients.masked(r.getRecipient(), false),
                booking.getCheckIn(), booking.getCheckOut(), r != null && r.isWaitingForRecipientCorrection(),
                r == null ? null : r.getPayoutStartedAt(), r != null && r.isPayoutReconciliationRequired());
    }

    public RefundRecipientResponse submit(long id, User user, String token, RefundRecipientRequest request) {
        var row = notice(id);
        var booking = bookings.findByIdForUpdate(row.getReservationId()).orElseThrow();
        authorize(row, booking, user, token);
        if (!accountNotice(row)) throw new AppException(ErrorCode.INVALID_REQUEST);
        var refund = refunds.findByIdForUpdate(row.getRefundId()).filter(r -> Objects.equals(r.getCancellationId(), row.getCancellationId())
                && refunds.findAggregateReservationId(r.getId()).filter(booking.getId()::equals).isPresent())
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_OWNER));
        var result = recipients.saveForAuthorizedRefund(refund, booking, request, user);
        supersede(booking.getId());
        return result;
    }

    void lockBookingForDelivery(Long noticeId) {
        outbox.findCancellationBookingId(noticeId).ifPresent(bookings::findByIdForUpdate);
    }

    void recordDelivery(AuditNotificationOutbox row) {
        if (!isBookingNotice(row)) return;
        var booking = bookings.getReferenceById(row.getReservationId());
        audit.recordSystem(booking, "BOOKING_EMAIL", row.getId().toString(), ReservationAuditAction.CANCEL,
                "Email " + row.getNotificationType() + " · " + row.getStatus().name(), null, null,
                Map.of("attempts", row.getAttempts(), "status", row.getStatus().name()), null,
                "booking-email:" + row.getId() + ":" + row.getStatus() + ":" + row.getAttempts());
    }

    public void resend(long bookingId, long noticeId, String key) {
        var booking = bookings.findByIdForUpdate(bookingId).orElseThrow();
        var row = notice(noticeId);
        String type = resendType(row);
        if (!Objects.equals(row.getReservationId(), bookingId) || type == null) throw new AppException(ErrorCode.INVALID_REQUEST, "Email không còn phù hợp với trạng thái hiện tại");
        var related = resends.related(bookingId, row.getRefundId(), row.getCancellationId(), type);
        if (related.stream().anyMatch(n -> n.getBusinessKey() != null && n.getBusinessKey().endsWith(":resend-" + key))) return;
        if (resends.awaitingDeliveryResult(related))
            throw new AppException(ErrorCode.INVALID_REQUEST, "Hãy chờ kết quả của lần gửi email trước.");
        if (!related.isEmpty() && resends.resendAt(related).isAfter(Instant.now()))
            throw new AppException(ErrorCode.AUTH_RATE_LIMITED, "Chưa đến giờ gửi lại email.");
        for (var old : related) {
            if (old.getStatus() == AuditNotificationStatus.PENDING || old.getStatus() == AuditNotificationStatus.FAILED) {
                old.setStatus(AuditNotificationStatus.SUPERSEDED);
                old.setUpdatedAtUtc(Instant.now());
            }
        }
        var decision = row.getCancellationId() == null ? null : decisions.findById(row.getCancellationId()).orElseThrow();
        enqueue(booking, decision, row.getRefundId(), type, "resend-" + key);
    }

    @Transactional(readOnly = true)
    public List<Long> overdueReservations() {
        return refunds.overdueReservationIds(Instant.now().minus(Duration.ofDays(Math.max(1, contactDays))));
    }

    public void remind(String refundId) {
        var id = refunds.findAggregateReservationId(refundId).orElse(null);
        if (id == null) return;
        var booking = bookings.findByIdForUpdate(id).orElseThrow();
        var r = refunds.findById(refundId).orElseThrow();
        if (r.getCancellationId() == null || r.getStatus() != RefundStatus.AWAITING_CUSTOMER_INFO || r.getRecipient() != null
                || r.isRecipientContactPaused() || r.isPayoutReconciliationRequired()) return;
        var d = decisions.findById(r.getCancellationId()).orElseThrow();
        if (d.getRestoredAt() != null && r.getSourceType() == RefundSourceType.ACCEPTED_ALLOCATION) return;
        long hours = Duration.between(r.getRequestedAtUtc(), Instant.now()).toHours();
        if (hours >= Math.max(1, contactDays) * 24L) return;
        String occurrence = hours >= Math.max(firstHours + 1, secondHours) ? "second" : hours >= Math.max(1, firstHours) ? "first" : null;
        if (occurrence != null) enqueue(booking, d, refundId, "REFUND_REMINDER", occurrence);
    }

    @Transactional(readOnly = true)
    public List<DeliveryView> deliveries(long booking, Instant checkedAt) {
        var rows = outbox.findByReservationIdOrderByIdDesc(booking);
        var times = resends.availableTimes(rows);
        return rows.stream().filter(BookingNoticeService::isBookingNotice).map(row -> {
            boolean eligible = resendType(row) != null;
            Instant availableAt = eligible ? times.get(BookingNoticeResends.Group.of(row)) : null;
            return new DeliveryView(row.getId(), row.getNotificationType(), row.getRefundId(), row.getStatus().name(),
                    row.getAttempts(), row.getCreatedAtUtc(), row.getSentAtUtc(), row.getLastError(),
                    availableAt != null && !availableAt.isAfter(checkedAt), availableAt, eligible && availableAt == null);
        }).toList();
    }
}
