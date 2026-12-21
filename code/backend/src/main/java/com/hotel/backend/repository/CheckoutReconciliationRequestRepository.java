package com.hotel.backend.repository;

import com.hotel.backend.constant.CheckoutReconciliationRequestStatus;
import com.hotel.backend.entity.CheckoutReconciliationRequest;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.List;
import java.time.Instant;

public interface CheckoutReconciliationRequestRepository
        extends JpaRepository<CheckoutReconciliationRequest, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM CheckoutReconciliationRequest r JOIN FETCH r.reservation WHERE r.id = :id")
    Optional<CheckoutReconciliationRequest> findByIdForUpdate(@Param("id") Long id);

    // Do not preload managed requests before locking. PostgreSQL must check PENDING
    // in the locking statement, even after another refresh has just committed.
    @Query("""
            SELECT r.reservation.id FROM CheckoutReconciliationRequest r
            WHERE r.status = com.hotel.backend.constant.CheckoutReconciliationRequestStatus.PENDING
            ORDER BY r.createdAtUtc, r.id
            """)
    List<Long> findPendingReservationIds(Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT r
            FROM CheckoutReconciliationRequest r
            WHERE r.reservation.id = :reservationId
              AND r.status = com.hotel.backend.constant.CheckoutReconciliationRequestStatus.PENDING
            ORDER BY r.createdAtUtc ASC, r.id ASC
            """)
    List<CheckoutReconciliationRequest> findPendingByReservationIdForUpdate(
            @Param("reservationId") Long reservationId);

    Page<CheckoutReconciliationRequest> findByStatusOrderByCreatedAtUtcAsc(
            CheckoutReconciliationRequestStatus status,
            Pageable pageable);

    boolean existsByReservationIdAndStatus(
            Long reservationId,
            CheckoutReconciliationRequestStatus status);

    long countByStatus(CheckoutReconciliationRequestStatus status);

    long countByStatusAndCreatedAtUtcBefore(
            CheckoutReconciliationRequestStatus status,
            Instant cutoff);

    Optional<CheckoutReconciliationRequest> findByIdempotencyKeyAndActorScope(
            String idempotencyKey,
            String actorScope);
}
