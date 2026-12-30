package com.hotel.backend.repository;

import com.hotel.backend.entity.ReservationAuditLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.time.Instant;
import java.util.Collection;
import com.hotel.backend.constant.AuditRiskLevel;

public interface ReservationAuditLogRepository extends JpaRepository<ReservationAuditLog, Long>,
        JpaSpecificationExecutor<ReservationAuditLog> {
    List<ReservationAuditLog> findByReservationIdOrderByOccurredAtUtcDescIdDesc(Long reservationId);

    /** Compatibility query retained for existing operational tests/clients. */
    List<ReservationAuditLog> findByReservationIdOrderByCreatedAtDesc(Long reservationId);

    boolean existsByDedupKey(String dedupKey);
    java.util.Optional<ReservationAuditLog> findByDedupKey(String dedupKey);
    boolean existsByReservationIdAndIdGreaterThanAndActionIn(Long reservationId, Long id,
            Collection<com.hotel.backend.constant.ReservationAuditAction> actions);

    @Query("""
            select count(a) > 0 from ReservationAuditLog a
            where a.actorUserId = :userId and a.actorRole = 'STAFF'
              and ((a.targetType = 'PAYMENT_REFUND' and a.targetId = :refundId)
                or (a.targetType = 'RESERVATION' and a.reservationId = :bookingId and a.action in :actions))
            """)
    boolean handledRefundOrBooking(@Param("userId") long userId, @Param("refundId") String refundId,
            @Param("bookingId") Long bookingId,
            @Param("actions") Collection<com.hotel.backend.constant.ReservationAuditAction> actions);

    long countByRiskLevelInAndOccurredAtUtcAfter(
            Collection<AuditRiskLevel> riskLevels,
            Instant occurredAfter);

    @Query("""
        SELECT DISTINCT a.actorName
        FROM ReservationAuditLog a
        WHERE a.actorName IS NOT NULL
        ORDER BY a.actorName
    """)
    List<String> findActorNames(org.springframework.data.domain.Pageable pageable);

    @Query("""
        SELECT DISTINCT a.actorName
        FROM ReservationAuditLog a
        WHERE a.actorName IS NOT NULL
          AND lower(a.actorName) LIKE lower(concat('%', :query, '%'))
        ORDER BY a.actorName
    """)
    List<String> searchActorNames(@Param("query") String query,
                                  org.springframework.data.domain.Pageable pageable);
}
