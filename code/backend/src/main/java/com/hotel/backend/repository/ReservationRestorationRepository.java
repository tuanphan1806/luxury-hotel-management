package com.hotel.backend.repository;

import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.domain.Pageable;
import java.time.Instant;
import com.hotel.backend.entity.ReservationRestoration;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;
import java.util.List;

public interface ReservationRestorationRepository extends JpaRepository<ReservationRestoration, Long> {
    @Query("""
            select d.reservationId from ReservationRestoration r, ReservationCancellation d
            where d.id = r.cancellationId and r.status = :status and r.expiresAt <= :now order by r.expiresAt
            """)
    List<Long> dueBookingIds(ReservationRestoration.Status status, Instant now, Pageable page);
    Optional<ReservationRestoration> findFirstByCancellationIdOrderByIdDesc(Long cancellationId);
    @Query("""
            select d.reservationId from ReservationRestoration r, ReservationCancellation d
            where d.id = r.cancellationId and r.status = :status order by r.requestedAt
            """)
    List<Long> reservationIdsByStatus(@Param("status") ReservationRestoration.Status status);
}
