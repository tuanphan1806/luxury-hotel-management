package com.hotel.backend.service;

import com.hotel.backend.constant.*;
import com.hotel.backend.entity.User;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.repository.MediaAssetRepository;
import com.hotel.backend.repository.PaymentRefundRepository;
import com.hotel.backend.repository.ReservationAuditLogRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class RefundProofReader {
    private final MediaAssetRepository assets;
    private final PaymentRefundRepository refunds;
    private final RefundRecipientService recipients;
    private final FileStorageService files;
    private final ReservationAuditLogRepository audit;
    public record Receipt(String type, byte[] bytes) {}

    @Transactional(readOnly = true)
    public Receipt read(long id, User user, String guestToken) {
        var asset = assets.findById(id).filter(a -> a.getPurpose() == UploadFolder.REFUND_PROOFS
                && a.getStatus() == MediaAssetStatus.ACTIVE).orElseThrow(this::unavailable);
        if (user == null || user.getType() != UserType.ADMIN) {
            var refund = refunds.findByProofAsset_Id(id).orElseThrow(this::unavailable);
            var booking = refund.getReservation() != null ? refund.getReservation()
                    : refund.getPaymentTransaction() == null ? null : refund.getPaymentTransaction().getReservation();
            if (user != null && user.getType() == UserType.STAFF) {
                if (user.getId() == null || (!user.getId().equals(asset.getUploadedByUserId())
                        && !audit.handledRefundOrBooking(user.getId(), refund.getId(), booking == null ? null : booking.getId(),
                                java.util.List.of(ReservationAuditAction.CONFIRM, ReservationAuditAction.CANCEL,
                                        ReservationAuditAction.PAYMENT_RECEIVED)))) throw unavailable();
            } else {
                if (refund.getStatus() != RefundStatus.SUCCEEDED || booking == null || booking.getCustomerProfile() == null
                        || (user == null && booking.getCustomerProfile().getLinkedUser() != null)) throw unavailable();
                try {
                    recipients.ensureCanAccess(user, booking, guestToken);
                } catch (AppException e) {
                    if (e.getErrorCode() == ErrorCode.RESERVATION_NOT_OWNER) throw unavailable();
                    throw e;
                }
            }
        }
        try { return new Receipt(asset.getContentType(), files.readReceipt(asset.getObjectKey())); }
        catch (java.io.IOException e) { throw unavailable(); }
    }

    private AppException unavailable() { return new AppException(ErrorCode.RESOURCE_NOT_FOUND); }
}
