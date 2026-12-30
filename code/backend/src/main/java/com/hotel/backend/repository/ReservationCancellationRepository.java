package com.hotel.backend.repository;

import com.hotel.backend.entity.ReservationCancellation;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface ReservationCancellationRepository extends JpaRepository<ReservationCancellation, Long> {
    @org.springframework.data.jpa.repository.Query("select distinct d.reservationId from ReservationCancellation d")
    java.util.List<Long> reservationIds();
    Optional<ReservationCancellation> findFirstByReservationIdOrderByIdDesc(Long reservationId);
}
