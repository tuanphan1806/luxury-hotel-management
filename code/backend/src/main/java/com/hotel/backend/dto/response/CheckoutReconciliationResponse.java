package com.hotel.backend.dto.response;

import com.hotel.backend.constant.CheckoutReconciliationStatus;
import com.hotel.backend.constant.PricingAlgorithmVersion;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CheckoutReconciliationResponse {
    private Long reservationId;
    private String reservationCode;
    private LocalDateTime calculatedAt;
    private String paymentRevision;
    private Long reservationVersion;
    private Long requiredAmount;
    private Long acceptedAmount;
    private Long reservedRefundAmount;
    private Long uncoveredRefundAmount;
    private List<com.hotel.backend.constant.RefundChannel> previousRefundChannels;
    private Long outstandingAmount;
    private Long privateSurplus;
    private Long deltaAmount;
    private PricingAlgorithmVersion pricingVersion;
    private Long plannedRoomCharge;
    private Long actualRoomCharge;
    private List<CheckoutRoomChargeLineResponse> roomChargeLines;
    private Long extraGuestCharge;
    private List<CheckoutExtraGuestChargeLineResponse> extraGuestLines;
    private Long postCommitmentRoomIncrease;
    private Long lateCheckoutFee;
    private Long earlyCheckoutAdjustment;
    private Long checkoutAdditionalFee;
    private Long discountAmount;
    private Long maxDiscountAmount;
    private Long addOnServiceAmount;
    private boolean paymentPending;
    private Long pendingWholeStayAmount;
    private boolean qrMismatch;
    private boolean roomFolioInProgress;
    private boolean refundPending;
    private String outdatedCheckoutRefundId;
    private boolean checkoutPayoutNeedsReview;
    private CheckoutReconciliationStatus status;
    private List<String> blockingReasons;
}
