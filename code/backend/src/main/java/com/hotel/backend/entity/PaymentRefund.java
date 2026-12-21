package com.hotel.backend.entity;

import com.fasterxml.jackson.databind.JsonNode;
import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.RefundChannel;
import com.hotel.backend.constant.RefundSourceType;
import com.hotel.backend.constant.RefundStatus;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;
import java.time.Instant;

@Entity
@Table(name = "payment_refunds", indexes = {
        @Index(name = "idx_payment_refunds_status", columnList = "status"),
        @Index(name = "idx_payment_refunds_payment", columnList = "payment_transaction_id"),
        @Index(name = "idx_payment_refunds_source", columnList = "source_type,source_key")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PaymentRefund {

    private Long cancellationId;

    @Column(nullable = false)
    private boolean voidedByRestoration;

    private Instant payoutStartedAt;
    private String payoutStartedBy;
    // Login is an audit label. Only this account may resume a bank transfer.
    private Long bankPayoutUserId;
    private Long cashClaimUserId;
    private Long cashClaimShiftId;
    @Column(length = 16)
    private String cashSource;
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(length = 64)
    private String cashScreenHash;
    private Instant cashReadyAt;
    private Instant cashReportedAt;


    public boolean cancellationAllocation() {
        return sourceType == RefundSourceType.ACCEPTED_ALLOCATION && sourceKey != null
                && sourceKey.startsWith("reservation-cancellation:");
    }

    public boolean requiresCashClaim() {
        return channel == RefundChannel.CASH_AT_COUNTER;
    }

    /** Only the cash desk may resolve an outstanding handover, even after cancellation. */
    public boolean hasCashResponsibility() {
        // V47.1 could only identify a drawer by the historical login. No account was
        // authorized in that case. Keep the existing admin verification path for it.
        return requiresCashClaim() && (cashClaimUserId != null || cashReportedAt != null
                || cashScreenHash != null || cashSource != null);
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    private Long debitReviewSequence;

    private Instant noPayoutVerifiedAt;
    private Instant recipientCorrectionRequestedAt;
    private Long recipientQrVersion;
    @Column(nullable = false)
    private boolean recipientContactPaused;
    @Column(nullable = false)
    private boolean payoutReconciliationRequired;

    @Version
    @Column(nullable = false)
    private Long version;

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(updatable = false, nullable = false)
    private String id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "payment_transaction_id")
    private PaymentTransaction paymentTransaction;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "reservation_id")
    private Reservation reservation;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "provider_event_id")
    private PaymentProviderEvent providerEvent;

    /** Giao dịch tiền ra đã đối chiếu. Nhân viên hoàn tất hồ sơ ở bước riêng. */
    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "completion_provider_event_id", unique = true)
    private PaymentProviderEvent completionProviderEvent;

    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(name = "source_type", nullable = false, length = 32)
    private RefundSourceType sourceType = RefundSourceType.LEGACY;

    @Column(name = "source_key", unique = true, length = 191)
    private String sourceKey;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PaymentProvider provider;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private RefundChannel channel;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private RefundStatus status;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "recipient_id")
    private RefundRecipient recipient;

    @Column(nullable = false)
    private Long amount;

    @Column(name = "requested_amount", nullable = false)
    private Long requestedAmount;

    @Column(name = "actual_refund_amount")
    private Long actualRefundAmount;

    @Column(name = "request_id", nullable = false, unique = true, length = 32)
    private String requestId;

    @Column(name = "refund_code", nullable = false, unique = true, length = 64)
    private String refundCode;

    @Column(name = "provider_refund_txn_id")
    private String providerRefundTxnId;

    @Column(name = "response_code", length = 20)
    private String responseCode;

    @Column(name = "transaction_status", length = 20)
    private String transactionStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "completion_method", length = 32)
    private com.hotel.backend.constant.RefundCompletionMethod completionMethod;

    @Column(name = "manual_transfer_reference", unique = true, length = 100)
    private String manualTransferReference;

    @Column(name = "manual_transferred_by", length = 245)
    private String manualTransferredBy;

    @Column(name = "manual_transferred_at")
    private LocalDateTime manualTransferredAt;

    /** Canonical UTC timestamp; manualTransferredAt remains for compatibility reads. */
    @Column(name = "manual_transferred_at_utc")
    private Instant manualTransferredAtUtc;

    @Column(name = "manual_fallback_available_at_utc")
    private Instant manualFallbackAvailableAtUtc;

    @Column(name = "manual_fallback_opened_at_utc")
    private Instant manualFallbackOpenedAtUtc;

    @Column(name = "manual_fallback_opened_by", length = 245)
    private String manualFallbackOpenedBy;

    @Column(name = "manual_fallback_reason", length = 255)
    private String manualFallbackReason;

    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "proof_asset_id", unique = true)
    private MediaAsset proofAsset;

    @Column(length = 255)
    private String reason;

    @Column(length = 500)
    private String message;

    @Column(name = "requested_by", length = 245)
    private String requestedBy;

    @Column(name = "requested_at")
    private LocalDateTime requestedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @Column(name = "requested_at_utc")
    private Instant requestedAtUtc;

    @Column(name = "completed_at_utc")
    private Instant completedAtUtc;

    @Column(name = "cancelled_at_utc")
    private Instant cancelledAtUtc;

    @Column(name = "cancelled_by", length = 245)
    private String cancelledBy;

    @Column(name = "cancellation_reason", length = 255)
    private String cancellationReason;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "refund_detail_json", columnDefinition = "jsonb")
    private JsonNode refundDetailJson;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payout_evidence", columnDefinition = "jsonb")
    private PayoutEvidence payoutEvidence;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    // Older refunds could inherit another guest's account from the same booking.
    // A pre-submitted booking account cannot identify the sender of a separate transfer.
    public boolean needsRecipientConfirmation() {
        if (recipient == null) return false;
        var owner = recipient.getPaymentRefund();
        if (owner != null) return !java.util.Objects.equals(id, owner.getId());
        return sourceType == RefundSourceType.UNACCEPTED_PAYMENT
                || sourceType == RefundSourceType.ADDITIONAL_TRANSFER
                || sourceType == RefundSourceType.CHECKOUT_OVERPAYMENT
                || (paymentTransaction != null && paymentTransaction.getRoomFolioCollectionId() != null);
    }

    public boolean isAwaitingBankConfirmation() {
        return channel == RefundChannel.MANUAL_BANK_TRANSFER && recipient != null
                && completionProviderEvent == null
                && (status == RefundStatus.REQUESTED || status == RefundStatus.PROCESSING
                    || status == RefundStatus.READY_FOR_MANUAL_TRANSFER);
    }

    public boolean isAwaitingStaffConfirmation() {
        return channel == RefundChannel.MANUAL_BANK_TRANSFER && status == RefundStatus.PROCESSING
                && completionProviderEvent != null;
    }

    public boolean isManualFallbackOpen() {
        return isAwaitingBankConfirmation() && manualFallbackOpenedAtUtc != null;
    }

    public boolean isWaitingForRecipientCorrection() {
        return recipientCorrectionRequestedAt != null && !payoutReconciliationRequired
                && !voidedByRestoration && isAwaitingBankConfirmation();
    }

    public boolean canRequestRecipientCorrection() {
        return isAwaitingBankConfirmation() && recipientCorrectionRequestedAt == null && !voidedByRestoration
                && !(cancellationAllocation() && payoutReconciliationRequired)
                && noPayoutVerifiedAt == null && !isManualFallbackOpen() && proofAsset == null
                && manualTransferredAtUtc == null && providerRefundTxnId == null && actualRefundAmount == null;
    }

    public long disbursedAmount() {
        if (actualRefundAmount != null) return actualRefundAmount;
        return status == RefundStatus.SUCCEEDED && amount != null ? amount : 0L;
    }

    public boolean isRecipientLocked() {
        return status == RefundStatus.SUCCEEDED || payoutReconciliationRequired || payoutStartedAt != null || manualFallbackOpenedAtUtc != null
                || completionProviderEvent != null || proofAsset != null;
    }

    @PrePersist
    void inferLegacyChannel() {
        if (channel == null && provider != null) {
            channel = provider == PaymentProvider.CASH && status == RefundStatus.SUCCEEDED
                    ? RefundChannel.CASH_AT_COUNTER
                    : RefundChannel.MANUAL_BANK_TRANSFER;
        }
        if (requestedAmount == null) requestedAmount = amount;
        if (refundCode == null || refundCode.isBlank()) {
            refundCode = "RF" + java.util.UUID.randomUUID().toString().replace("-", "")
                    .substring(0, 16).toUpperCase(java.util.Locale.ROOT);
        }
        if (sourceKey == null || sourceKey.isBlank()) {
            sourceKey = "legacy:" + java.util.UUID.randomUUID();
        }
        if (reservation == null && paymentTransaction != null) {
            reservation = paymentTransaction.getReservation();
        }
        if (requestedAtUtc == null) requestedAtUtc = Instant.now();
    }
}
