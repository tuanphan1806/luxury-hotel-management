package com.hotel.backend.dto.response;

import com.hotel.backend.constant.PricingAlgorithmVersion;
import com.hotel.backend.constant.RefundChannel;
import lombok.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.Instant;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReservationInvoiceResponse {
    private String invoiceNumber;
    private Long reservationId;
    private String reservationCode;
    private LocalDateTime issuedAt;
    private Instant issuedAtUtc;
    private String hotelName;
    private String hotelAddress;
    private String hotelPhone;
    private String hotelEmail;
    private String hotelTaxCode;

    private String customerName;
    private String customerPhone;
    private String customerEmail;
    private String customerAddress;

    private LocalDateTime plannedCheckIn;
    private LocalDateTime plannedCheckOut;
    private LocalDateTime actualCheckIn;
    private LocalDateTime actualCheckOut;
    private Integer guestCount;
    private String note;
    private PricingAlgorithmVersion pricingVersion;

    private List<RoomTypeLine> roomTypes;
    private List<PaymentLine> payments;
    private List<ReservationServiceResponse> services;

    private BigDecimal plannedRoomCharge;
    private BigDecimal roomCharge;
    private BigDecimal actualRoomCharge;
    private BigDecimal extraGuestCharge;
    /**
     * Informational room-price increase since the original commitment.
     * Included in actualRoomCharge for Pricing V2.
     */
    private BigDecimal postCommitmentRoomIncrease;
    private BigDecimal earlyCheckoutAdjustment;
    private BigDecimal lateCheckoutFee;
    private BigDecimal checkoutAdditionalFee;
    private BigDecimal addOnServiceAmount;
    private BigDecimal discountAmount;
    private BigDecimal taxAmount;
    private BigDecimal totalAmount;
    private List<RoomFolio> roomFolios;
    private List<String> groupRoomNames;
    private BigDecimal separatelySettledAmount;
    private BigDecimal netSeparatelySettledAmount;
    private Long grossPaidAmount;
    private Long refundedAmount;
    private Long completedRefundAmount;
    private Long netPaidAmount;
    private Long balanceAmount;
    private Long remainingAmount;
    private String settlementStatus;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RoomTypeLine {
        private String roomTypeCode;
        private String roomTypeName;
        private Integer quantity;
        private BigDecimal pricePerRoomForStay;
        private BigDecimal plannedRoomCharge;
        private BigDecimal actualRoomCharge;
        private BigDecimal plannedExtraGuestCharge;
        private BigDecimal extraGuestCharge;
        /**
         * Complete line obligation: room charge plus extra-guest charge.
         */
        private BigDecimal plannedSubtotal;
        private BigDecimal actualSubtotal;
        private String appliedPackage;
        private String pricingSnapshotHash;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PaymentLine {
        private String transactionId;
        private String transactionReference;
        private String provider;
        private String purpose;
        private String status;
        private Long amount;
        private Long receivedAmount;
        private Long refundAmount;
        private Long completedRefundAmount;
        private java.util.Map<String, Long> completedRefundByChannel;
        private Long refundOutstandingAmount;
        private String refundProvider;
        private RefundChannel refundChannel;
        private LocalDateTime paidAt;
        private Instant paidAtUtc;
        private LocalDateTime createdAt;
    }
}
