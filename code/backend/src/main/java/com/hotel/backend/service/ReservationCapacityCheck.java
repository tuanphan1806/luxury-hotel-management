package com.hotel.backend.service;

import com.hotel.backend.entity.Reservation;
import com.hotel.backend.entity.ReservationRoomType;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.repository.RoomTypeRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@Component
@RequiredArgsConstructor
class ReservationCapacityCheck {
    private final RoomTypeRepository types;
    private final RoomInventoryService inventory;

    void requireCapacity(Reservation booking, List<ReservationRoomType> items, LocalDateTime start,
                         LocalDateTime now, boolean acquire) {
        if (items.isEmpty()) throw invalid("Đơn thiếu thông tin hạng phòng.");
        var demand = new TreeMap<Long, Integer>();
        items.forEach(item -> demand.merge(item.getRoomType().getId(), item.getQuantity(), Integer::sum));
        var end = booking.getInventoryProtectedUntil();
        if (end == null || end.isBefore(booking.getCheckOut())) end = booking.getCheckOut();
        if (acquire) demand.keySet().forEach(id -> types.findByIdForUpdate(id).orElseThrow(() -> invalid("Thiếu hạng phòng")));
        Map<Long, LocalDateTime> ends = new TreeMap<>();
        for (Long id : demand.keySet()) ends.put(id, end);
        var occupied = inventory.demand(start, ends, booking.getId(), now);
        for (var item : demand.entrySet()) {
            var type = types.findById(item.getKey()).orElseThrow(() -> invalid("Thiếu hạng phòng"));
            long free = Boolean.TRUE.equals(type.getActive()) ? Math.max(0,
                    types.countAvailableRoomsByType(type.getId(), !start.isAfter(now))
                            - occupied.getOrDefault(type.getId(), RoomInventoryService.Demand.NONE).total()) : 0;
            if (free < item.getValue()) throw invalid("Không đủ phòng hạng " + type.getTypeName()
                    + ". Cần " + item.getValue() + " phòng, hiện còn " + free + " trong thời gian đặt.");
        }
    }

    private AppException invalid(String message) {
        return new AppException(ErrorCode.INVALID_REQUEST, message);
    }
}
