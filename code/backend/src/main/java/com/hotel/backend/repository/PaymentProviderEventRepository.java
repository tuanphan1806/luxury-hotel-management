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

public interface PaymentProviderEventRepository extends JpaRepository<PaymentProviderEvent, String> {
    // A conflict can arrive after posting. Keep the original lifecycle state
    // while counting the same event exactly once in the queue and monitoring.
    String NEEDS_REVIEW = """
            (e.status = com.hotel.backend.constant.PaymentProviderEventStatus.REVIEW_REQUIRED
                or e.disputedRefundCodes is not empty)
            """;

    // Search only identifiers visible to reviewers, never webhook payloads or account numbers.
    @Query("""
            select e from PaymentProviderEvent e left join e.paymentTransaction tx
            where e.provider = :provider and
            """ + NEEDS_REVIEW + """
              and (:term = '' or locate(lower(:term), lower(e.id)) > 0
                or locate(lower(:term), lower(e.providerEventId)) > 0
                or locate(lower(:term), lower(e.providerReference)) > 0
                or locate(lower(:term), lower(e.bankReferenceCode)) > 0
                or locate(lower(:term), lower(e.paymentCode)) > 0
                or exists (select c from e.disputedRefundCodes c where locate(lower(:term), lower(c)) > 0)
                or locate(lower(:term), lower(tx.id)) > 0)
            order by e.createdAt, e.id
            """)
    Page<PaymentProviderEvent> reviewPage(@Param("provider") PaymentProvider provider,
            @Param("term") String term, Pageable page);

    @Query("""
            select e from PaymentProviderEvent e where e.provider = :provider and
            """ + NEEDS_REVIEW + " order by e.createdAt, e.id")
    List<PaymentProviderEvent> reviewQueue(@Param("provider") PaymentProvider provider);

    @Query("select count(e)>0 from PaymentProviderEvent e where :code member of e.disputedRefundCodes")
    boolean hasDisputedRefund(@Param("code") String code);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT event FROM PaymentProviderEvent event WHERE event.id = :id")
    Optional<PaymentProviderEvent> findByIdForUpdate(@Param("id") String id);

    // A corrected webhook can identify both an ID owner and a separate reference-only
    // notice. Use the same lock order as the refund review before changing either row.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        select e from PaymentProviderEvent e
        where e.provider = :provider
          and (e.id = :id or e.providerEventId = :eventId or e.providerReference = :reference
               or e.providerReference = :directionless)
        order by e.id
        """)
    List<PaymentProviderEvent> lockCorrectionCandidates(@Param("provider") PaymentProvider provider,
            @Param("id") String id, @Param("eventId") String eventId, @Param("reference") String reference,
            @Param("directionless") String directionless);

    // PostgreSQL must skip a live handler's row lock, even after its lease deadline.
    // Keep the prepared result stable when a newer instance adds receipt columns.
    @Query(value = """
            SELECT id, version, provider, provider_event_id, provider_reference, bank_reference_code,
                   provider_txn_id, merchant_account_id, dedup_key, payment_transaction_id, status,
                   payload_hash, verified_receipt_hash, compact_payload_hash, mixed_refund_hash,
                   supplement_amount, supplement_reference, supplement_time, supplement_direction,
                   supplement_attempt, transfer_type, account_number_masked, amount, payment_code,
                   refund_attempt, provider_occurred_at, provider_occurred_at_utc, received_at_utc,
                   processing_attempts, next_retry_at_utc, last_attempt_at_utc, processed_at_utc,
                   last_error, reviewed_by, reviewed_at_utc, review_note, message, created_at, updated_at
            FROM payment_provider_events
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

    // The RF in an attempt can disagree with a legacy payment_code. It is a
    // reason to hold both explicit references, never a way to settle either.
    String OUTGOING_FOR_CODE = """
            (:code member of e.disputedRefundCodes or ((lower(e.transferType) = 'out' or
              (e.lastError in ('SEPAY_INVALID_WEBHOOK','SEPAY_RECEIPT_CONFLICT')
                  and coalesce(lower(e.transferType), '') not in ('in','out')))
             and
             (e.paymentCode = :code or locate(concat(:code, ' TK'), e.refundAttempt) = 1)))
            """;

    // Older desk clients could dismiss an incomplete debit and clear lastError.
    // Keep its exact RF on hold even before a corrected webhook arrives. A notice
    // closed through the cancellation decision retains its reason and is excluded.
    String ACTIVE_DEBIT = """
            (e.disputedRefundCodes is not empty or e.status <> com.hotel.backend.constant.PaymentProviderEventStatus.IGNORED or
             (e.lastError is null and e.reviewedAtUtc is not null and e.compactPayloadHash is not null
              and e.verifiedReceiptHash is null and e.paymentTransaction is null and
              (e.providerTxnId is null or trim(e.providerTxnId) = '' or e.amount is null
               or e.providerOccurredAtUtc is null or e.providerOccurredAtUtc > e.receivedAtUtc)))
            """;

    @Query("select count(e) > 0 from PaymentProviderEvent e where " + OUTGOING_FOR_CODE
            + " and e.status in :statuses")
    boolean hasDebitEvidence(@Param("code") String code,
            @Param("statuses") Collection<PaymentProviderEventStatus> statuses);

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
        select e from PaymentProviderEvent e where e.disputedRefundCodes is empty
        and e.refundAttempt like concat(:code, ' TK%')
        and e.paymentCode is null and lower(e.transferType) = 'in'
        and e.status <> com.hotel.backend.constant.PaymentProviderEventStatus.PROCESSED
        and (e.lastError is null or e.lastError <> 'SEPAY_SUPERSEDED_PARTIAL')
        """)
    List<PaymentProviderEvent> pendingReturns(@Param("code") String code);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from PaymentProviderEvent e where " + OUTGOING_FOR_CODE + """
        or (e.refundAttempt like concat(:code, ' TK%') and lower(e.transferType) = 'in')
        order by e.id
        """)
    List<PaymentProviderEvent> lockMovements(@Param("code") String code);

    // A general review dismissal is not a reversal. Only a documented correction
    // of the observed posting may release an outgoing cancellation debit.
    @Query("select e from PaymentProviderEvent e where " + OUTGOING_FOR_CODE + " and (" + ACTIVE_DEBIT + """
        or exists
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
        return hasDisputedRefund(refund.getRefundCode()) || !cancellationDebits(refund.getRefundCode()).isEmpty()
                || !pendingReturns(refund.getRefundCode()).isEmpty();
    }

    String UNALLOCATED_DEBIT = """
            (exists (select j.id from FinancialJournalEntry j where j.providerEvent = e
                    and j.postingKind = com.hotel.backend.constant.FinancialPostingKind.PROVIDER_CASH_OBSERVED)
                and not exists (select closed.id from FinancialJournalEntry closed where closed.providerEvent = e
                    and closed.postingKind in (com.hotel.backend.constant.FinancialPostingKind.REVERSAL,
                                             com.hotel.backend.constant.FinancialPostingKind.REFUND_ALLOCATED,
                                             com.hotel.backend.constant.FinancialPostingKind.PAYMENT_ALLOCATED)))
            """;

    // Legacy split receipts may predate RF dispute markers. An actual bank debit still
    // needs allocation or a documented reversal. Exclude only the receipt being allocated.
    // An ID-less RF may veto a second payout when its merchant, bank reference and at
    // least one of time/amount agree and neither contradicts. This is never an allocation.
    @Query("select e from PaymentProviderEvent e where (" + OUTGOING_FOR_CODE + """
            or (lower(e.transferType) = 'out' and e.bankReferenceCode is not null
                and exists (select n.id from PaymentProviderEvent n where n.paymentCode = :code
                    and n.providerTxnId is null and n.id <> e.id
                    and n.lastError in ('SEPAY_INVALID_WEBHOOK','SEPAY_RECEIPT_CONFLICT')
                    and coalesce(lower(trim(n.transferType)), '') in ('out','') and n.provider = e.provider
                    and n.merchantAccountId = e.merchantAccountId
                    and upper(trim(n.bankReferenceCode)) = upper(trim(e.bankReferenceCode))
                    and trim(n.bankReferenceCode) <> ''
                    and ((n.amount = e.amount and (n.providerOccurredAtUtc is null
                             or n.providerOccurredAtUtc = e.providerOccurredAtUtc))
                        or (n.amount is null and n.providerOccurredAtUtc = e.providerOccurredAtUtc)))))
            and e.id <> :own and
            """ + UNALLOCATED_DEBIT)
    List<PaymentProviderEvent> unallocatedDebits(@Param("code") String code, @Param("own") String own);

    // A queue decision cannot authorize a second transfer.
    @Query("select count(e) > 0 from PaymentProviderEvent e where " + OUTGOING_FOR_CODE
            + " and (" + ACTIVE_DEBIT + " or " + UNALLOCATED_DEBIT + ")")
    boolean hasOutgoingRefundEvidence(@Param("code") String refundCode);

    long countByReceivedAtUtcBetween(Instant from, Instant to);

    long countByStatus(com.hotel.backend.constant.PaymentProviderEventStatus status);

    @Query("select count(e) from PaymentProviderEvent e where " + NEEDS_REVIEW +
            " and (:direction = '' or lower(e.transferType) = :direction)")
    long countNeedingReview(@Param("direction") String direction);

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
