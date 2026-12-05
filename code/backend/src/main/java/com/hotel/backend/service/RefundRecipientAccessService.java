package com.hotel.backend.service;

import com.hotel.backend.constant.ReservationAuditAction;
import com.hotel.backend.entity.RefundRecipient;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.repository.PaymentRefundRepository;
import com.hotel.backend.repository.RefundRecipientRepository;
import com.hotel.backend.repository.ReservationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
@PreAuthorize("hasRole('ADMIN')")
public class RefundRecipientAccessService {
    private final RefundRecipientRepository recipients;
    private final PaymentRefundRepository refunds;
    private final ReservationRepository bookings;
    private final RefundDataCipher cipher;
    private final ReservationAuditService audit;

    public record Account(String bankName, String accountNumber, String accountHolderName) {}
    public record Version(String recipientId, String bankSummary, String refundCode, LocalDateTime savedAt) {}

    @Transactional(readOnly = true)
    public List<Version> history(long bookingId) {
        return recipients.findByReservationIdOrderByProvidedAtDescIdDesc(bookingId).stream()
                .map(r -> new Version(r.getId(), r.getBankName() + " · ****" + r.getAccountNumberLast4(),
                        r.getPaymentRefund() == null ? null : r.getPaymentRefund().getRefundCode(), r.getProvidedAt()))
                .toList();
    }

    @Transactional
    public Account current(long bookingId, String refundId) {
        var refund = refunds.findById(refundId)
                .filter(r -> refunds.findAggregateReservationId(refundId).filter(id -> id == bookingId).isPresent())
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
        var r = refund.getRecipient();
        if (r == null) throw new AppException(ErrorCode.RESOURCE_NOT_FOUND, "Khách chưa gửi tài khoản.");
        if (r.getReservation() == null || r.getReservation().getId() != bookingId) {
            throw new AppException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        return reveal(bookingId, r, "Hồ sơ hủy", refundId);
    }

    @Transactional
    public Account historical(long bookingId, String recipientId) {
        var r = recipients.findByIdAndReservationId(recipientId, bookingId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
        return reveal(bookingId, r, "lịch sử tài khoản của đơn", r.getPaymentRefund() == null ? null : r.getPaymentRefund().getId());
    }

    private Account reveal(long bookingId, RefundRecipient r, String screen, String refundId) {
        var booking = bookings.getReferenceById(bookingId);
        audit.record(booking, "REFUND_RECIPIENT", r.getId(), ReservationAuditAction.REFUND,
                "Đã xem tài khoản nhận tiền trong " + screen, null, null,
                refundId == null ? Map.of("screen", screen) : Map.of("screen", screen, "refundId", refundId), null, null);
        return new Account(r.getBankName(), cipher.decrypt(r.getAccountNumberCiphertext()), cipher.decrypt(r.getAccountHolderCiphertext()));
    }
}
