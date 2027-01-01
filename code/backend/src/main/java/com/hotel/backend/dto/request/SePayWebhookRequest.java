package com.hotel.backend.dto.request;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.math.BigDecimal;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class SePayWebhookRequest {
    // Jackson's default float-to-long conversion silently drops non-zero fractions.
    private BigDecimal id;
    private String gateway;
    private String transactionDate;
    private String accountNumber;
    private String subAccount;
    private String code;
    private String content;
    private String transferType;
    private String description;
    private BigDecimal transferAmount;
    private Long accumulated;
    private String referenceCode;

    public Long transactionId() {
        return positiveInteger(id);
    }

    public Long amountVnd() {
        return positiveInteger(transferAmount);
    }

    private static Long positiveInteger(BigDecimal value) {
        if (value == null || value.signum() <= 0) return null;
        try {
            return value.longValueExact();
        } catch (ArithmeticException notAnIntegerOrOutOfRange) {
            return null;
        }
    }
}
