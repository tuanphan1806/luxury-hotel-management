package com.hotel.backend.dto.response;

import com.hotel.backend.constant.RefundChannel;
import com.hotel.backend.constant.RefundStatus;
import com.hotel.backend.constant.RefundCompletionMethod;
import com.hotel.backend.entity.PaymentRefund;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/** Thông tin hoàn tiền an toàn để khách theo dõi, không chứa dữ liệu ngân hàng nhạy cảm. */
@Data
@Builder
public class ReservationRefundResponse {
    private RefundChannel channel;
    private RefundStatus status;
    private RefundCompletionMethod completionMethod;
    private boolean awaitingStaffConfirmation;
    private Long amount;
    private LocalDateTime requestedAt;
    private LocalDateTime completedAt;
    private LocalDateTime transferredAt;
    private String proofImageUrl;
    private String proofContentType;

    public static ReservationRefundResponse from(PaymentRefund refund) {
        var receipt = refund.getStatus() == RefundStatus.SUCCEEDED ? refund.getProofAsset() : null;
        return ReservationRefundResponse.builder()
                .channel(refund.getChannel())
                .status(refund.getStatus())
                .completionMethod(refund.getCompletionMethod())
                .awaitingStaffConfirmation(refund.isAwaitingStaffConfirmation())
                .amount(refund.getAmount())
                .requestedAt(refund.getRequestedAt())
                .completedAt(refund.getCompletedAt())
                .transferredAt(refund.getManualTransferredAt())
                .proofImageUrl(receipt != null ? receipt.getUrl() : null)
                .proofContentType(receipt != null ? receipt.getContentType() : null)
                .build();
    }
}
