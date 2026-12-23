package com.hotel.backend.dto.response;

import com.fasterxml.jackson.databind.JsonNode;
import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.RefundChannel;
import com.hotel.backend.constant.RefundCompletionMethod;
import com.hotel.backend.constant.RefundRecipientStatus;
import com.hotel.backend.constant.RefundSourceType;
import com.hotel.backend.constant.RefundStatus;
import com.hotel.backend.entity.PaymentRefund;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@Builder
public class PaymentRefundResponse {
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private CancellationReceipt cancellationReceipt;
    private String refundId;
    private boolean verificationRequired;
    private String verifiedReceiver;
    private String verifiedReceiverKey;
    private String receiptPayer;
    private String receiptPayerKey;
    private boolean collectedByProxy;
    private Long refundVersion;
    private boolean cancellationRefund;
    private boolean cashStartRequired;
    private String cashClaimedBy;
    private String cashSource;
    private Long cashDrawer;
    private Long proposedDrawer;
    private boolean mayRecalculate;
    private boolean canChangeSource;
    private Long availableCash;
    private Long cashAfter;
    private boolean sourceChoice;
    private boolean screenOwner;
    private boolean mayHandOver;
    private boolean mayRecord;
    private boolean reportedCash;
    private java.time.Instant validUntil;
    private String mandate;
    private String cashBlock;
    private boolean mine;
    private boolean managerVerification;

    private Long originalPayerId;
    private String originalPayerName;
    private boolean cashReleaseAllowed;
    private java.time.Instant payoutStartedAt;
    private String transactionId;
    private String transactionReference;
    private String providerTransactionId;
    private Long bookingId;
    private String reservationCode;
    private PaymentProvider originalProvider;
    private PaymentProvider refundProvider;
    private RefundChannel refundChannel;
    private RefundStatus status;
    private String canonicalStatus;
    private RefundSourceType sourceType;
    private String canonicalSourceType;
    private String sourceKey;
    private Long amount;
    private Long requestedAmount;
    private Long actualRefundAmount;
    private String requestId;
    private String refundCode;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean debitHistory;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean debitReviewRequired;
    private Long expectedAmount;
    private String refundTransactionId;
    private String bankReferenceCode;
    private RefundCompletionMethod completionMethod;
    private String responseCode;
    private String transactionStatus;
    private String message;
    private java.time.Instant cancelledAtUtc;
    private String cancelledBy;
    private String cancellationReason;
    private JsonNode refundDetail;
    private RefundRecipientStatus recipientStatus;
    private String recipientBankCode;
    private String recipientBankName;
    private String recipientAccountMasked;
    private boolean recipientRequired;
    private boolean payoutReconciliationRequired;
    private String manualTransferReference;
    private LocalDateTime manualTransferredAt;
    private java.time.Instant manualTransferredAtUtc;
    private java.time.Instant manualFallbackAvailableAtUtc;
    private java.time.Instant manualFallbackOpenedAtUtc;
    private String manualFallbackOpenedBy;
    private String manualFallbackReason;
    private String proofImageUrl;
    private LocalDateTime requestedAt;
    private java.time.Instant requestedAtUtc;
    private LocalDateTime completedAt;
    private java.time.Instant completedAtUtc;
    private LocalDateTime updatedAt;
    private boolean canRetry;
    private boolean canCompleteManually;
    private boolean canCompleteCash;
    private boolean awaitingBankConfirmation;
    private boolean awaitingStaffConfirmation;

    public static PaymentRefundResponse from(PaymentRefund refund) {
        var payment = refund.getPaymentTransaction();
        var reservation = refund.getReservation() != null
                ? refund.getReservation()
                : payment != null ? payment.getReservation() : null;
        return PaymentRefundResponse.builder()
                .refundId(refund.getId())
                .cashSource(refund.getCashSource())
                .cashDrawer(refund.getCashClaimShiftId())
                .reportedCash(refund.getCashReportedAt() != null)
                .refundVersion(refund.getVersion())
                .cancellationRefund(refund.getCancellationId() != null)
                .cashStartRequired(refund.requiresCashClaim()
                        && refund.getStatus() == RefundStatus.REQUESTED && refund.getPayoutStartedAt() == null)
                .payoutStartedAt(refund.getPayoutStartedAt())
                .payoutReconciliationRequired(refund.isPayoutReconciliationRequired())
                .transactionId(payment != null ? payment.getId() : null)
                .transactionReference(payment != null ? payment.getTxnRef() : null)
                .providerTransactionId(payment != null ? payment.getProviderTxnId() : null)
                .bookingId(reservation != null ? reservation.getId() : null)
                .reservationCode(reservation != null ? reservation.getReservationCode() : null)
                .originalProvider(payment != null ? payment.getProvider() : refund.getProvider())
                .refundProvider(refund.getProvider())
                .refundChannel(refund.getChannel())
                .status(refund.getStatus())
                .canonicalStatus(refund.getStatus() != null
                        ? refund.getStatus().canonicalName() : null)
                .sourceType(refund.getSourceType())
                .canonicalSourceType(refund.getSourceType() != null
                        ? refund.getSourceType().canonicalName() : null)
                .sourceKey(refund.getSourceKey())
                .amount(refund.getAmount())
                .requestedAmount(refund.getRequestedAmount())
                .actualRefundAmount(refund.getActualRefundAmount())
                .requestId(refund.getRequestId())
                .refundCode(refund.getRefundCode())
                .expectedAmount(refund.getRequestedAmount() != null
                        ? refund.getRequestedAmount() : refund.getAmount())
                .refundTransactionId(refund.getProviderRefundTxnId())
                .bankReferenceCode(refund.getCompletionProviderEvent() != null
                        ? refund.getCompletionProviderEvent().getBankReferenceCode() : null)
                .completionMethod(refund.getCompletionMethod())
                .responseCode(refund.getResponseCode())
                .transactionStatus(refund.getTransactionStatus())
                .message(refund.getMessage())
                .cancelledAtUtc(refund.getCancelledAtUtc())
                .cancelledBy(refund.getCancelledBy())
                .cancellationReason(refund.getCancellationReason())
                .refundDetail(refund.getRefundDetailJson())
                .recipientStatus(refund.getRecipient() != null
                        ? refund.getRecipient().getStatus() : null)
                .recipientBankCode(refund.getRecipient() != null
                        ? refund.getRecipient().getBankCode() : null)
                .recipientBankName(refund.getRecipient() != null
                        ? refund.getRecipient().getBankName() : null)
                .recipientAccountMasked(refund.getRecipient() != null
                        ? "****" + refund.getRecipient().getAccountNumberLast4() : null)
                .recipientRequired(refund.getChannel() == RefundChannel.MANUAL_BANK_TRANSFER
                        && refund.getRecipient() == null
                        && refund.getStatus() == RefundStatus.AWAITING_CUSTOMER_INFO)
                .manualTransferReference(refund.getManualTransferReference())
                .manualTransferredAt(refund.getManualTransferredAt())
                .manualTransferredAtUtc(refund.getManualTransferredAtUtc())
                .manualFallbackAvailableAtUtc(refund.getManualFallbackAvailableAtUtc())
                .manualFallbackOpenedAtUtc(refund.getManualFallbackOpenedAtUtc())
                .manualFallbackOpenedBy(refund.getManualFallbackOpenedBy())
                .manualFallbackReason(refund.getManualFallbackReason())
                .proofImageUrl(refund.getProofAsset() != null ? refund.getProofAsset().receiptPath() : null)
                .requestedAt(refund.getRequestedAt())
                .requestedAtUtc(refund.getRequestedAtUtc())
                .completedAt(refund.getCompletedAt())
                .completedAtUtc(refund.getCompletedAtUtc())
                .updatedAt(refund.getUpdatedAt())
                .canRetry(refund.getStatus() == RefundStatus.CANCELLED && !refund.isVoidedByRestoration())
                .canCompleteManually(refund.isManualFallbackOpen())
                .canCompleteCash(refund.getChannel() == RefundChannel.CASH_AT_COUNTER
                        && refund.getStatus() == RefundStatus.REQUESTED)
                .awaitingBankConfirmation(refund.isAwaitingBankConfirmation())
                .awaitingStaffConfirmation(refund.isAwaitingStaffConfirmation())
                .build();
    }
}
