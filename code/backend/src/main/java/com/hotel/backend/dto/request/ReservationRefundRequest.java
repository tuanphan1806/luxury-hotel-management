package com.hotel.backend.dto.request;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.RefundChannel;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

@Data
public class ReservationRefundRequest {
    private RefundChannel refundChannel;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean channelChangeConfirmed;

    // Keep the original idempotency payload for older clients that send only the channel.
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonDeserialize(using = ExactIntegerDeserializer.class)
    private Long expectedRefundAmount;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String paymentRevision;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Long reservationVersion;

    /** @deprecated Backend tự định tuyến theo từng giao dịch thu tiền gốc. */
    @Deprecated
    private PaymentProvider refundProvider;
}
