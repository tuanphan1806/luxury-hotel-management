package com.hotel.backend.dto.response;

import com.hotel.backend.constant.CleaningStatus;
import com.hotel.backend.constant.RoomStatus;
import com.hotel.backend.entity.Room;
import lombok.*;

import java.time.LocalDateTime;
import java.time.LocalDate;
import java.util.List;

@Getter @Setter
@NoArgsConstructor @AllArgsConstructor
@Builder
public class RoomResponse {

    private Long id;
    private Long version;
    private String roomName;
    private Integer floor;
    private RoomStatus status;
    private boolean sellable;
    private LocalDateTime decommissionedAt;
    private CleaningStatus cleaningStatus;
    private String description;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    // RoomType info (flatten, không nest cả object)
    private Long roomTypeId;
    private String roomTypeName;
    private String roomTypeNameEn;
    private Integer maxGuestsPerRoom;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String capacityWarning;
    private String maintenanceReason;
    private LocalDate maintenanceExpectedCompletedDate;
    @Builder.Default
    private List<MaintenanceHistoryItem> maintenanceHistory = List.of();

    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class MaintenanceHistoryItem {
        private LocalDateTime date;
        private String action;
        private String note;
    }

    // Static mapper
    public static RoomResponse from(Room room) {
        RoomResponse response = summary(room);
        response.setMaintenanceHistory(room.getMaintenanceHistory().stream()
                .map(log -> MaintenanceHistoryItem.builder()
                        .date(log.getCreatedAt())
                        .action(log.getAction())
                        .note(log.getNote())
                        .build())
                .toList());
        return response;
    }

    /** Lightweight list mapper; maintenance history is loaded on demand. */
    public static RoomResponse summary(Room room) {
        RoomResponseBuilder builder = RoomResponse.builder()
                .id(room.getId())
                .version(room.getVersion())
                .roomName(room.getRoomName())
                .floor(room.getFloor())
                .status(room.getStatus())
                .sellable(room.isInService())
                .decommissionedAt(room.getDecommissionedAt())
                .cleaningStatus(room.getCleaningStatus())
                .description(room.getDescription())
                .createdAt(room.getCreatedAt())
                .updatedAt(room.getUpdatedAt());

        builder.maintenanceReason(room.getMaintenanceReason())
                .maintenanceExpectedCompletedDate(room.getMaintenanceExpectedCompletedDate())
                .maintenanceHistory(List.of());

        if (room.getRoomType() != null) {
            builder.roomTypeId(room.getRoomType().getId())
                   .roomTypeName(room.getRoomType().getTypeName())
                   .roomTypeNameEn(room.getRoomType().getTypeNameEn())
                   .maxGuestsPerRoom(room.getRoomType().getMaxGuests() != null
                           ? Math.max(1, room.getRoomType().getMaxGuests())
                           : 2);
        }

        return builder.build();
    }
}
