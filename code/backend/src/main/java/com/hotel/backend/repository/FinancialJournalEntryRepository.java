package com.hotel.backend.repository;

import com.hotel.backend.constant.FinancialPostingKind;
import com.hotel.backend.constant.FinancialSourceType;
import com.hotel.backend.entity.FinancialJournalEntry;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface FinancialJournalEntryRepository
        extends JpaRepository<FinancialJournalEntry, Long> {

    Optional<FinancialJournalEntry> findBySourceTypeAndSourceIdAndPostingKind(
            FinancialSourceType sourceType,
            String sourceId,
            FinancialPostingKind postingKind);

    boolean existsBySourceTypeAndSourceIdAndPostingKind(
            FinancialSourceType sourceType,
            String sourceId,
            FinancialPostingKind postingKind);

    // Opposite movements can cancel in the net balance while neither one is classified.
    @Query("""
        select count(j) from FinancialJournalEntry j join j.providerEvent e
        where j.businessDate=:date and
          j.postingKind=com.hotel.backend.constant.FinancialPostingKind.PROVIDER_CASH_OBSERVED
          and exists (select r.id from PaymentRefund r where
            r.sourceKey like 'reservation-cancellation:%'
            and r.sourceType=com.hotel.backend.constant.RefundSourceType.ACCEPTED_ALLOCATION
            and r.channel=com.hotel.backend.constant.RefundChannel.MANUAL_BANK_TRANSFER and
            ((lower(e.transferType)='out' and e.paymentCode=r.refundCode) or
             (lower(e.transferType)='in' and e.paymentCode is null and e.refundAttempt like concat(r.refundCode,' TK%'))))
          and not exists (select x.id from FinancialJournalEntry x where x.providerEvent=e and
            (x.postingKind=com.hotel.backend.constant.FinancialPostingKind.REFUND_ALLOCATED or
             x.postingKind=com.hotel.backend.constant.FinancialPostingKind.PAYMENT_ALLOCATED or x.reversalOfEntry=j))
        """)
    long pendingCancellationMovements(@Param("date") LocalDate date);

    // Observed debits are cash movements, not necessarily refunds to the guest.
    // Include an observed debit in completed refunds only after allocation to a real refund.
    @Query("""
        select coalesce(sum(j.totalCredit),0) from FinancialJournalEntry j
        join j.providerEvent e where j.businessDate=:date and
        j.postingKind=com.hotel.backend.constant.FinancialPostingKind.PROVIDER_CASH_OBSERVED
        and lower(e.transferType)='out' and exists (select r.id from PaymentRefund r where
          r.refundCode=e.paymentCode and r.sourceKey like 'reservation-cancellation:%'
          and r.sourceType=com.hotel.backend.constant.RefundSourceType.ACCEPTED_ALLOCATION
          and r.channel=com.hotel.backend.constant.RefundChannel.MANUAL_BANK_TRANSFER)
        and not exists (select x.id from FinancialJournalEntry x where x.providerEvent=e and
          x.postingKind=com.hotel.backend.constant.FinancialPostingKind.REFUND_ALLOCATED and x.refund is not null)
        """)
    BigDecimal nonRefundDebits(@Param("date") LocalDate date);

    @Query("""
        select coalesce(sum(j.totalDebit),0) from FinancialJournalEntry j
        join j.providerEvent e left join j.reversalOfEntry reversed where j.businessDate=:date and
        ((j.postingKind=com.hotel.backend.constant.FinancialPostingKind.REVERSAL and
          reversed.providerEvent=e and lower(e.transferType)='out' and
          exists (select d.id from CancellationDebitDecision d where d.eventId=e.id))
        or (j.postingKind=com.hotel.backend.constant.FinancialPostingKind.PROVIDER_CASH_OBSERVED
          and lower(e.transferType)='in' and e.paymentCode is null and exists
          (select r.id from PaymentRefund r where e.refundAttempt like concat(r.refundCode,' TK%')
           and r.sourceKey like 'reservation-cancellation:%'
           and r.sourceType=com.hotel.backend.constant.RefundSourceType.ACCEPTED_ALLOCATION
           and r.channel=com.hotel.backend.constant.RefundChannel.MANUAL_BANK_TRANSFER)))
        """)
    BigDecimal nonPaymentCredits(@Param("date") LocalDate date);

    List<FinancialJournalEntry> findAllByBusinessDateOrderByPostedAtUtcAscIdAsc(
            LocalDate businessDate);

    @EntityGraph(attributePaths = "reservation")
    Page<FinancialJournalEntry> findAllByBusinessDate(LocalDate businessDate, Pageable pageable);

    @Query("""
            select count(entry) as entryCount,
                   coalesce(sum(entry.totalDebit), 0) as totalDebit,
                   coalesce(sum(entry.totalCredit), 0) as totalCredit,
                   coalesce(sum(case when entry.totalDebit <> entry.totalCredit then 1 else 0 end), 0)
                       as unbalancedCount
            from FinancialJournalEntry entry
            where entry.businessDate = :businessDate
            """)
    BusinessDayJournalSummary summarizeBusinessDate(@Param("businessDate") LocalDate businessDate);

    boolean existsByPaymentTransactionId(String paymentTransactionId);

    boolean existsByRefundId(String refundId);

    boolean existsByInvoiceId(Long invoiceId);

    interface BusinessDayJournalSummary {
        Long getEntryCount();
        BigDecimal getTotalDebit();
        BigDecimal getTotalCredit();
        Long getUnbalancedCount();
    }
}
