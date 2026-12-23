package com.hotel.backend.dto.request;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.PastOrPresent;
import lombok.Data;

import java.time.LocalDateTime;

@Data
public class CashRefundCompleteRequest {
    @jakarta.validation.constraints.NotNull(message = "Hãy tải lại phiếu giao tiền trước khi xác nhận")
    private Long version;

    @AssertTrue(message = "Phải xác nhận đã giao tiền mặt cho khách")
    private boolean confirmed;

    @PastOrPresent(message = "Thời điểm hoàn tiền không được nằm trong tương lai")
    private LocalDateTime refundedAt;

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    @jakarta.validation.constraints.Size(max=64)
    private String screen;
}
