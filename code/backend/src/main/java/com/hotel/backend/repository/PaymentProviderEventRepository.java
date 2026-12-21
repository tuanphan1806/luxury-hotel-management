package com.hotel.backend.repository;

import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.PaymentProviderEventStatus;
import com.hotel.backend.entity.PaymentProviderEvent;
import com.hotel.backend.entity.PaymentRefund;
import com.hotel.backend.constant.RefundChannel;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

import java.util.Optional;
import java.util.List;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumSet;

public interface PaymentProviderEventRepository extends JpaRepository<PaymentProviderEvent, String> {
    // Search only identifiers visible to reviewers, never webhook payloads or account numbers.
    @Query("""
            select e from PaymentProviderEvent e left join e.paymentTransaction tx
            where e.provider = :provider and e.status = :status
              and (:term = '' or locate(lower(:term), lower(e.id)) > 0
                or locate(lower(:term), lower(e.providerEventId)) > 0
                or locate(lower(:term), lower(e.providerReference)) > 0
                or locate(lower(:term), lower(e.bankReferenceCode)) > 0
                or locate(lower(:term), lower(e.paymentCode)) > 0
                or locate(lower(:term), lower(tx.id)) > 0)
            order by e.createdAt, e.id
            """)
    Page<PaymentProviderEvent> reviewPage(@Param("provider") PaymentProvider provider,
            @Param("status") PaymentProviderEventStatus status, @Param("term") String term, Pageable page);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT event FROM PaymentProviderEvent event WHERE event.id = :id")
    Optional<PaymentProviderEvent> findByIdForUpdate(@Param("id") String id);

    // PostgreSQL must skip a live handler's row lock, even after its lease deadline.
    @Query(value = """
            SELECT * FROM payment_provider_events
            WHERE provider = 'SEPAY' AND (
              (status IN ('RECEIVED', 'PROCESSING') AND
                 coalesce(last_attempt_at_utc, received_at_utc, :cutoff) <= :cutoff)
              OR (status = 'FAILED_RETRYABLE' AND coalesce(next_retry_at_utc, :now) <= :now))
            ORDER BY coalesce(next_retry_at_utc, last_attempt_at_utc, received_at_utc), id
            LIMIT 1 FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<PaymentProviderEvent> lockNextInterrupted(@Param("cutoff") Instant cutoff, @Param("now") Instant now);

    Optional<PaymentProviderEvent> findByProviderAndDedupKey(
            PaymentProvider provider,
            String dedupKey);

    Optional<PaymentProviderEvent> findByProviderAndProviderEventId(
            PaymentProvider provider,
            String providerEventId);

    Optional<PaymentProviderEvent> findByProviderAndProviderReference(
            PaymentProvider provider,
            String providerReference);

    List<PaymentProviderEvent> findByProviderAndStatusOrderByCreatedAtAsc(
            PaymentProvider provider,
            com.hotel.backend.constant.PaymentProviderEventStatus status);

    boolean existsByPaymentCodeAndTransferTypeIgnoreCaseAndStatusIn(String code, String direction,
            Collection<com.hotel.backend.constant.PaymentProviderEventStatus> statuses);

    // No association to a refund is inferred from the amount. This is only a
    // temporary hold on re-opening an existing payout during a legacy upgrade.
    @Query(value = """
            SELECT EXISTS(SELECT 1 FROM payment_provider_events
              WHERE provider='SEPAY' AND lower(transfer_type)='out' AND amount=:amount
                AND (received_at_utc IS NULL OR received_at_utc >= :started) AND
                ((status='REVIEW_REQUIRED' AND last_error='SEPAY_LEGACY_DEBIT_NEEDS_ORIGINAL')
                OR (status IN ('PROCESSING','RECEIVED','FAILED_RETRYABLE')
                    AND coalesce(payment_code,'') NOT LIKE 'RF%'
                    AND coalesce(message,'') NOT LIKE 'SEPAY_DEBIT_V1 %')))
            """, nativeQuery = true)
    boolean hasIncompleteLegacyDebit(@Param("amount") long amount, @Param("started") Instant started);

    default boolean legacyPayoutHold(PaymentRefund refund) {
        if (refund.getChannel() != RefundChannel.MANUAL_BANK_TRANSFER) return false;
        Instant started = refund.getPayoutStartedAt() != null
                ? refund.getPayoutStartedAt() : refund.getManualFallbackOpenedAtUtc();
        Long amount = refund.getRequestedAmount() != null ? refund.getRequestedAmount() : refund.getAmount();
        return started != null && amount != null && hasIncompleteLegacyDebit(amount, started);
    }

    @Query("""
        select e from PaymentProviderEvent e where e.refundAttempt like concat(:code, ' TK%')
        and e.paymentCode is null and lower(e.transferType) = 'in'
        and e.status <> com.hotel.backend.constant.PaymentProviderEventStatus.PROCESSED
        """)
    List<PaymentProviderEvent> pendingReturns(@Param("code") String code);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        select e from PaymentProviderEvent e where
        (e.paymentCode = :code and lower(e.transferType) = 'out')
        or (e.refundAttempt like concat(:code, ' TK%') and lower(e.transferType) = 'in')
        order by e.id
        """)
    List<PaymentProviderEvent> lockMovements(@Param("code") String code);

    // A general review dismissal is not a reversal. Only a documented correction
    // of the observed posting may release an outgoing cancellation debit.
    @Query("""
        select e from PaymentProviderEvent e where e.paymentCode = :code and lower(e.transferType) = 'out'
        and (e.status <> com.hotel.backend.constant.PaymentProviderEventStatus.IGNORED or exists
          (select j.id from FinancialJournalEntry j where j.providerEvent = e and
           j.postingKind = com.hotel.backend.constant.FinancialPostingKind.PROVIDER_CASH_OBSERVED))
        and not exists (select d.id from CancellationDebitDecision d where d.eventId=e.id
            and d.finding in ('NOT_DEBITED','RETURNED','BANK_DELAY'))
        and not exists (select v.id from FinancialJournalEntry v where v.providerEvent = e and
           v.postingKind = com.hotel.backend.constant.FinancialPostingKind.REVERSAL and v.reversalOfEntry.providerEvent = e)
        """)
    List<PaymentProviderEvent> cancellationDebits(@Param("code") String code);

    default boolean blocksPayout(PaymentRefund refund) {
        if (!refund.cancellationAllocation() || refund.requiresCashClaim())
            return hasOutgoingRefundEvidence(refund.getRefundCode());
        return !cancellationDebits(refund.getRefundCode()).isEmpty()
                || !pendingReturns(refund.getRefundCode()).isEmpty();
    }

    default boolean hasOutgoingRefundEvidence(String refundCode) {
        return existsByPaymentCodeAndTransferTypeIgnoreCaseAndStatusIn(refundCode, "out",
                EnumSet.complementOf(EnumSet.of(PaymentProviderEventStatus.IGNORED)));
    }

    long countByReceivedAtUtcBetween(Instant from, Instant to);

    long countByStatus(com.hotel.backend.constant.PaymentProviderEventStatus status);

    long countByStatusAndTransferTypeIgnoreCase(
            com.hotel.backend.constant.PaymentProviderEventStatus status,
            String transferType);

    @Query("""
        SELECT MIN(COALESCE(event.providerOccurredAtUtc, event.receivedAtUtc))
        FROM PaymentProviderEvent event
        WHERE event.provider = :provider
          AND event.status = :status
          AND event.nextRetryAtUtc <= :now
    """)
    Optional<Instant> findEarliestDueRetryOccurredAt(
            @Param("provider") PaymentProvider provider,
            @Param("status") com.hotel.backend.constant.PaymentProviderEventStatus status,
            @Param("now") Instant now);

    @Query("""
        SELECT COUNT(event)
        FROM PaymentProviderEvent event
        WHERE event.status IN :statuses
          AND COALESCE(event.providerOccurredAtUtc, event.receivedAtUtc) >= :from
          AND COALESCE(event.providerOccurredAtUtc, event.receivedAtUtc) < :to
    """)
    long countUnresolvedInRange(
            @Param("statuses") Collection<com.hotel.backend.constant.PaymentProviderEventStatus> statuses,
            @Param("from") Instant from,
            @Param("to") Instant to);
}
