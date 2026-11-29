package com.hotel.backend.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class ManualRefundCompleteRequest extends BankRefundConfirmationRequest {
    @NotBlank(message = "Lý do xác nhận thủ công không được để trống")
    @Size(max = 255, message = "Lý do xác nhận thủ công tối đa 255 ký tự")
    private String fallbackReason;
}
