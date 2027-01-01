package com.hotel.backend.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * Simple, operation-facing view of money received and refunded.
 *
 * <p>Receipts and refunds use transaction dates. Invoice totals use issue dates.
 * Unmatched provider events are deliberately excluded from revenue totals and
 * surfaced separately for reconciliation.</p>
 */
public final class MoneyReportResponse {
    private MoneyReportResponse() {
    }

    public record Breakdown(
            BigDecimal cashIncome,
            BigDecimal transferIncome,
            BigDecimal totalIncome,
            BigDecimal cashRefund,
            BigDecimal transferRefund,
            BigDecimal totalRefund,
            BigDecimal netRevenue,
            long paymentCount,
            long refundCount) {
    }

    public record InvoiceSummary(BigDecimal recognizedRevenue, long invoiceCount) {
        public static final InvoiceSummary EMPTY = new InvoiceSummary(BigDecimal.ZERO, 0);

        public InvoiceSummary plus(InvoiceSummary other) {
            return new InvoiceSummary(recognizedRevenue.add(other.recognizedRevenue),
                    invoiceCount + other.invoiceCount);
        }
    }

    public record Period(
            LocalDate period,
            LocalDate periodEndExclusive,
            Breakdown amounts,
            InvoiceSummary invoices) {
    }

    public record Report(
            LocalDate from,
            LocalDate to,
            String timezone,
            String granularity,
            Breakdown totals,
            InvoiceSummary invoices,
            List<Period> periods,
            long unmatchedTransferCount,
            long unmatchedTransferReviewCount,
            long pendingUnmatchedRefundCount,
            BigDecimal unmatchedTransferAmount,
            Instant generatedAtUtc) {
    }

    public enum Metric { INCOME, REFUND, NET }

    public record ReservationMoney(
            Long reservationId,
            String reservationCode,
            String reservationStatus,
            Breakdown amounts,
            Instant lastMovementAtUtc,
            LocalDate period,
            LocalDate periodEndExclusive,
            @JsonInclude(JsonInclude.Include.NON_NULL) String unlinkedRefundCode) {

        public ReservationMoney(
                Long reservationId,
                String reservationCode,
                String reservationStatus,
                Breakdown amounts,
                Instant lastMovementAtUtc) {
            this(
                    reservationId,
                    reservationCode,
                    reservationStatus,
                    amounts,
                    lastMovementAtUtc,
                    null,
                    null,
                    null);
        }
    }

    public record ReservationMoneyPage(
            List<ReservationMoney> content,
            int page,
            int size,
            long totalElements,
            int totalPages) {
    }
}
