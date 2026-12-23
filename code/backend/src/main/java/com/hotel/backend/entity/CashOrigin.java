package com.hotel.backend.entity;

import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import java.util.UUID;

/** Identity at collection, independent of who later occupies the room. */
public record CashOrigin(String key, String name, Long slotId, long operatorId, long shiftId, String scope) {
    public static CashOrigin confirmed(Guest guest, String external, long operatorId, long shiftId) {
        boolean visitor = external != null && !external.isBlank();
        if ((guest != null) == visitor || operatorId <= 0 || shiftId < 0)
            throw new AppException(ErrorCode.INVALID_REQUEST, "Hãy xác nhận một người thực nộp tiền mặt.");
        String name = (visitor ? external : guest.getFullName()).strip();
        if (name.length() < 2 || name.length() > 100 || name.chars().anyMatch(Character::isISOControl))
            throw new AppException(ErrorCode.INVALID_REQUEST, "Kiểm tra họ tên người nộp.");
        if (!visitor && (guest.getId() == null || guest.getReservationRoom().getId() == null))
            throw new AppException(ErrorCode.INVALID_REQUEST, "Chưa lưu được người nộp.");
        return new CashOrigin(visitor ? "external-" + UUID.randomUUID() : "guest-" + guest.getId(),
                name, visitor ? null : guest.getReservationRoom().getId(), operatorId, shiftId, "GROUP");
    }
}
