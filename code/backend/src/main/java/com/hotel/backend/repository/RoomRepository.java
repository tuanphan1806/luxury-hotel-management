package com.hotel.backend.repository;

import com.hotel.backend.constant.RoomStatus;
import com.hotel.backend.constant.CleaningStatus;
import com.hotel.backend.entity.Room;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import java.util.List;
import java.util.Optional;

@Repository
public interface RoomRepository extends JpaRepository<Room, Long> {

       @Override
       @EntityGraph(attributePaths = "roomType")
       List<Room> findAll();

       @Override
       @EntityGraph(attributePaths = "roomType")
       Page<Room> findAll(Pageable pageable);

       @EntityGraph(attributePaths = {"roomType", "maintenanceHistory"})
       @Query("SELECT DISTINCT r FROM Room r WHERE r.id = :id")
       Optional<Room> findDetailById(@Param("id") Long id);

       boolean existsByRoomName(String roomName);       
       Optional<Room> findByRoomName(String roomName);
       List<Room> findByStatus(RoomStatus status);      
       interface BoardCounts {
              long getTotal();
              long getSuspended();
              long getReady();
              long getDirty();
              long getCleaning();
              long getOccupied();
              long getMaintenance();
       }

       // All counters must see the same snapshot, even during a change of sale status.
       @Query("""
              SELECT count(r) AS total,
                count(case when r.sellable = false or r.decommissionedAt is not null then 1 end) AS suspended,
                count(case when r.sellable = true and r.decommissionedAt is null
                  and r.status = 'AVAILABLE' and r.cleaningStatus = 'CLEAN' then 1 end) AS ready,
                count(case when r.sellable = true and r.decommissionedAt is null
                  and r.status = 'AVAILABLE' and (r.cleaningStatus is null or r.cleaningStatus = 'DIRTY') then 1 end) AS dirty,
                count(case when r.sellable = true and r.decommissionedAt is null
                  and r.status = 'AVAILABLE' and r.cleaningStatus = 'IN_PROGRESS' then 1 end) AS cleaning,
                count(case when r.sellable = true and r.decommissionedAt is null
                  and r.status = 'CHECKED_IN' then 1 end) AS occupied,
                count(case when r.sellable = true and r.decommissionedAt is null
                  and r.status = 'MAINTENANCE' then 1 end) AS maintenance
              FROM Room r
              """)
       BoardCounts boardCounts();

       long countByCleaningStatus(CleaningStatus cleaningStatus);
       List<Room> findByRoomTypeId(Long roomTypeId);    
       long countByRoomTypeId(Long roomTypeId);

       // Scalar projection only. Loading Room here would pin a stale @Version
       // while another desk holds the room type lock.
       interface AssignmentKey {
              Long getRoomId();
              Long getTypeId();
       }

       @Query("SELECT r.id AS roomId, r.roomType.id AS typeId FROM Room r WHERE r.id IN :ids")
       List<AssignmentKey> findAssignmentKeys(@Param("ids") java.util.Set<Long> ids);

       @Lock(LockModeType.PESSIMISTIC_WRITE)
       @Query("SELECT r FROM Room r WHERE r.id = :id")
       Optional<Room> findByIdForUpdate(@Param("id") Long id);

       @Lock(LockModeType.PESSIMISTIC_WRITE)
       @Query("""
              SELECT r FROM Room r
              WHERE r.sellable = true AND r.decommissionedAt IS NULL
                AND r.cleaningStatus = 'DIRTY'
              ORDER BY r.id
              """)
       List<Room> findDirtyRoomsForUpdate();

       @Query("SELECT r FROM Room r JOIN FETCH r.roomType rt WHERE " +
              "(:keyword IS NULL OR LOWER(r.roomName) LIKE CONCAT('%', LOWER(CAST(:keyword AS string)), '%') " +
              " OR LOWER(rt.typeName) LIKE CONCAT('%', LOWER(CAST(:keyword AS string)), '%'))"+
              "AND (:status IS NULL OR r.status = :status) " +
              "AND (:cleaningStatus IS NULL OR r.cleaningStatus = :cleaningStatus)")
       List<Room> search(@Param("keyword") String keyword,
                         @Param("status") RoomStatus status,
                         @Param("cleaningStatus") CleaningStatus cleaningStatus);   


       @Query(value = "SELECT r FROM Room r JOIN FETCH r.roomType rt WHERE LOWER(r.roomName) LIKE :keyword OR LOWER(rt.typeName) LIKE :keyword OR LOWER(r.status) LIKE :keyword or LOWER(r.cleaningStatus) LIKE :keyword",
              countQuery = "SELECT COUNT(r) FROM Room r JOIN r.roomType rt WHERE LOWER(r.roomName) LIKE :keyword OR LOWER(rt.typeName) LIKE :keyword OR LOWER(r.status) LIKE :keyword or LOWER(r.cleaningStatus) LIKE :keyword")
       Page<Room> searchByKeyword(@Param("keyword") String keyword, Pageable pageable);

       @Query("""
              SELECT r FROM Room r
              JOIN FETCH r.roomType roomType
              WHERE r.roomType.id = :roomTypeId
                AND r.status = com.hotel.backend.constant.RoomStatus.AVAILABLE
                AND r.cleaningStatus = com.hotel.backend.constant.CleaningStatus.CLEAN
                AND r.sellable = true
                AND r.decommissionedAt IS NULL
                AND NOT EXISTS (
                    SELECT 1 FROM ReservationRoom rr
                    JOIN rr.reservationRoomType rrt
                    JOIN rrt.reservation res
                    WHERE rr.room.id = r.id
                      AND res.id <> :reservationId
                      AND rr.status IN (
                          com.hotel.backend.constant.AssignStatus.ASSIGNED,
                          com.hotel.backend.constant.AssignStatus.CHECKED_IN
                      )
                      AND res.status NOT IN (
                          com.hotel.backend.constant.ReservationStatus.CANCELLED,
                          com.hotel.backend.constant.ReservationStatus.CHECKED_OUT
                      )
                      AND res.checkIn < :checkOut
                      AND COALESCE(res.inventoryProtectedUntil, res.checkOut) > :checkIn
                )
              ORDER BY r.floor ASC, r.roomName ASC
              """)
       List<Room> findAvailableRoomsForReservationRoomType(
              @Param("reservationId") Long reservationId,
              @Param("roomTypeId") Long roomTypeId,
              @Param("checkIn") java.time.LocalDateTime checkIn,
              @Param("checkOut") java.time.LocalDateTime checkOut);
       
}
