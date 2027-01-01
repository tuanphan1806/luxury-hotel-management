package com.hotel.backend.dto.response;

import com.hotel.backend.entity.PaymentProviderEvent;
import com.hotel.backend.constant.SePayEvidence;

import java.time.LocalDateTime;
import java.time.Instant;
import com.hotel.backend.constant.PaymentProviderEventStatus;

/**
 * Dữ liệu tối thiểu cho Staff/Admin đối soát giao dịch vào/ra chưa ghép được.
 * Không trả raw webhook hay số tài khoản đầy đủ.
 */
public record SePayReviewEventResponse(
        String eventId,
        Long eventVersion,
        String providerEventId,
        String providerReference,
        String bankReferenceCode,
        String transferType,
        Long amount,
        String paymentCode,
        String providerOccurredAt,
        Instant providerOccurredAtUtc,
        Instant receivedAtUtc,
        Integer processingAttempts,
        String accountNumberMasked,
        String message,
        PaymentProviderEventStatus status,
        String paymentTransactionId,
        String reviewedBy,
        Instant reviewedAtUtc,
        String reviewNote,
        LocalDateTime createdAt,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean cancellationDebit,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean awaitingEvidence,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean linkedCompletionPending,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
        java.util.List<String> disputedRefundCodes) {

    public static SePayReviewEventResponse from(PaymentProviderEvent event) {
        return from(event, false);
    }

    public static SePayReviewEventResponse from(PaymentProviderEvent event, boolean cancellation) {
        return new SePayReviewEventResponse(
                event.getId(),
                event.getVersion(),
                event.getProviderEventId(),
                event.getProviderReference(),
                event.getBankReferenceCode(),
                event.getTransferType(),
                event.getAmount(),
                event.getPaymentCode(),
                event.getProviderOccurredAt(),
                event.getProviderOccurredAtUtc(),
                event.getReceivedAtUtc(),
                event.getProcessingAttempts(),
                event.getAccountNumberMasked(),
                event.getMessage(),
                event.getStatus(),
                event.getPaymentTransaction() != null
                        ? event.getPaymentTransaction().getId() : null,
                event.getReviewedBy(),
                event.getReviewedAtUtc(),
                event.getReviewNote(),
                event.getCreatedAt(), cancellation ? Boolean.TRUE : null,
                !event.getDisputedRefundCodes().isEmpty() || SePayEvidence.withheld(event.getLastError()) ? Boolean.TRUE : null,
                SePayEvidence.PENDING_COMPLETION.equals(event.getLastError()) ? Boolean.TRUE : null,
                event.getDisputedRefundCodes().stream().sorted().toList());
    }
}
