package com.hotel.backend.controller;

import com.hotel.backend.constant.CleaningStatus;
import com.hotel.backend.constant.RoomStatus;
import com.hotel.backend.dto.request.CleanDirtyRoomsRequest;
import com.hotel.backend.dto.request.RoomSaleRequest;
import com.hotel.backend.dto.request.TransferRoomRequest;
import com.hotel.backend.dto.response.RoomResponse;
import com.hotel.backend.entity.User;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.service.IdempotencyService;
import com.hotel.backend.service.RoomAssignmentUseCases;
import com.hotel.backend.service.RoomCatalogUseCases;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.RequestHeader;
import java.util.function.Supplier;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/rooms")
@RequiredArgsConstructor
public class RoomAssignmentController {

    private final RoomAssignmentUseCases roomAssignment;
    private final RoomCatalogUseCases roomCatalog;
    private final IdempotencyService idempotency;

    private record RoomChange(Long id, Object value, Long expectedVersion, Long targetVersion) {}

    private ResponseEntity<RoomResponse> change(User user, String key, String operation, RoomChange command,
                                                Supplier<RoomResponse> action) {
        boolean transfer = "ROOM_TRANSFER".equals(operation);
        if (key == null || key.isBlank() || command.expectedVersion() == null
                || (transfer && command.targetVersion() == null)) {
            // Preserve 404 for missing rooms. A fresh read cannot stand in for
            // the versions the operator actually saw before confirming.
            roomCatalog.getById(command.id());
            throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE,
                    "Thiếu phiên bản phòng hoặc mã yêu cầu. Hãy tải lại trang và kiểm tra phòng trước khi tiếp tục.");
        }
        return ResponseEntity.ok(idempotency.execute(key, operation, idempotency.actorScope(user, null),
                command, "ROOM", action, room -> room.getId().toString(), id -> {
                    RoomResponse live = roomCatalog.getById(Long.valueOf(id));
                    if (command.value() instanceof RoomSaleRequest sale
                            && live.isSellable() != sale.sellable()) {
                        throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE,
                                "Trạng thái kinh doanh của phòng đã thay đổi. Hãy kiểm tra lại sơ đồ phòng.");
                    }
                    // A transfer always changes the target from AVAILABLE to CHECKED_IN.
                    // The same room could now be empty or occupied by a different stay.
                    if (transfer && (live.getStatus() != RoomStatus.CHECKED_IN
                            || live.getVersion() == null || live.getVersion() != command.targetVersion() + 1)) {
                        throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE,
                                "Phòng đã thay đổi sau khi chuyển. Hãy kiểm tra lại danh sách phòng.");
                    }
                    return live;
                }));
    }

    @Operation(summary = "Get available Rooms for reservation", description = "API retrieve available rooms for a reservation")
    @GetMapping("/available-for-reservation")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    public ResponseEntity<List<RoomResponse>> getAvailableRoomsForReservation(
            @RequestParam Long reservationId,
            @RequestParam(required = false) Long roomTypeId) {
        return ResponseEntity.ok(roomAssignment.getAvailableRoomsForReservation(reservationId, roomTypeId));
    }

    @Operation(summary = "Suspend or restore sales of a physical room without removing its history")
    @PatchMapping("/{id}/sellable")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<RoomResponse> setSellable(
            @PathVariable Long id,
            @Valid @RequestBody RoomSaleRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @AuthenticationPrincipal User user,
            @RequestParam(required = false) Long expectedVersion) {
        return change(user, key, "ROOM_SELLABLE",
                new RoomChange(id, request, expectedVersion, null),
                () -> roomCatalog.setSellable(id, request, expectedVersion));
    }

    @Operation(summary = "Update Room status", description = "API update room status by id")
    @PatchMapping("/{id}/status")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    public ResponseEntity<RoomResponse> updateStatus(
            @PathVariable Long id,
            @RequestParam RoomStatus status,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @AuthenticationPrincipal User user,
            @RequestParam(required = false) Long expectedVersion) {
        return change(user, key, "ROOM_STATUS",
                new RoomChange(id, status, expectedVersion, null),
                () -> roomAssignment.updateStatus(id, status, expectedVersion));
    }

    @Operation(summary = "Update Room cleaning status", description = "API update room cleaning status by id")
    @PatchMapping("/{id}/cleaning-status")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    public ResponseEntity<RoomResponse> updateCleaningStatus(
            @PathVariable Long id,
            @RequestParam CleaningStatus cleaningStatus,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @AuthenticationPrincipal User user,
            @RequestParam(required = false) Long expectedVersion) {
        return change(user, key, "ROOM_CLEANING",
                new RoomChange(id, cleaningStatus, expectedVersion, null),
                () -> roomAssignment.updateCleaningStatus(id, cleaningStatus, expectedVersion));
    }

    @Operation(summary = "Mark all confirmed dirty rooms on the floor plan clean")
    @PatchMapping("/cleaning-status/clean-all")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    public Map<String, Integer> cleanDirtyRooms(
            @Valid @RequestBody CleanDirtyRoomsRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @AuthenticationPrincipal User user) {
        int count = idempotency.executeSnapshot(key, "ROOM_CLEAN_ALL", idempotency.actorScope(user, null),
                request, "ROOM", "FLOOR_PLAN", () -> roomAssignment.cleanDirtyRooms(request), Integer.class);
        return Map.of("updatedCount", count);
    }

    @Operation(summary = "Transfer checked-in room", description = "Move the active stay and its guests to another available clean room")
    @PatchMapping("/{sourceRoomId}/transfer")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    public ResponseEntity<RoomResponse> transferCheckedInRoom(
            @PathVariable Long sourceRoomId,
            @Valid @RequestBody TransferRoomRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @AuthenticationPrincipal User user,
            @RequestParam(required = false) Long expectedVersion,
            @RequestParam(required = false) Long targetVersion) {
        return change(user, key, "ROOM_TRANSFER",
                new RoomChange(sourceRoomId, request.getTargetRoomId(), expectedVersion, targetVersion),
                () -> roomAssignment.transferCheckedInRoom(sourceRoomId, request.getTargetRoomId(), expectedVersion, targetVersion));
    }

    @Operation(summary = "Get active reservation by room", description = "Resolve the checked-in reservation currently occupying a room")
    @GetMapping("/{roomId}/active-reservation")
    @PreAuthorize("hasAnyRole('ADMIN', 'STAFF')")
    public ResponseEntity<Map<String, Long>> getActiveReservation(@PathVariable Long roomId) {
        return ResponseEntity.ok(
                Map.of("reservationId", roomAssignment.getActiveReservationId(roomId)));
    }
}
