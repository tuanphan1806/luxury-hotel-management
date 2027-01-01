package com.hotel.backend.dto.response;

import com.hotel.backend.constant.RefundRecipientStatus;
import com.hotel.backend.constant.AuditNotificationStatus;
import lombok.Builder;
import lombok.Data;

import java.time.Instant;
import java.time.LocalDateTime;

@Data
@Builder
public class ManualRefundDetailsResponse {
    public record CorrectionEmail(long noticeId, AuditNotificationStatus status, String deliveryStatus, Instant sentAt,
            Instant nextAttemptAt, Instant resendAvailableAt, boolean canResendNow, boolean acceptanceUncertain) {}

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private CancellationReceipt cancellationReceipt;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean earlierTransferOnly;
    private String refundId;
    private String transactionId;
    private Instant validUntil;
    private boolean verificationRequired;
    private String verifiedReceiver;
    private String verifiedReceiverKey;
    private String receiptPayer;
    private String receiptPayerKey;
    private boolean collectedByProxy;
    private String mandate;
    private boolean otherScreen;
    private boolean mayReportUnknown;
    private Long refundVersion;
    private Long reservationId;
    private String reservationCode;
    private Long amount;
    private Long expectedAmount;
    private String refundCode;
    private String status;
    private String canonicalStatus;
    private String recipientId;
    private Long recipientVersion;
    private RefundRecipientStatus recipientStatus;
    private String bankCode;
    private String bankName;
    private String accountNumber;
    private String accountHolderName;
    private String transferContent;
    private boolean payoutStartRequired;
    private Instant payoutStartedAt;
    private boolean waitingForRecipientCorrection;
    private CorrectionEmail correctionEmail;
    private boolean bankDebitReported;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean receiptDisputed;
    private boolean canRequestRecipientCorrection;
    private boolean recipientCorrectionUnderReview;
    private boolean payoutReconciliationRequired;
    private boolean payoutHandledByAnotherOperator;
    private String refundQrCodeUrl;
    private Long proofAssetId;
    private String proofImageUrl;
    private String proofContentType;
    private boolean awaitingBankConfirmation;
    private boolean awaitingStaffConfirmation;
    private Instant bankConfirmedAtUtc;
    private Instant fallbackAvailableAtUtc;
    private boolean fallbackAvailable;
    private boolean fallbackOpened;
    private String fallbackOpenedBy;
    private Instant fallbackOpenedAtUtc;
    private LocalDateTime transferredAt;
    private LocalDateTime completedAt;
    private String confirmedBy;
    private String fallbackReason;
    private String completionMethod;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private BankDebitReview debitReview;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Long debitRevision;
    private String bankReferenceCode;
}
