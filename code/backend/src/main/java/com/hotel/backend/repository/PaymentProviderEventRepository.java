package com.hotel.backend.repository;

import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.PaymentProviderEventStatus;
import com.hotel.backend.entity.PaymentProviderEvent;
import org.springframework.data.jpa.repository.JpaRepository;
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
