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

public interface PaymentProviderEventRepository extends JpaRepository<PaymentProviderEvent, String>, RefundDebitQueries {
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

    default boolean blocksPayout(PaymentRefund refund) {
        if (!refund.cancellationAllocation() || refund.requiresCashClaim())
            return hasOutgoingRefundEvidence(refund.getRefundCode());
        return hasDisputedRefund(refund.getRefundCode()) || !cancellationDebits(refund.getRefundCode()).isEmpty()
                || !pendingReturns(refund.getRefundCode()).isEmpty();
    }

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
