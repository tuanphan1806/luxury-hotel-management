package com.hotel.backend.service;

import com.hotel.backend.constant.AuditNotificationStatus;
import com.hotel.backend.dto.response.ManualRefundDetailsResponse.CorrectionEmail;
import com.hotel.backend.entity.AuditNotificationOutbox;
import com.hotel.backend.entity.PaymentRefund;
import com.hotel.backend.repository.AuditNotificationOutboxRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

@Service
class BookingNoticeResends {
    private final AuditNotificationOutboxRepository outbox;
    private final Duration cooldown;

    BookingNoticeResends(AuditNotificationOutboxRepository outbox,
            @Value("${app.refund.notice-resend-minutes:15}") int minutes) {
        this.outbox = outbox;
        this.cooldown = Duration.ofMinutes(Math.max(1, minutes));
    }

    List<AuditNotificationOutbox> related(long bookingId, String refundId, Long cancellationId, String type) {
        return outbox.findByReservationIdAndRefundIdOrderByIdDesc(bookingId, refundId).stream()
                .filter(n -> Objects.equals(cancellationId, n.getCancellationId()))
                .filter(n -> type.equals(n.getNotificationType()) || (BookingNoticeService.accountNoticeType(type)
                        && BookingNoticeService.accountNoticeType(n.getNotificationType())))
                .toList();
    }

    boolean awaitingDeliveryResult(List<AuditNotificationOutbox> rows) {
        return rows.stream().anyMatch(n -> n.isAcceptanceUncertain() || n.getStatus() == AuditNotificationStatus.PROCESSING
                || n.getStatus() == AuditNotificationStatus.REVIEW_REQUIRED);
    }

    Instant resendAt(List<AuditNotificationOutbox> rows) {
        return rows.get(0).getCreatedAtUtc().plus(cooldown);
    }

    CorrectionEmail currentCorrection(long bookingId, PaymentRefund refund) {
        var related = related(bookingId, refund.getId(), refund.getCancellationId(), BookingNoticeService.CORRECTION);
        var latest = related.stream().filter(n -> BookingNoticeService.CORRECTION.equals(n.getNotificationType())
                && !n.getCreatedAtUtc().isBefore(refund.getRecipientCorrectionRequestedAt())).findFirst();
        if (latest.isEmpty()) return null;
        var row = latest.get();
        boolean held = awaitingDeliveryResult(related) || row.getStatus() == AuditNotificationStatus.SUPERSEDED;
        Instant available = held ? null : resendAt(related);
        return new CorrectionEmail(row.getId(), row.getStatus(), row.getDeliveryStatus(), row.getSentAtUtc(),
                row.getStatus() == AuditNotificationStatus.FAILED ? row.getNextAttemptAtUtc() : null,
                available, available != null && !Instant.now().isBefore(available), row.isAcceptanceUncertain());
    }
}
