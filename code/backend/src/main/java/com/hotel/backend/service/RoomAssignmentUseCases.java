package com.hotel.backend.service;

import com.hotel.backend.constant.CleaningStatus;
import com.hotel.backend.constant.RoomStatus;
import com.hotel.backend.dto.request.CleanDirtyRoomsRequest;
import com.hotel.backend.dto.response.RoomResponse;

import java.util.List;

public interface RoomAssignmentUseCases {

    List<RoomResponse> getAvailableRoomsForReservation(Long reservationId, Long roomTypeId);

    default RoomResponse updateStatus(Long id, RoomStatus status) {
        return updateStatus(id, status, null);
    }

    RoomResponse updateStatus(Long id, RoomStatus status, Long expectedVersion);

    default RoomResponse updateCleaningStatus(Long id, CleaningStatus cleaningStatus) {
        return updateCleaningStatus(id, cleaningStatus, null);
    }

    RoomResponse updateCleaningStatus(Long id, CleaningStatus cleaningStatus, Long expectedVersion);

    int cleanDirtyRooms(CleanDirtyRoomsRequest request);

    default RoomResponse transferCheckedInRoom(Long sourceRoomId, Long targetRoomId) {
        return transferCheckedInRoom(sourceRoomId, targetRoomId, null, null);
    }

    RoomResponse transferCheckedInRoom(Long sourceRoomId, Long targetRoomId, Long expectedVersion, Long targetVersion);

    Long getActiveReservationId(Long roomId);
}
