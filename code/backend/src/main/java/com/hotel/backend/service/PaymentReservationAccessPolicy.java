package com.hotel.backend.service;

import com.hotel.backend.constant.PaymentPurpose;
import com.hotel.backend.constant.UserType;
import com.hotel.backend.entity.Reservation;
import com.hotel.backend.entity.User;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class PaymentReservationAccessPolicy {

    public void ensureCanAccessReservation(User currentUser, Reservation reservation) {
        ensureCanAccessReservation(currentUser, reservation, null);
    }

    public void ensureCanAccessReservation(
            User currentUser,
            Reservation reservation,
            String guestToken) {
        if (currentUser == null) {
            if (hasText(guestToken) && guestToken.equals(reservation.getGuestToken())) {
                return;
            }
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Bạn cần đăng nhập hoặc cung cấp mã khách hợp lệ để thực hiện thao tác này");
        }
        if (List.of(UserType.ADMIN, UserType.STAFF).contains(currentUser.getType())) {
            return;
        }
        if (reservation.getCustomerProfile() == null
                || reservation.getCustomerProfile().getLinkedUser() == null
                || !reservation.getCustomerProfile().getLinkedUser().getId().equals(currentUser.getId())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Bạn không có quyền thao tác với đặt phòng này");
        }
    }

    public void ensureCanAbandon(User actor, Reservation reservation, PaymentPurpose purpose, String guestToken) {
        if (actor != null && (actor.getType() == UserType.ADMIN || actor.getType() == UserType.STAFF)) return;
        if (purpose == PaymentPurpose.DEPOSIT) {
            var profile = reservation.getCustomerProfile();
            var owner = profile == null ? null : profile.getLinkedUser();
            if (actor == null && owner == null && hasText(guestToken)
                    && guestToken.equals(reservation.getGuestToken())) return;
            if (actor != null && actor.getType() == UserType.CUSTOMER && owner != null
                    && owner.getId().equals(actor.getId())) return;
        }
        throw new AppException(ErrorCode.RESERVATION_NOT_OWNER, "Bạn không có quyền hủy phiên thanh toán này.");
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
