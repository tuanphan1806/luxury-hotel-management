package com.hotel.backend.entity;

import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.PaymentPurpose;
import com.hotel.backend.constant.PaymentStatus;
import com.hotel.backend.util.PaymentUtil;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;
import java.time.Instant;

@Entity
@Table(name = "payment_transactions")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PaymentTransaction {

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", updatable = false, nullable = false)
    private String id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "reservation_id", nullable = false)
    private Reservation reservation;

    @Column(name = "room_folio_collection_id")
    private Long roomFolioCollectionId;

    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @Column(name = "stay_tender", columnDefinition = "jsonb", updatable = false)
    private StayTender stayTender;

    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @Column(name = "cash_origin", columnDefinition = "jsonb", updatable = false)
    private CashOrigin cashOrigin;

    // Mã giao dịch nội bộ (gửi sang cổng thanh toán)
    @Column(name = "txn_ref", unique = true, nullable = false)
    private String txnRef;

    // Mã giao dịch từ cổng thanh toán trả về
    @Column(name = "provider_txn_id")
    private String providerTxnId;

    /** Mã tham chiếu ngân hàng, dùng để chống ghi nhận trùng giữa webhook và API đối soát. */
    @Column(name = "provider_reference")
    private String providerReference;

    @Enumerated(EnumType.STRING)
    @Column(name = "provider", nullable = false)
    private PaymentProvider provider;

    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(name = "purpose", nullable = false, length = 32,
            columnDefinition = "VARCHAR(32) DEFAULT 'FINAL_PAYMENT'")
    private com.hotel.backend.constant.PaymentPurpose purpose =
            com.hotel.backend.constant.PaymentPurpose.FINAL_PAYMENT;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private PaymentStatus status;

    // Số tiền (VND)
    @Column(name = "amount", nullable = false)
    private Long amount;

    /** Số tiền QR yêu cầu ban đầu. */
    @Column(name = "expected_amount")
    private Long expectedAmount;

    // Immutable quote accepted by the desk. A negative balance means credit already held.
    @Column(name = "collection_intent", length = 12, updatable = false)
    private String collectionIntent;

    @Column(name = "confirmed_balance", updatable = false)
    private Long confirmedBalance;

    @Column(name = "confirmed_revision", length = 36, updatable = false)
    private String confirmedRevision;

    @Column(name = "confirmed_version", updatable = false)
    private Long confirmedVersion;

    /** SUCCESS records a bank receipt. Only this comparison verifies the ordered amount. */
    public Boolean wholeStayQrMatched() {
        if ((collectionIntent == null && stayTender == null) || provider != PaymentProvider.SEPAY || receivedAmount == null
                || status != PaymentStatus.SUCCESS) return null;
        return receivedAmount.equals(expectedAmount)
                && receivedAmount.equals(acceptedAmount);
    }

    public long authorizedAdvance() {
        if (!"ADVANCE".equals(collectionIntent) || confirmedBalance == null || expectedAmount == null
                || purpose != PaymentPurpose.FINAL_PAYMENT || roomFolioCollectionId != null) return 0;
        return Math.max(0, expectedAmount - Math.max(0, confirmedBalance));
    }

    /** Số tiền SePay xác nhận đã vào tài khoản merchant. */
    @Column(name = "received_amount")
    private Long receivedAmount;

    /**
     * Phần tiền khách sạn thực sự phân bổ cho nghĩa vụ của reservation.
     * NULL biểu thị row legacy chưa được đối soát chắc chắn.
     */
    @Column(name = "accepted_amount")
    private Long acceptedAmount;

    /**
     * Phần tiền đã nhận nhưng phải hoàn. NULL biểu thị allocation legacy chưa
     * được quyết định; không được diễn giải như 0.
     */
    @Column(name = "refund_required_amount")
    private Long refundRequiredAmount;

    @Column(name = "currency", nullable = false)
    @Builder.Default
    private String currency = "VND";

    // Nội dung thanh toán
    @Column(name = "order_info")
    private String orderInfo;

    // IP khách hàng
    @Column(name = "ip_address")
    private String ipAddress;

    // Mã/kênh ngân hàng do nhà cung cấp trả về
    @Column(name = "bank_code")
    private String bankCode;

    @Column(name = "provider_pay_date", length = 32)
    private String providerPayDate;

    @Column(name = "card_type", length = 20)
    private String cardType;

    // Mã phản hồi từ cổng thanh toán
    @Column(name = "response_code")
    private String responseCode;

    // Thông báo lỗi (nếu có)
    @Column(name = "message")
    private String message;

    // Mã giao dịch hoàn tiền
    @Column(name = "refund_txn_id")
    private String refundTxnId;

    @Column(name = "refund_amount")
    private Long refundAmount;

    /** Phương thức dùng để hoàn tiền, tách biệt với phương thức thanh toán gốc. */
    @Enumerated(EnumType.STRING)
    @Column(name = "refund_provider", length = 20)
    private PaymentProvider refundProvider;

    @Column(name = "refund_completed_at")
    private LocalDateTime refundCompletedAt;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    // The expiry fallback for legacy payments compares createdAt in hotel time.
    @PrePersist
    private void onCreate() {
        createdAt = PaymentUtil.hotelNow();
        updatedAt = createdAt;
    }

    @PreUpdate
    private void onUpdate() {
        updatedAt = PaymentUtil.hotelNow();
    }

    // Thời gian thanh toán thành công
    @Column(name = "paid_at")
    private LocalDateTime paidAt;

    @Column(name = "expires_at")
    private LocalDateTime expiresAt;

    /** Canonical UTC timestamp for financial settlement; paidAt is retained for compatibility. */
    @Column(name = "paid_at_utc")
    private Instant paidAtUtc;

    /** Canonical UTC expiry boundary; expiresAt is retained for stay-time compatibility clients. */
    @Column(name = "expires_at_utc")
    private Instant expiresAtUtc;

    public Long effectiveExpectedAmount() {
        return expectedAmount != null ? expectedAmount : amount;
    }

    public Instant effectiveExpiryUtc() {
        return expiresAtUtc != null ? expiresAtUtc
                : expiresAt == null ? null : expiresAt.atZone(PaymentUtil.HOTEL_ZONE).toInstant();
    }

    public boolean hasLiveExpiry() {
        Instant end = effectiveExpiryUtc();
        return end != null && end.isAfter(Instant.now());
    }
}
