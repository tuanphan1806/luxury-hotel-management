package com.hotel.backend.service;

import com.hotel.backend.constant.AssignStatus;
import com.hotel.backend.constant.HoldStatus;
import com.hotel.backend.constant.ReservationAuditAction;
import com.hotel.backend.constant.ReservationStatus;
import com.hotel.backend.entity.Reservation;
import com.hotel.backend.entity.ReservationAuditLog;
import com.hotel.backend.entity.ReservationRoomType;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.List;

import static com.hotel.backend.constant.ReservationAuditAction.*;
import static com.hotel.backend.constant.ReservationStatus.*;

@Service
@RequiredArgsConstructor
public class ReservationAuditCorrectionService {
    public enum Operation { OPEN_CANCELLATION, UNDO_NO_SHOW, UNDO_CONFIRMATION, VIEW_ONLY }

    public record Result(long auditId, String actor, Instant time, String reason, String status) {}
    public record Preview(Operation operation, long reservationId, String reservationCode, ReservationStatus status,
                          long version, long netPaid, Long totalAccepted, int rooms, Long cancellationId, String blocker, Result result) {}

    private static final EnumSet<ReservationAuditAction> DEPENDENT_ACTIONS = EnumSet.of(
            CONFIRM, MARK_NO_SHOW, CANCEL, RESERVATION_CORRECTED, CHECK_IN, CHECK_OUT, PARTIAL_CHECK_OUT,
            RESERVATION_EXTENDED, PAYMENT_RECEIVED, PAYMENT_MARKED_PAID_MANUALLY, RECOVERED_ON_TIME_PAYMENT,
            RESERVATION_AUTO_CANCELLED, PAYMENT_SESSION_CREATED, ROOM_HOLD_RELEASED_MANUALLY, ROOM_HOLD_AUTO_EXPIRED,
            RESERVATION_SERVICE_ADDED, RESERVATION_SERVICE_CONFIRMED, RESERVATION_SERVICE_REPRICED,
            RESERVATION_SERVICE_FULFILLED, RESERVATION_SERVICE_CANCELLED, UPDATE_CHECKOUT_FEE,
            UPDATE_CHECKOUT_DISCOUNT, PRICE_OVERRIDDEN);
    private final ReservationAuditLogRepository logs;
    private final ReservationRepository bookings;
    private final ReservationCancellationRepository cancellations;
    private final ReservationRoomTypeRepository roomLines;
    private final ReservationInvoiceRepository invoices;
    private final PaymentTransactionRepository payments;
    private final PaymentRefundService ledger;
    private final ReservationCapacityCheck capacity;
    private final PricingV2LifecycleService arrival;
    private final ReservationAuditService audit;

    @Transactional(readOnly = true)
    public Preview preview(long auditId) {
        var source = source(auditId);
        var booking = bookings.findById(source.getReservationId())
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        return evaluate(source, booking, false);
    }

    @Transactional
    public Preview correct(long auditId, long expectedVersion, String reason) {
        var source = source(auditId);
        var booking = bookings.findByIdForUpdate(source.getReservationId())
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        var before = evaluate(source, booking, true);
        if (before.result() != null) return before;
        if (before.blocker() != null) throw conflict(before.blocker());
        if (before.operation() == Operation.OPEN_CANCELLATION)
            throw conflict("Hãy mở hồ sơ hủy để kiểm tra và khôi phục đơn.");
        if (before.version() != expectedVersion) throw conflict("Đơn vừa thay đổi. Hãy xem lại trước khi xác nhận.");
        if (reason == null || reason.isBlank() || reason.strip().length() > 500)
            throw new AppException(ErrorCode.INVALID_REQUEST, "Hãy ghi lý do, tối đa 500 ký tự.");
        boolean noShow = before.operation() == Operation.UNDO_NO_SHOW;
        booking.setStatus(noShow ? CONFIRMED : DRAFT);
        bookings.saveAndFlush(booking);
        String message = noShow ? "Đã gỡ dấu Khách không đến. " : "Đã đưa đơn về chờ xác nhận. ";
        audit.recordCorrection(booking, source, before.status(), message + reason.strip(), reason.strip());
        return evaluate(source, booking, false);
    }

    private ReservationAuditLog source(long id) {
        return logs.findById(id).filter(row -> row.getReservationId() != null
                        && "RESERVATION".equals(row.getTargetType())
                        && row.getReservationId().toString().equals(row.getTargetId())
                        && (row.getAction() == CANCEL || row.getAction() == MARK_NO_SHOW || row.getAction() == CONFIRM))
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND, "Dòng nhật ký này không có thao tác sửa đặt phòng."));
    }

    private Preview evaluate(ReservationAuditLog source, Reservation booking, boolean acquire) {
        var lines = roomLines.findDetailsByReservationId(booking.getId());
        int rooms = lines.stream().mapToInt(ReservationRoomType::getQuantity).sum();
        long paid = ledger.getNetPaidAmount(booking.getId());
        var corrected = logs.findByDedupKey("RESERVATION_CORRECTION:" + source.getId()).map(row ->
                new Result(row.getId(), row.getActorName(), row.getOccurredAtUtc(),
                        row.getDetailJson().path("reason").asText(), row.getNewValueJson().path("status").asText())).orElse(null);
        Operation operation = Operation.VIEW_ONLY;
        Long cancellationId = null;
        String blocker = null;
        if (source.getAction() == CANCEL) {
            var detail = source.getDetailJson();
            if (detail != null && detail.path("cancellationId").canConvertToLong()) {
                cancellationId = detail.path("cancellationId").longValue();
                var latest = cancellations.findFirstByReservationIdOrderByIdDesc(booking.getId());
                if (("STAFF_CANCELLATION:" + cancellationId).equals(source.getDedupKey())
                        && latest.isPresent() && latest.get().getId().equals(cancellationId))
                    operation = Operation.OPEN_CANCELLATION;
            }
        } else if (source.getAction() == MARK_NO_SHOW) {
            operation = Operation.UNDO_NO_SHOW;
        } else if (source.getOldValueJson() != null && source.getNewValueJson() != null
                && DRAFT.name().equals(source.getOldValueJson().path("status").asText())
                && CONFIRMED.name().equals(source.getNewValueJson().path("status").asText())
                && source.getDetailJson() != null && source.getDetailJson().path("reservationVersion").canConvertToLong()) {
            operation = Operation.UNDO_CONFIRMATION;
        }
        if (corrected == null) {
            if (operation == Operation.VIEW_ONLY) blocker = "Dòng này chỉ dùng để tra cứu. Mở đơn để xem tình trạng hiện tại.";
            else if (operation != Operation.OPEN_CANCELLATION)
                blocker = checkDeskAction(source, booking, operation, paid, lines, acquire);
        }
        Long accepted = operation == Operation.OPEN_CANCELLATION ? payments.totalAcceptedForBooking(booking.getId()) : null;
        return new Preview(operation, booking.getId(), booking.getReservationCode(), booking.getStatus(), booking.getVersion(),
                paid, accepted, rooms, cancellationId, blocker, corrected);
    }

    private String checkDeskAction(ReservationAuditLog source, Reservation booking, Operation operation, long paid,
                                   List<ReservationRoomType> lines, boolean acquire) {
        if (booking.getActualCheckIn() != null || booking.getActualCheckOut() != null)
            return "Khách đã nhận phòng. Hãy mở đơn để kiểm tra lượt ở.";
        boolean noShow = operation == Operation.UNDO_NO_SHOW;
        if (booking.getStatus() != (noShow ? NO_SHOW : CONFIRMED))
            return "Trạng thái đơn đã thay đổi kể từ lần thao tác này.";
        var details = source.getDetailJson();
        if (details != null && details.has("netPaid") && details.path("netPaid").asLong() != paid)
            return "Số tiền khách đã thanh toán đã thay đổi. Hãy mở đơn để kiểm tra.";
        if ((details != null && details.has("reservationVersion")
                && details.path("reservationVersion").asLong() != booking.getVersion())
                || logs.existsByReservationIdAndIdGreaterThanAndActionIn(booking.getId(), source.getId(), DEPENDENT_ACTIONS))
            return "Đơn đã có thao tác khác sau dòng nhật ký này. Hãy mở đơn để kiểm tra.";
        if (lines.isEmpty() || lines.stream().flatMap(line -> line.getRooms().stream())
                .anyMatch(slot -> slot.getRoom() != null || slot.getStatus() != AssignStatus.PENDING_ASSIGN)
                || bookings.hasOpenRoomFolioCollection(booking.getId()) || invoices.findByReservationId(booking.getId()).isPresent())
            return "Đơn đã gán phòng, có phiếu thu hoặc thiếu thông tin phòng. Hãy mở đơn để kiểm tra.";
        if (lines.stream().anyMatch(line -> line.getRoomHold() == null ? !noShow
                : line.getRoomHold().getStatus() != HoldStatus.CONVERTED))
            return "Lượt giữ phòng của đơn đã thay đổi. Hãy kiểm tra lại số phòng.";
        var now = LocalDateTime.now();
        if (!booking.getCheckOut().isAfter(now)) return "Đã qua giờ trả phòng dự kiến.";
        if (noShow) {
            try {
                arrival.validateCheckInTime(booking, now);
                capacity.requireCapacity(booking, lines, now, now, acquire);
            } catch (AppException ex) {
                return ex.getMessage();
            }
        }
        return null;
    }

    private AppException conflict(String message) {
        return new AppException(ErrorCode.RESERVATION_CORRECTION_CONFLICT, message);
    }
}
