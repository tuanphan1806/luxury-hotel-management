package com.hotel.backend.dto.request;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/** Absolute discount in whole VND. Zero removes a previous discount. */
public record CheckoutDiscountRequest(
        @NotNull @PositiveOrZero @Digits(integer = 10, fraction = 0) BigDecimal discountAmount,
        @NotNull @PositiveOrZero @JsonDeserialize(using = ExactIntegerDeserializer.class) Long expectedTotalAmount,
        @NotNull @PositiveOrZero @JsonDeserialize(using = ExactIntegerDeserializer.class) Long reservationVersion,
        @NotBlank String paymentRevision,
        Reason reasonCode,
        @Size(max = 500) String reason) {

    public enum Reason { AT_COUNTER, LOYALTY, SERVICE_RECOVERY, CORRECTION, OTHER }
}
