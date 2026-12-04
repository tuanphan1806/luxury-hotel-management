package com.hotel.backend.service;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.hotel.backend.constant.*;
import com.hotel.backend.dto.request.RefundRecipientRequest;
import com.hotel.backend.dto.response.RefundRecipientResponse;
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
    @Value("${app.refund.notice-link-days:14}") private int linkDays;
    @Value("${app.refund.notice-resend-minutes:15}") private int resendMinutes;
    @Value("${app.refund.notice-first-hours:48}") private long firstHours;
    @Value("${app.refund.notice-second-hours:168}") private long secondHours;
    @Value("${app.refund.contact-after-days:30}") private long contactDays;

    public record DeliveryView(long id, String type, String refundId, String status, int attempts, Instant created,
            Instant sent, String error, boolean canResend) {}
    public record GuestView(long reservationId, String reservationCode, String status, String type, String refundId,
            Long amount, String refundStatus, boolean canEdit, RefundRecipientResponse recipient,
            java.time.LocalDateTime checkIn, java.time.LocalDateTime checkOut) {}

    @EventListener
    public void onDecision(CancellationNoticeEvent event) {
        var decision = decisions.findById(event.cancellationId()).orElseThrow();
        var booking = bookings.findById(decision.getReservationId()).orElseThrow();
        if ("BOOKING_RESTORED".equals(event.type())) supersede(booking.getId());
        enqueue(booking, decision, event.refundId(), event.type(), "initial");
    }

    void supersede(long bookingId) {
        for (var row : outbox.findByReservationIdOrderByIdDesc(bookingId)) {
            if (row.getCancellationId() != null && (row.getStatus() == AuditNotificationStatus.PENDING
                    || row.getStatus() == AuditNotificationStatus.FAILED) && !isRelevant(row)) {
                row.setStatus(AuditNotificationStatus.SUPERSEDED);
                row.setUpdatedAtUtc(Instant.now());
            }
        }
    }

    public boolean isRelevant(AuditNotificationOutbox row) {
        if (row.getCancellationId() == null) return false;
        var d = decisions.findById(row.getCancellationId()).orElse(null);
        if (d == null) return false;
        if ("REFUND_COMPLETED".equals(row.getNotificationType())) return true;
        if ("BOOKING_RESTORED".equals(row.getNotificationType())) return d.getRestoredAt() != null
                && decisions.findFirstByReservationIdOrderByIdDesc(d.getReservationId()).map(last -> last.getId().equals(d.getId())).orElse(false);
        if ("REFUND_ACCOUNT_ACCESS".equals(row.getNotificationType())) return editableRefund(row);
        if (!accountNotice(row)) return d.getRestoredAt() == null;
        return refunds.findById(row.getRefundId()).filter(r -> Objects.equals(r.getCancellationId(), d.getId())
                && r.getStatus() == RefundStatus.AWAITING_CUSTOMER_INFO && r.getRecipient() == null).isPresent();
    }

    private static boolean accountNotice(AuditNotificationOutbox row) {
        return Set.of("REFUND_ACCOUNT", "REFUND_REMINDER", "REFUND_ACCOUNT_ACCESS").contains(row.getNotificationType());
    }

    private boolean editableRefund(AuditNotificationOutbox row) {
        return row.getRefundId() != null && refunds.findById(row.getRefundId()).filter(r ->
                Objects.equals(r.getCancellationId(), row.getCancellationId()) && !r.isRecipientLocked()
                && (r.getStatus() == RefundStatus.AWAITING_CUSTOMER_INFO || r.getStatus() == RefundStatus.REQUESTED
                    || r.getStatus() == RefundStatus.READY_FOR_MANUAL_TRANSFER)).isPresent();
    }

    private String resendType(AuditNotificationOutbox row) {
        if (row.getStatus() == AuditNotificationStatus.PROCESSING || row.getStatus() == AuditNotificationStatus.REVIEW_REQUIRED
                || row.isAcceptanceUncertain()) return null;
        if (isRelevant(row)) return row.getNotificationType();
        if (accountNotice(row) && editableRefund(row)) return "REFUND_ACCOUNT_ACCESS";
        return null;
    }

    private void enqueue(Reservation booking, ReservationCancellation d, String refundId, String type, String occurrence) {
        String key = type + ":" + d.getId() + ":" + Objects.toString(refundId, "-") + ":" + occurrence;
        if (outbox.existsByBusinessKey(key)) return;
        var profile = booking.getCustomerProfile();
        var owner = profile.getLinkedUser();
        String email = owner != null && owner.getEmail() != null ? owner.getEmail() : profile.getEmail();
        var now = Instant.now();
        var row = outbox.save(AuditNotificationOutbox.builder().reservationId(booking.getId()).cancellationId(d.getId())
                .refundId(refundId).businessKey(key).notificationType(type).recipientEmail(email == null ? "" : email)
                .payloadJson(JsonNodeFactory.instance.objectNode()).nextAttemptAtUtc(now).createdAtUtc(now).updatedAtUtc(now).build());
        if (email == null || email.isBlank()) {
            row.setStatus(AuditNotificationStatus.PERMANENT_FAILURE);
            row.setLastError("Chưa có địa chỉ email của khách");
            recordDelivery(row);
            return;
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
            case CANCELLED -> "STAFF_REJECTED".equals(d.getKind()) ? "Đã từ chối" : "Đã hủy";
            case CONFIRMED -> "Đã xác nhận";
            case DRAFT -> "Chờ xác nhận";
            default -> booking.getStatus().name();
        };
        String subject, body, button = "Xem chi tiết đặt phòng";
        switch (type) {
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
            return;
        }
        audit.record(booking, ReservationAuditAction.CANCEL, "Đã xếp hàng email " + subject + " (#" + row.getId() + ")");
        poll.wakeAfterCommit();
    }

    private AuditNotificationOutbox notice(long id) {
        return outbox.findById(id).filter(n -> n.getCancellationId() != null)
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
                && !r.isRecipientLocked() && (r.getStatus() == RefundStatus.AWAITING_CUSTOMER_INFO || r.getStatus() == RefundStatus.REQUESTED
                || r.getStatus() == RefundStatus.READY_FOR_MANUAL_TRANSFER);
        String visibleStatus = booking.getStatus() == ReservationStatus.CANCELLED && "STAFF_REJECTED".equals(booking.getCancellationReasonCode())
                ? "STAFF_REJECTED" : booking.getStatus().name();
        return new GuestView(booking.getId(), booking.getReservationCode(), visibleStatus, row.getNotificationType(),
                row.getRefundId(), r == null ? null : r.getAmount(), r == null ? null : r.getStatus().name(), editable,
                r == null || r.getRecipient() == null ? null : recipients.masked(r.getRecipient(), false),
                booking.getCheckIn(), booking.getCheckOut());
    }

    public RefundRecipientResponse submit(long id, User user, String token, RefundRecipientRequest request) {
        var row = notice(id);
        var booking = bookings.findByIdForUpdate(row.getReservationId()).orElseThrow();
        authorize(row, booking, user, token);
        if (!accountNotice(row)) throw new AppException(ErrorCode.INVALID_REQUEST);
        var refund = refunds.findByIdForUpdate(row.getRefundId()).filter(r -> Objects.equals(r.getCancellationId(), row.getCancellationId())
                && r.getReservation().getId().equals(booking.getId())).orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_OWNER));
        var result = recipients.saveForAuthorizedRefund(refund, booking, request, user);
        supersede(booking.getId());
        return result;
    }

    void lockBookingForDelivery(Long noticeId) {
        outbox.findCancellationBookingId(noticeId).ifPresent(bookings::findByIdForUpdate);
    }

    void recordDelivery(AuditNotificationOutbox row) {
        if (row.getCancellationId() == null) return;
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
        var related = outbox.findByReservationIdOrderByIdDesc(bookingId).stream()
                .filter(n -> Objects.equals(n.getCancellationId(), row.getCancellationId()) && Objects.equals(n.getRefundId(), row.getRefundId())
                        && (n.getNotificationType().equals(type) || (accountNotice(row) && accountNotice(n)))).toList();
        if (related.stream().anyMatch(n -> n.getBusinessKey() != null && n.getBusinessKey().endsWith(":resend-" + key))) return;
        if (!related.isEmpty() && related.get(0).getCreatedAtUtc().plus(Duration.ofMinutes(Math.max(1, resendMinutes))).isAfter(Instant.now()))
            throw new AppException(ErrorCode.AUTH_RATE_LIMITED, "Vui lòng chờ trước khi gửi lại email");
        if (related.stream().anyMatch(n -> n.getStatus() == AuditNotificationStatus.PROCESSING || n.isAcceptanceUncertain()))
            throw new AppException(ErrorCode.INVALID_REQUEST, "Đang xác minh lần gửi email trước.");
        for (var old : related) {
            if (old.getStatus() == AuditNotificationStatus.PENDING || old.getStatus() == AuditNotificationStatus.FAILED) {
                old.setStatus(AuditNotificationStatus.SUPERSEDED);
                old.setUpdatedAtUtc(Instant.now());
            }
        }
        enqueue(booking, decisions.findById(row.getCancellationId()).orElseThrow(), row.getRefundId(), type, "resend-" + key);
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
        if (r.getCancellationId() == null || r.getStatus() != RefundStatus.AWAITING_CUSTOMER_INFO || r.getRecipient() != null) return;
        var d = decisions.findById(r.getCancellationId()).orElseThrow();
        if (d.getRestoredAt() != null && r.getSourceType() == RefundSourceType.ACCEPTED_ALLOCATION) return;
        long hours = Duration.between(r.getRequestedAtUtc(), Instant.now()).toHours();
        if (hours >= Math.max(1, contactDays) * 24L) return;
        String occurrence = hours >= Math.max(firstHours + 1, secondHours) ? "second" : hours >= Math.max(1, firstHours) ? "first" : null;
        if (occurrence != null) enqueue(booking, d, refundId, "REFUND_REMINDER", occurrence);
    }

    @Transactional(readOnly = true)
    public List<DeliveryView> deliveries(long booking) {
        return outbox.findByReservationIdOrderByIdDesc(booking).stream().filter(r -> r.getCancellationId() != null)
                .map(r -> new DeliveryView(r.getId(), r.getNotificationType(), r.getRefundId(), r.getStatus().name(), r.getAttempts(),
                        r.getCreatedAtUtc(), r.getSentAtUtc(), r.getLastError(), resendType(r) != null)).toList();
    }
}
