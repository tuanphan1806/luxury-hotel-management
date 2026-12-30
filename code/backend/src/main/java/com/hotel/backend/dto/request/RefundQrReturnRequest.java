package com.hotel.backend.dto.request;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.Data;

@Data
public class RefundQrReturnRequest {
    public enum TransferState { NOT_SENT, SENT_OR_UNKNOWN, VERIFIED_UNPAID }
    private TransferState transferState;
    @jakarta.validation.constraints.Size(max = 500)
    private String evidence;

    @NotNull
    @PositiveOrZero
    private Long refundVersion;
}
