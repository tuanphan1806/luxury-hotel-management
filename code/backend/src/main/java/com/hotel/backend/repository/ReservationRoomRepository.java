package com.hotel.backend.repository;

import com.hotel.backend.constant.AssignStatus;
import com.hotel.backend.entity.ReservationRoom;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ReservationRoomRepository extends JpaRepository<ReservationRoom, Long> {

    @Query("""
        SELECT rr FROM ReservationRoom rr
        JOIN FETCH rr.reservationRoomType rrt
        JOIN FETCH rrt.reservation
        JOIN FETCH rrt.roomType
        LEFT JOIN FETCH rr.room
        WHERE rr.id = :id
    """)
    Optional<ReservationRoom> findByIdWithStayDetails(@Param("id") Long id);

    List<ReservationRoom> findByReservationRoomTypeId(Long reservationRoomTypeId);

    List<ReservationRoom> findByStatus(AssignStatus status);

    // Lấy tất cả ReservationRoom của 1 reservation (qua reservationRoomType)
    @Query("""
        SELECT rr FROM ReservationRoom rr
        JOIN rr.reservationRoomType rrt
        WHERE rrt.reservation.id = :reservationId
    """)
    List<ReservationRoom> findAllByReservationId(@Param("reservationId") Long reservationId);

    boolean existsByRoomIdAndReservationRoomTypeReservationId(Long roomId, Long reservationId);

    // Kiểm tra phòng cụ thể đã được assign cho reservation room chưa
    boolean existsByRoomIdAndStatus(Long roomId, AssignStatus status);
    boolean existsByRoomIdAndStatusIn(Long roomId, List<AssignStatus> statuses);
    boolean existsByRoomId(Long roomId);

    // A checked-in stay can have no secondary departure row. Lock the owning
    // row first so Hibernate never tries to lock a missing departure record.
    @Query(value = """
        SELECT id FROM reservation_rooms
        WHERE room_id = :roomId AND status = :status
        ORDER BY id LIMIT 1 FOR UPDATE
        """, nativeQuery = true)
    Optional<Long> lockFirstStayId(@Param("roomId") Long roomId, @Param("status") String status);

    default Optional<ReservationRoom> findFirstByRoomIdAndStatus(Long roomId, AssignStatus status) {
        return lockFirstStayId(roomId, status.name()).flatMap(this::findById);
    }

    @Query("""
        SELECT rrt.reservation.id
        FROM ReservationRoom rr
        JOIN rr.reservationRoomType rrt
        WHERE rr.room.id = :roomId
          AND rr.status = com.hotel.backend.constant.AssignStatus.CHECKED_IN
          AND rrt.reservation.status = com.hotel.backend.constant.ReservationStatus.CHECKED_IN
    """)
    Optional<Long> findActiveReservationIdByRoomId(@Param("roomId") Long roomId);

    @Query("""
        SELECT CASE WHEN COUNT(rr) > 0 THEN true ELSE false END
        FROM ReservationRoom rr
        JOIN rr.reservationRoomType rrt
        JOIN rrt.reservation r
        WHERE rr.room.id = :roomId
          AND r.id <> :reservationId
          AND rr.status IN :blockingStatuses
          AND r.status NOT IN (
              com.hotel.backend.constant.ReservationStatus.CANCELLED,
              com.hotel.backend.constant.ReservationStatus.CHECKED_OUT
          )
          AND r.checkIn < :checkOut
          AND COALESCE(r.inventoryProtectedUntil, r.checkOut) > :checkIn
    """)
    boolean existsOverlappingRoomAssignment(
            @Param("roomId") Long roomId,
            @Param("reservationId") Long reservationId,
            @Param("checkIn") java.time.LocalDateTime checkIn,
            @Param("checkOut") java.time.LocalDateTime checkOut,
            @Param("blockingStatuses") List<AssignStatus> blockingStatuses);
}
