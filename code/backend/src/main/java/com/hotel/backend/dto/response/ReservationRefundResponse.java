package com.hotel.backend.dto.response;

import com.hotel.backend.constant.RefundChannel;
import com.hotel.backend.constant.RefundCompletionMethod;
import com.hotel.backend.constant.RefundStatus;
import com.hotel.backend.entity.PaymentRefund;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/** Thông tin hoàn tiền an toàn để khách theo dõi, không chứa dữ liệu ngân hàng nhạy cảm. */
@Data
@Builder
public class ReservationRefundResponse {
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean cancellationReceiptAvailable;
    private String refundId;
    private String refundCode;
    private Long refundVersion;
    private boolean recipientContactPaused;
    private boolean canRequestRecipientCorrection;
    private boolean waitingForRecipientCorrection;
    private boolean payoutReconciliationRequired;
    private RefundCompletionMethod completionMethod;
    private RefundChannel channel;
    private String bankSummary;
    private boolean recipientLocked;
    private boolean needsPayoutReview;
    private boolean verifiedUnpaid;
    private RefundStatus status;
    private boolean awaitingStaffConfirmation;
    private Long amount;
    private long disbursedAmount;
    private LocalDateTime requestedAt;
    private LocalDateTime completedAt;
    private LocalDateTime transferredAt;
    private String proofImageUrl;
    private String proofContentType;

    public static ReservationRefundResponse from(PaymentRefund refund) {
        boolean completed = refund.getStatus() == RefundStatus.SUCCEEDED;
        var receipt = completed ? refund.getProofAsset() : null;
        return ReservationRefundResponse.builder()
                .refundId(refund.getId())
                .cancellationReceiptAvailable(refund.cancellationAllocation() && refund.requiresCashClaim()
                        && refund.getStatus() == RefundStatus.SUCCEEDED ? Boolean.TRUE : null)
                .refundCode(refund.getRefundCode())
                .refundVersion(refund.getVersion())
                .recipientContactPaused(refund.isRecipientContactPaused())
                .canRequestRecipientCorrection(refund.canRequestRecipientCorrection())
                .waitingForRecipientCorrection(refund.isWaitingForRecipientCorrection())
                .payoutReconciliationRequired(refund.isPayoutReconciliationRequired())
                .recipientLocked(refund.isRecipientLocked())
                .needsPayoutReview(!refund.hasCashResponsibility() && (refund.getCancellationId() != null || refund.isPayoutReconciliationRequired()) && !completed && !refund.isVoidedByRestoration()
                        && refund.getNoPayoutVerifiedAt() == null && (refund.isPayoutReconciliationRequired() || refund.getPayoutStartedAt() != null || refund.isManualFallbackOpen()
                        || refund.getProofAsset() != null || refund.getStatus() == RefundStatus.FAILED || refund.getStatus() == RefundStatus.PROCESSING || refund.getStatus() == RefundStatus.MANUAL_REVIEW))
                .verifiedUnpaid(!refund.hasCashResponsibility() && refund.getStatus() == RefundStatus.FAILED && refund.getNoPayoutVerifiedAt() != null)
                .bankSummary(refund.getRecipient() == null
                        || (!refund.isRecipientLocked() && refund.needsRecipientConfirmation()) ? null
                        : refund.getRecipient().getBankName() + " ****" + refund.getRecipient().getAccountNumberLast4())
                .completionMethod(refund.getCompletionMethod())
                .channel(refund.getChannel())
                .status(refund.getStatus())
                .awaitingStaffConfirmation(refund.isAwaitingStaffConfirmation())
                .amount(refund.getAmount())
                .disbursedAmount(refund.disbursedAmount())
                .requestedAt(refund.getRequestedAt())
                .completedAt(refund.getCompletedAt())
                .transferredAt(refund.getManualTransferredAt())
                .proofImageUrl(receipt != null ? receipt.receiptPath() : null)
                .proofContentType(receipt != null ? receipt.getContentType() : null)
                .build();
    }
}
