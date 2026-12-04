package com.hotel.backend.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

@Getter
@Setter
public class BankRefundConfirmationRequest {
    @PositiveOrZero
    private Long refundVersion;

    @NotBlank
    private String recipientId;

    @NotNull
    @PositiveOrZero
    private Long recipientVersion;

    @NotNull(message = "Cần nhập thời điểm chuyển khoản trên biên lai")
    private LocalDateTime transferredAt;

    @NotNull(message = "Cần đính kèm ảnh biên lai của khoản hoàn")
    @Positive
    private Long proofAssetId;
}
