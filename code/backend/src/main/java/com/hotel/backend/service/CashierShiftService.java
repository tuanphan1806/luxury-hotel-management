package com.hotel.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.hotel.backend.constant.CashMovementDirection;
import com.hotel.backend.constant.CashMovementSourceType;
import com.hotel.backend.constant.CashMovementType;
import com.hotel.backend.constant.CashierShiftStatus;
import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.RefundChannel;
import com.hotel.backend.constant.RefundStatus;
import com.hotel.backend.constant.ReservationAuditAction;
import com.hotel.backend.constant.UserType;
import com.hotel.backend.constant.WorkShiftSessionStatus;
import com.hotel.backend.dto.request.CashMovementRequest;
import com.hotel.backend.dto.request.CloseCashierShiftRequest;
import com.hotel.backend.dto.request.OpenCashierShiftRequest;
import com.hotel.backend.dto.response.CashMovementResponse;
import com.hotel.backend.dto.response.CashierShiftResponse;
import com.hotel.backend.dto.response.MoneyReportResponse;
import com.hotel.backend.entity.CashMovement;
import com.hotel.backend.entity.CashierShift;
import com.hotel.backend.entity.PaymentRefund;
import com.hotel.backend.entity.PaymentTransaction;
import com.hotel.backend.entity.User;
import com.hotel.backend.entity.WorkShiftSession;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.repository.CashMovementRepository;
import com.hotel.backend.repository.CashierShiftRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Single write boundary for the physical cash drawer.
 *
 * <p>Cash movements are append-only. Payments/refunds call this service from
 * their existing transaction so financial state and drawer state commit or
 * roll back together.</p>
 */
@Service
public class CashierShiftService {

    private static final ZoneId HOTEL_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final EnumSet<CashierShiftStatus> ACTIVE_STATUSES =
            EnumSet.of(CashierShiftStatus.OPEN, CashierShiftStatus.CLOSING);

    private final CashierShiftRepository shiftRepository;
    private final CashMovementRepository movementRepository;
    private final ReservationAuditService auditService;
    private final MoneyReportService moneyReportService;
    private final Clock clock;

    @Autowired
    public CashierShiftService(
            CashierShiftRepository shiftRepository,
            CashMovementRepository movementRepository,
            ReservationAuditService auditService,
            MoneyReportService moneyReportService) {
        this(
                shiftRepository,
                movementRepository,
                auditService,
                moneyReportService,
                Clock.systemUTC());
    }

    CashierShiftService(
            CashierShiftRepository shiftRepository,
            CashMovementRepository movementRepository,
            ReservationAuditService auditService,
            Clock clock) {
        this(shiftRepository, movementRepository, auditService, null, clock);
    }

    CashierShiftService(
            CashierShiftRepository shiftRepository,
            CashMovementRepository movementRepository,
            ReservationAuditService auditService,
            MoneyReportService moneyReportService,
            Clock clock) {
        this.shiftRepository = shiftRepository;
        this.movementRepository = movementRepository;
        this.auditService = auditService;
        this.moneyReportService = moneyReportService;
        this.clock = clock;
    }

    @Transactional
    public CashierShiftResponse open(OpenCashierShiftRequest request, User currentUser) {
        User actor = requireOperator(currentUser);
        lockAdminDrawerOwner(actor);
        if (shiftRepository.findActiveByUserIdForUpdate(actor.getId(), ACTIVE_STATUSES).isPresent()) {
            throw new AppException(ErrorCode.CASHIER_SHIFT_ALREADY_OPEN);
        }
        if (actor.getType() == UserType.ADMIN && shiftRepository.reservedForHandover(actor.getId(), null, actor.getUsername(), "") > 0) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                    "Bạn đang xử lý hoàn tiền mặt ngoài ca. Hãy đối chiếu và hoàn tất giao tiền trước khi mở ca quỹ.");
        }

        Instant now = clock.instant();
        CashierShift shift = CashierShift.builder()
                .shiftCode(generateShiftCode(actor, now))
                .businessDate(LocalDate.ofInstant(now, HOTEL_ZONE))
                .status(CashierShiftStatus.OPEN)
                .openedBy(actor)
                .openedByName(displayName(actor))
                .openedByRole(actor.getType().name())
                .openedAtUtc(now)
                .openingCashAmount(BigDecimal.ZERO)
                .note(trimToNull(request.getNote()))
                .build();
        try {
            shift = shiftRepository.saveAndFlush(shift);
        } catch (DataIntegrityViolationException duplicate) {
            throw new AppException(ErrorCode.CASHIER_SHIFT_ALREADY_OPEN);
        }

        auditService.recordTargetForUser(
                actor,
                "CASHIER_SHIFT",
                String.valueOf(shift.getId()),
                ReservationAuditAction.CASHIER_SHIFT_OPENED,
                "Mở ca thu ngân " + shift.getShiftCode(),
                Map.of(
                        "businessDate", shift.getBusinessDate(),
                        "trackingMode", "AUTOMATIC"));
        return toResponse(shift, true);
    }

    /**
     * Opens (or adopts) the employee's drawer in the same transaction as
     * attendance check-in. Adopting a manually opened shift keeps the rollout
     * backward compatible without ever creating two active drawers.
     */
    @Transactional
    public CashierShiftResponse openForWorkSession(
            WorkShiftSession session,
            User currentUser) {
        User actor = requireStaff(currentUser);
        ensureOwnerOfSession(actor, session);
        var assignment = session.getAssignment();
        CashierShift active = shiftRepository
                .findActiveByUserIdForUpdate(actor.getId(), ACTIVE_STATUSES)
                .orElse(null);
        if (active != null) {
            WorkShiftSession linked = active.getWorkShiftSession();
            if (linked != null && !linked.getId().equals(session.getId())) {
                throw new AppException(ErrorCode.CASHIER_SHIFT_ALREADY_OPEN);
            }
            if (linked == null) {
                active.setWorkShiftSession(session);
                active.setNote(appendNote(
                        active.getNote(),
                        "Liên kết tự động khi check-in "
                                + assignment.getShiftNameSnapshot()));
                active = shiftRepository.saveAndFlush(active);
            }
            session.setCashierShift(active);
            return toResponse(active, true);
        }

        Instant now = clock.instant();
        CashierShift shift = CashierShift.builder()
                .shiftCode(generateShiftCode(actor, now))
                .businessDate(LocalDate.ofInstant(now, HOTEL_ZONE))
                .status(CashierShiftStatus.OPEN)
                .openedBy(actor)
                .openedByName(displayName(actor))
                .openedByRole(actor.getType().name())
                .openedAtUtc(now)
                .workShiftSession(session)
                .openingCashAmount(BigDecimal.ZERO)
                .note("Tự động mở khi check-in " + assignment.getShiftNameSnapshot())
                .build();
        try {
            shift = shiftRepository.saveAndFlush(shift);
        } catch (DataIntegrityViolationException duplicate) {
            throw new AppException(ErrorCode.CASHIER_SHIFT_ALREADY_OPEN);
        }
        session.setCashierShift(shift);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("businessDate", shift.getBusinessDate());
        detail.put("trackingMode", "WORK_SHIFT_SESSION_AUTOMATIC");
        detail.put("workShiftSessionId", session.getId());
        detail.put("workScheduleAssignmentId", assignment.getId());
        auditService.recordTargetForUser(
                actor,
                "CASHIER_SHIFT",
                String.valueOf(shift.getId()),
                ReservationAuditAction.CASHIER_SHIFT_OPENED,
                "Tự động mở ca thu ngân khi check-in " + assignment.getShiftNameSnapshot(),
                detail);
        return toResponse(shift, true);
    }

    @Transactional(readOnly = true)
    public CashierShiftResponse current(User currentUser) {
        User actor = requireOperator(currentUser);
        return shiftRepository
                .findFirstByOpenedByIdAndStatusInOrderByOpenedAtUtcDesc(actor.getId(), ACTIVE_STATUSES)
                .map(shift -> toResponse(shift, true))
                .orElse(null);
    }

    @Transactional(readOnly = true)
    public Page<CashierShiftResponse> list(Pageable pageable, User currentUser) {
        User actor = requireOperator(currentUser);
        Page<CashierShift> shifts = actor.getType() == UserType.ADMIN
                ? shiftRepository.findAll(pageable)
                : shiftRepository.findAllByOpenedById(actor.getId(), pageable);
        List<Long> shiftIds = shifts.getContent().stream().map(CashierShift::getId).toList();
        Map<Long, CashMovementRepository.CashShiftMovementSummary> summaries = new HashMap<>();
        if (!shiftIds.isEmpty()) {
            movementRepository.summarizeByCashierShiftIds(shiftIds)
                    .forEach(summary -> summaries.put(summary.getShiftId(), summary));
        }
        Set<Long> counted = verifiedCounts(shifts.getContent());
        return shifts.map(shift -> {
            CashMovementRepository.CashShiftMovementSummary summary = summaries.get(shift.getId());
            BigDecimal currentExpected = summary != null
                    ? nullSafeMoney(summary.getExpectedCash())
                    : BigDecimal.ZERO;
            BigDecimal expected = ACTIVE_STATUSES.contains(shift.getStatus())
                    ? currentExpected
                    : shift.getExpectedCashAmount();
            return toResponse(shift, false, expected, summary, counted.contains(shift.getId()));
        });
    }

    @Transactional(readOnly = true)
    public CashierShiftResponse get(Long shiftId, User currentUser) {
        User actor = requireOperator(currentUser);
        CashierShift shift = requireShift(shiftId);
        ensureCanView(actor, shift);
        return toResponse(shift, true);
    }

    @Transactional(readOnly = true)
    public CashMovementResponse getMovement(Long movementId, User currentUser) {
        User actor = requireOperator(currentUser);
        CashMovement movement = movementRepository.findById(movementId)
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy bút toán tiền mặt"));
        ensureCanView(actor, movement.getCashierShift());
        return toResponse(movement);
    }

    @Transactional
    public CashMovementResponse addCashIn(
            Long shiftId,
            CashMovementRequest request,
            String idempotencyKey,
            User currentUser) {
        return addManualMovement(
                shiftId, request, idempotencyKey, currentUser,
                CashMovementType.CASH_IN, CashMovementDirection.IN);
    }

    @Transactional
    public CashMovementResponse addCashOut(
            Long shiftId,
            CashMovementRequest request,
            String idempotencyKey,
            User currentUser) {
        return addManualMovement(
                shiftId, request, idempotencyKey, currentUser,
                CashMovementType.CASH_OUT, CashMovementDirection.OUT);
    }

    @Transactional(readOnly = true)
    public CashierShiftResponse previewClose(Long shiftId, User currentUser) {
        User actor = requireOperator(currentUser);
        CashierShift shift = requireShift(shiftId);
        ensureOwner(actor, shift);
        ensureOpen(shift);
        return toResponse(shift, true, expectedCash(shift.getId()));
    }

    @Transactional
    public CashierShiftResponse close(
            Long shiftId,
            CloseCashierShiftRequest request,
            User currentUser) {
        User actor = requireOperator(currentUser);
        CashierShift shift = shiftRepository.findByIdForUpdate(shiftId)
                .orElseThrow(() -> new AppException(ErrorCode.CASHIER_SHIFT_NOT_FOUND));
        ensureOwner(actor, shift);
        if (shift.getWorkShiftSession() != null
                && shift.getWorkShiftSession().getStatus() == WorkShiftSessionStatus.ACTIVE) {
            throw new AppException(
                    ErrorCode.CASHIER_SHIFT_FORBIDDEN,
                    "Hãy check-out ca làm việc để đóng ca thu ngân nguyên tử");
        }
        ensureOpen(shift);

        return closeLocked(shift, actor, trimToNull(request.getNote()), "AUTOMATIC");
    }

    /** Closes the linked drawer atomically with attendance check-out. */
    @Transactional
    public CashierShiftResponse closeForWorkSession(
            WorkShiftSession session,
            User currentUser,
            String note) {
        User actor = requireStaff(currentUser);
        ensureOwnerOfSession(actor, session);
        var assignment = session.getAssignment();
        CashierShift shift = shiftRepository
                .findByWorkShiftSessionIdForUpdate(session.getId())
                .orElseThrow(() -> new AppException(ErrorCode.CASHIER_SHIFT_NOT_FOUND));
        ensureOwner(actor, shift);
        WorkShiftSession linked = shift.getWorkShiftSession();
        if (linked == null || !linked.getId().equals(session.getId())) {
            throw new AppException(ErrorCode.CASHIER_SHIFT_FORBIDDEN);
        }
        if (shift.getStatus() == CashierShiftStatus.CLOSED) {
            return toResponse(shift, true);
        }
        ensureOpen(shift);
        return closeLocked(
                shift,
                actor,
                appendNote(
                        "Tự động đóng khi check-out " + assignment.getShiftNameSnapshot(),
                        note),
                "WORK_SHIFT_SESSION_AUTOMATIC");
    }

    /** System fallback for an employee who forgot to check out. */
    @Transactional
    public boolean closeForWorkSessionAutomatically(
            WorkShiftSession session) {
        CashierShift shift = shiftRepository
                .findByWorkShiftSessionIdForUpdate(session.getId())
                .orElseThrow(() -> new AppException(ErrorCode.CASHIER_SHIFT_NOT_FOUND));
        if (shift.getStatus() == CashierShiftStatus.CLOSED) {
            return true;
        }
        ensureOpen(shift);
        // Defer this one drawer without rolling back the rest of the scheduler batch.
        if (hasCashHandover(shift)) return false;
        closeLocked(
                shift,
                null,
                "Hệ thống tự động đóng vì nhân viên chưa checkout sau thời gian ân hạn",
                "WORK_SCHEDULE_AUTO_CHECKOUT");
        return true;
    }

    private CashierShiftResponse closeLocked(
            CashierShift shift,
            User actor,
            String closeNote,
            String trackingMode) {

        if (hasCashHandover(shift)) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                    "Còn khoản hoàn tiền mặt đã nhận xử lý. Hãy đối chiếu và hoàn tất giao tiền trước khi đóng ca.");
        }
        BigDecimal expected = expectedCash(shift.getId());

        Instant now = clock.instant();
        shift.setExpectedCashAmount(expected);
        // Closing the ledger has no physical count, including when its balance is zero.
        shift.setCountedCashAmount(null);
        shift.setVarianceAmount(null);
        shift.setClosedBy(actor);
        shift.setClosedByName(actor != null ? displayName(actor) : "Hệ thống");
        shift.setClosedByRole(actor != null ? actor.getType().name() : "SYSTEM");
        shift.setClosedAtUtc(now);
        shift.setCloseNote(trimToNull(closeNote));
        shift.setStatus(CashierShiftStatus.CLOSED);
        shift = shiftRepository.saveAndFlush(shift);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("cashNetAmount", expected);
        detail.put("trackingMode", trackingMode);
        if (shift.getWorkShiftSession() != null) {
            detail.put("workShiftSessionId", shift.getWorkShiftSession().getId());
            detail.put("workScheduleAssignmentId",
                    shift.getWorkShiftSession().getAssignment().getId());
        }
        auditService.recordTargetForUser(
                actor,
                "CASHIER_SHIFT",
                String.valueOf(shift.getId()),
                ReservationAuditAction.CASHIER_SHIFT_CLOSED,
                actor != null
                        ? "Kết thúc ca thu ngân " + shift.getShiftCode()
                        : "Hệ thống tự động kết thúc ca thu ngân " + shift.getShiftCode(),
                detail);
        return toResponse(shift, true);
    }

    /** Records a successful CASH payment in the caller's transaction. */
    @Transactional
    public void recordCashPayment(PaymentTransaction payment, User currentUser) {
        recordCashPayment(payment, currentUser, null);
    }

    // A zero identifies an administrator confirming outside a shift. Older clients omit the field.
    @Transactional
    public void recordCashPayment(PaymentTransaction payment, User currentUser, String expectedShift) {
        if (payment == null || payment.getProvider() != PaymentProvider.CASH) return;
        User actor = requireOperator(currentUser);
        BigDecimal amount = BigDecimal.valueOf(
                payment.getReceivedAmount() != null
                        ? payment.getReceivedAmount()
                        : payment.getAmount());
        CashierShift shift = shiftRepository
                .findActiveByUserIdForUpdate(actor.getId(), ACTIVE_STATUSES)
                .filter(activeShift -> activeShift.getStatus() == CashierShiftStatus.OPEN)
                .orElse(null);
        if (expectedShift != null && !expectedShift.equals(shift == null ? "0" : shift.getId().toString())) {
            throw new AppException(ErrorCode.CASHIER_SHIFT_CHANGED);
        }
        // STAFF physically operates a cashier drawer, so an open shift remains
        // mandatory. ADMIN can resolve a reservation without opening a front-desk
        // shift; the caller still persists the payment, financial journal and
        // reservation audit in the same transaction.
        if (shift == null) {
            if (actor.getType() == UserType.ADMIN) return;
            throw new AppException(ErrorCode.CASHIER_SHIFT_REQUIRED);
        }
        CashMovement existing = movementRepository
                .findBySourceTypeAndSourceIdAndMovementType(
                        CashMovementSourceType.PAYMENT_TRANSACTION,
                        payment.getId(),
                        CashMovementType.CASH_PAYMENT)
                .orElse(null);
        if (existing != null) return;

        CashMovement movement = appendMovement(
                shift,
                CashMovementType.CASH_PAYMENT,
                CashMovementDirection.IN,
                amount,
                CashMovementSourceType.PAYMENT_TRANSACTION,
                payment.getId(),
                payment.getReservation(),
                payment,
                null,
                actor,
                "Thu tiền mặt cho đơn " + payment.getReservation().getReservationCode());
        auditMovement(actor, movement, "Thu tiền mặt");
    }

    @Transactional
    public Long requireCashRefundDrawer(User currentUser) {
        CashierShift shift = refundDrawer(requireOperator(currentUser));
        return shift == null ? null : shift.getId();
    }

    // Staff handovers require a real drawer. Lock it before summing
    // both posted movements and live claims. A claim is its own reservation.
    @Transactional
    public Long requireFundedDrawer(User actor, PaymentRefund refund) {
        var position = cashPosition(actor, refund, refund.getCashSource());
        if (position.choose()) throw new AppException(ErrorCode.INVALID_REQUEST, "Chọn nguồn thực chi.");
        if (position.available() != null && position.available() < refund.getAmount())
            throw new AppException(ErrorCode.INVALID_REQUEST, shortage(refund.getAmount(), position.available()));
        return position.drawer();
    }

    record Position(Long drawer, Long available, boolean choose) {}

    Position cashPosition(User actor, PaymentRefund refund, String requested) {
        actor = requireOperator(actor);
        if ("OFF_SHIFT".equals(requested)) {
            if (actor.getType() != UserType.ADMIN) throw new AppException(ErrorCode.CASHIER_SHIFT_FORBIDDEN);
            return new Position(null, null, false);
        }
        CashierShift drawer = refundDrawer(actor);
        if (actor.getType() == UserType.ADMIN) {
            if (drawer == null && requested != null) throw new AppException(ErrorCode.CASHIER_SHIFT_REQUIRED);
            return new Position(drawer == null ? null : drawer.getId(), null, drawer != null && requested == null);
        }
        if (drawer == null) throw new AppException(ErrorCode.CASHIER_SHIFT_REQUIRED,
                "Hãy mở ca có quỹ tiền mặt trước khi giao tiền.");
        if (refund.getPayoutStartedAt() != null && (!drawer.getId().equals(refund.getCashClaimShiftId())
                || !actor.getId().equals(refund.getCashClaimUserId()))) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE, "Ca hoặc người giao tiền đã thay đổi.");
        }
        return new Position(drawer.getId(), available(drawer,
                refund.getPayoutStartedAt() == null ? "" : refund.getId()).longValueExact(), false);
    }

    private BigDecimal available(CashierShift drawer, String ownClaim) {
        var owner = drawer.getOpenedBy();
        long held = shiftRepository.reservedForHandover(owner.getId(), drawer.getId(), owner.getUsername(), ownClaim);
        return expectedCash(drawer.getId()).subtract(BigDecimal.valueOf(held));
    }

    static String shortage(long amount, long available) {
        var vnd = java.text.NumberFormat.getIntegerInstance(java.util.Locale.forLanguageTag("vi-VN"));
        return "Cần hoàn " + vnd.format(amount) + " ₫. Quỹ ca hiện có " + vnd.format(available)
                + " ₫, còn thiếu " + vnd.format(amount - available) + " ₫. Vui lòng liên hệ quản lý.";
    }

    private void requireAvailable(CashierShift drawer, BigDecimal amount, String ownClaim, String action) {
        var available = available(drawer, ownClaim);
        if (amount.compareTo(available) <= 0) return;
        var vnd = java.text.NumberFormat.getIntegerInstance(java.util.Locale.forLanguageTag("vi-VN"));
        throw new AppException(ErrorCode.INVALID_REQUEST, action + " " + vnd.format(amount)
                + " ₫. Quỹ hiện có " + vnd.format(available) + " ₫, còn thiếu "
                + vnd.format(amount.subtract(available)) + " ₫. Vui lòng bổ sung quỹ trước khi giao tiền.");
    }

    private boolean hasCashHandover(CashierShift shift) {
        return shiftRepository.reservedForHandover(shift.getOpenedBy().getId(), shift.getId(),
                shift.getOpenedBy().getUsername(), "") > 0;
    }

    void lockHandoverDrawer(PaymentRefund refund) {
        var shift = shiftRepository.findByIdForUpdate(refund.getCashClaimShiftId())
                .orElseThrow(() -> new AppException(ErrorCode.CASHIER_SHIFT_NOT_FOUND));
        ensureOpen(shift);
        if (!shift.getOpenedBy().getId().equals(refund.getCashClaimUserId())
                || !"STAFF".equals(shift.getOpenedByRole()))
            throw new AppException(ErrorCode.CASHIER_SHIFT_FORBIDDEN);
    }

    private void lockAdminDrawerOwner(User actor) {
        if (actor.getType() == UserType.ADMIN) lockCashOperator(actor);
    }

    User lockCashOperator(User currentUser) {
        User actor = requireOperator(currentUser);
        return shiftRepository.lockDrawerOwner(actor.getId())
                .filter(u -> u.getStatus() == com.hotel.backend.constant.UserStatus.ACTIVE && u.getType() == actor.getType())
                .orElseThrow(() -> new AppException(ErrorCode.CASHIER_SHIFT_FORBIDDEN,
                        "Tài khoản hoặc quyền xử lý đã thay đổi. Hãy đăng nhập lại."));
    }

    private CashierShift refundDrawer(User actor) {
        CashierShift shift = shiftRepository.findActiveByUserIdForUpdate(actor.getId(), ACTIVE_STATUSES).orElse(null);
        // ADMIN may continue without a drawer only when there is no active shift.
        if (shift == null && actor.getType() == UserType.ADMIN) return null;
        if (shift == null || shift.getStatus() != CashierShiftStatus.OPEN) {
            throw new AppException(ErrorCode.CASHIER_SHIFT_REQUIRED);
        }
        return shift;
    }

    /** Records a completed counter CASH refund in the caller's transaction. */
    @Transactional
    public void recordCashRefund(PaymentRefund refund, User currentUser) {
        if (refund == null
                || refund.getChannel() != RefundChannel.CASH_AT_COUNTER
                || refund.getStatus() != RefundStatus.SUCCEEDED) return;
        User actor = requireOperator(currentUser);
        BigDecimal amount = BigDecimal.valueOf(
                refund.getActualRefundAmount() != null
                        ? refund.getActualRefundAmount()
                        : refund.getAmount());
        CashierShift shift = actor.getType() == UserType.ADMIN && "OFF_SHIFT".equals(refund.getCashSource())
                ? null : refundDrawer(actor);
        if (refund.getPayoutStartedAt() == null || !actor.getId().equals(refund.getCashClaimUserId())
                || !java.util.Objects.equals(shift == null ? null : shift.getId(), refund.getCashClaimShiftId())) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE, "Người phụ trách hoặc ca thu ngân đã thay đổi.");
        }
        if (shift == null) return;
        CashMovement existing = movementRepository
                .findBySourceTypeAndSourceIdAndMovementType(
                        CashMovementSourceType.PAYMENT_REFUND,
                        refund.getId(),
                        CashMovementType.CASH_REFUND)
                .orElse(null);
        if (existing != null) return;

        CashMovement movement = appendMovement(
                shift,
                CashMovementType.CASH_REFUND,
                CashMovementDirection.OUT,
                amount,
                CashMovementSourceType.PAYMENT_REFUND,
                refund.getId(),
                refund.getReservation(),
                refund.getPaymentTransaction(),
                refund,
                actor,
                "Hoàn tiền mặt cho khách");
        auditMovement(actor, movement, "Hoàn tiền mặt");
    }

    private CashMovementResponse addManualMovement(
            Long shiftId,
            CashMovementRequest request,
            String idempotencyKey,
            User currentUser,
            CashMovementType type,
            CashMovementDirection direction) {
        User actor = requireOperator(currentUser);
        CashierShift shift = shiftRepository.findByIdForUpdate(shiftId)
                .orElseThrow(() -> new AppException(ErrorCode.CASHIER_SHIFT_NOT_FOUND));
        boolean funding = direction == CashMovementDirection.IN;
        String sourceId = shiftId + ":" + idempotencyKey.trim();
        String reason = request.getReason().trim();
        if (funding) {
            // This action documents a physical transfer from the external safe,
            // never from another tracked drawer. Receipt identity survives retries.
            if (actor.getType() != UserType.ADMIN) throw new AppException(ErrorCode.CASHIER_SHIFT_FORBIDDEN);
            if (!request.isExternalHandoverConfirmed() || !hasText(request.getFundingReference())
                    || reason.length() < 5 || reason.length() > 300)
                throw new AppException(ErrorCode.INVALID_REQUEST, "Đối chiếu chứng từ cấp quỹ và ghi lý do bàn giao.");
            String ref = request.getFundingReference().trim().toUpperCase(java.util.Locale.ROOT);
            sourceId = "safe:" + ref;
            reason = "Két ngoài quầy · " + ref + " · nhận #" + shift.getOpenedBy().getId() + " · " + reason;
        } else {
            ensureOwner(actor, shift);
        }
        ensureOpen(shift);
        CashMovement existing = movementRepository
                .findBySourceTypeAndSourceIdAndMovementType(
                        CashMovementSourceType.MANUAL, sourceId, type)
                .orElse(null);
        if (existing != null) {
            if (!existing.getCashierShift().getId().equals(shiftId)
                    || !actor.getId().equals(existing.getCreatedBy().getId())
                    || existing.getAmount().compareTo(request.getAmount()) != 0 || !reason.equals(existing.getReason()))
                throw new AppException(ErrorCode.DUPLICATE_RESOURCE, "Chứng từ đã ghi cho giao dịch khác.");
            return toResponse(existing);
        }
        if (!funding) requireAvailable(shift, request.getAmount(), "", "Cần chi");

        CashMovement movement = appendMovement(
                shift,
                type,
                direction,
                normalize(request.getAmount()),
                CashMovementSourceType.MANUAL,
                sourceId,
                null,
                null,
                null,
                actor,
                reason);
        auditMovement(actor, movement, direction == CashMovementDirection.IN
                ? "Thu tiền khác" : "Chi tiền khác");
        return toResponse(movement);
    }

    private CashMovement appendMovement(
            CashierShift shift,
            CashMovementType type,
            CashMovementDirection direction,
            BigDecimal amount,
            CashMovementSourceType sourceType,
            String sourceId,
            com.hotel.backend.entity.Reservation reservation,
            PaymentTransaction payment,
            PaymentRefund refund,
            User actor,
            String reason) {
        if (amount == null || amount.signum() <= 0 || amount.scale() > 0) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Số tiền mặt phải là số nguyên VND lớn hơn 0");
        }
        CashMovement movement = CashMovement.builder()
                .cashierShift(shift)
                .movementType(type)
                .direction(direction)
                .amount(amount)
                .sourceType(sourceType)
                .sourceId(sourceId)
                .reservation(reservation)
                .paymentTransaction(payment)
                .refund(refund)
                .createdBy(actor)
                .createdByName(displayName(actor))
                .createdByRole(actor.getType().name())
                .reason(trimToNull(reason))
                .occurredAtUtc(clock.instant())
                .build();
        return movementRepository.saveAndFlush(movement);
    }

    private void auditMovement(User actor, CashMovement movement, String label) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("shiftId", movement.getCashierShift().getId());
        detail.put("shiftCode", movement.getCashierShift().getShiftCode());
        detail.put("movementType", movement.getMovementType().name());
        detail.put("direction", movement.getDirection().name());
        detail.put("amount", movement.getAmount());
        if (movement.getReservation() != null) {
            detail.put("reservationId", movement.getReservation().getId());
            detail.put("reservationCode", movement.getReservation().getReservationCode());
        }
        auditService.recordTargetForUser(
                actor,
                "CASH_MOVEMENT",
                String.valueOf(movement.getId()),
                ReservationAuditAction.CASH_MOVEMENT_RECORDED,
                label + " " + movement.getAmount() + " VND",
                detail);
    }

    private CashierShift requireShift(Long shiftId) {
        return shiftRepository.findById(shiftId)
                .orElseThrow(() -> new AppException(ErrorCode.CASHIER_SHIFT_NOT_FOUND));
    }

    private User requireOperator(User user) {
        if (user == null || user.getId() == null || user.getType() == null
                || !List.of(UserType.ADMIN, UserType.STAFF).contains(user.getType())) {
            throw new AppException(ErrorCode.CASHIER_SHIFT_FORBIDDEN);
        }
        return user;
    }

    private User requireStaff(User user) {
        User actor = requireOperator(user);
        if (actor.getType() != UserType.STAFF) {
            throw new AppException(ErrorCode.CASHIER_SHIFT_FORBIDDEN);
        }
        return actor;
    }

    private void ensureOwnerOfSession(User actor, WorkShiftSession session) {
        if (session == null || session.getEmployee() == null
                || !actor.getId().equals(session.getEmployee().getId())) {
            throw new AppException(ErrorCode.CASHIER_SHIFT_FORBIDDEN);
        }
    }

    private void ensureCanView(User actor, CashierShift shift) {
        if (actor.getType() != UserType.ADMIN
                && !actor.getId().equals(shift.getOpenedBy().getId())) {
            throw new AppException(ErrorCode.CASHIER_SHIFT_FORBIDDEN);
        }
    }

    private void ensureOwner(User actor, CashierShift shift) {
        if (!actor.getId().equals(shift.getOpenedBy().getId())) {
            throw new AppException(
                    ErrorCode.CASHIER_SHIFT_FORBIDDEN,
                    "Mỗi nhân viên chỉ được thao tác ca tiền mặt của chính mình");
        }
    }

    private void ensureOpen(CashierShift shift) {
        if (shift.getStatus() != CashierShiftStatus.OPEN) {
            throw new AppException(ErrorCode.CASHIER_SHIFT_CLOSED);
        }
    }

    private BigDecimal expectedCash(Long shiftId) {
        BigDecimal value = movementRepository.calculateExpectedCash(shiftId);
        return value == null ? BigDecimal.ZERO : value;
    }

    // Older automatic closes copied the ledger into the count fields. A legacy
    // physical count (even zero) has its own evidence in the close audit.
    private Set<Long> verifiedCounts(List<CashierShift> shifts) {
        Map<String, CashierShift> candidates = new HashMap<>();
        for (CashierShift shift : shifts) {
            if (shift.getStatus() == CashierShiftStatus.CLOSED
                    && shift.getCountedCashAmount() != null && shift.getVarianceAmount() != null) {
                candidates.put(shift.getId().toString(), shift);
            }
        }
        if (candidates.isEmpty()) return Set.of();
        Set<Long> counted = new HashSet<>();
        for (var entry : shiftRepository.findCloseEvidence(candidates.keySet())) {
            CashierShift shift = candidates.get(entry.getTargetId());
            JsonNode detail = entry.getDetailJson();
            if (shift != null && detail != null
                    && matches(detail.path("expectedCashAmount"), shift.getExpectedCashAmount())
                    && matches(detail.path("countedCashAmount"), shift.getCountedCashAmount())
                    && matches(detail.path("varianceAmount"), shift.getVarianceAmount())) {
                counted.add(shift.getId());
            }
        }
        return counted;
    }

    private static boolean matches(JsonNode field, BigDecimal amount) {
        return field.isNumber() && amount != null && field.decimalValue().compareTo(amount) == 0;
    }

    private CashierShiftResponse toResponse(CashierShift shift, boolean includeMovements) {
        return toResponse(shift, includeMovements, null);
    }

    private CashierShiftResponse toResponse(
            CashierShift shift,
            boolean includeMovements,
            BigDecimal expectedOverride) {
        return toResponse(shift, includeMovements, expectedOverride, null,
                verifiedCounts(List.of(shift)).contains(shift.getId()));
    }

    private CashierShiftResponse toResponse(
            CashierShift shift,
            boolean includeMovements,
            BigDecimal expectedOverride,
            CashMovementRepository.CashShiftMovementSummary summary,
            boolean counted) {
        List<CashMovementResponse> movements = includeMovements
                ? movementRepository.findAllByCashierShiftIdOrderByOccurredAtUtcAscIdAsc(shift.getId())
                        .stream().map(this::toResponse).toList()
                : List.of();
        BigDecimal expected = expectedOverride != null
                ? expectedOverride
                : shift.getStatus() == CashierShiftStatus.OPEN
                    || shift.getStatus() == CashierShiftStatus.CLOSING
                    ? expectedCash(shift.getId())
                    : shift.getExpectedCashAmount();
        // History has a single aggregate query per page. It intentionally
        // omits movement details, while reporting the same money as GET by ID.
        BigDecimal cashIncome = summary != null ? nullSafeMoney(summary.getCashIncome()) : movements.stream()
                .filter(movement ->
                        movement.movementType() == CashMovementType.CASH_PAYMENT
                                && movement.direction() == CashMovementDirection.IN)
                .map(CashMovementResponse::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal cashRefund = summary != null ? nullSafeMoney(summary.getCashRefund()) : movements.stream()
                .filter(movement ->
                        movement.movementType() == CashMovementType.CASH_REFUND
                                && movement.direction() == CashMovementDirection.OUT)
                .map(CashMovementResponse::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal transferIncome = summary != null ? nullSafeMoney(summary.getTransferIncome()) : BigDecimal.ZERO;
        BigDecimal transferRefund = summary != null ? nullSafeMoney(summary.getTransferRefund()) : BigDecimal.ZERO;
        Instant reportingTo = shift.getClosedAtUtc() != null
                ? shift.getClosedAtUtc()
                : clock.instant();
        if (includeMovements
                && moneyReportService != null
                && shift.getOpenedAtUtc().isBefore(reportingTo)) {
            MoneyReportResponse.Breakdown online =
                    moneyReportService.summarizeWindow(
                            shift.getOpenedAtUtc(), reportingTo);
            // Cash belongs to the operator through cash_movements. Online
            // transfers have no cashier actor, so they are informational for
            // the same time window and are not used to grade the operator.
            transferIncome = online.transferIncome();
            transferRefund = online.transferRefund();
        }
        BigDecimal totalIncome = cashIncome.add(transferIncome);
        BigDecimal totalRefund = cashRefund.add(transferRefund);
        return new CashierShiftResponse(
                shift.getId(),
                shift.getShiftCode(),
                shift.getBusinessDate(),
                shift.getStatus(),
                shift.getOpenedBy().getId(),
                shift.getOpenedByName(),
                shift.getOpenedByRole(),
                shift.getOpenedAtUtc(),
                shift.getWorkShiftSession() != null
                        ? shift.getWorkShiftSession().getId()
                        : null,
                shift.getClosedBy() != null ? shift.getClosedBy().getId() : null,
                shift.getClosedByName(),
                shift.getClosedByRole(),
                shift.getClosedAtUtc(),
                shift.getOpeningCashAmount(),
                expected,
                counted ? shift.getCountedCashAmount() : null,
                counted ? shift.getVarianceAmount() : null,
                shift.getNote(),
                shift.getCloseNote(),
                includeMovements
                        ? movements.size()
                        : summary != null && summary.getMovementCount() != null ? summary.getMovementCount() : 0L,
                movements,
                cashIncome,
                transferIncome,
                totalIncome,
                cashRefund,
                transferRefund,
                totalRefund,
                totalIncome.subtract(totalRefund));
    }

    private CashMovementResponse toResponse(CashMovement movement) {
        return new CashMovementResponse(
                movement.getId(),
                movement.getCashierShift().getId(),
                movement.getMovementType(),
                movement.getDirection(),
                movement.getAmount(),
                movement.getSourceType(),
                movement.getSourceId(),
                movement.getReservation() != null ? movement.getReservation().getId() : null,
                movement.getReservation() != null ? movement.getReservation().getReservationCode() : null,
                movement.getPaymentTransaction() != null ? movement.getPaymentTransaction().getId() : null,
                movement.getRefund() != null ? movement.getRefund().getId() : null,
                movement.getCreatedBy().getId(),
                movement.getCreatedByName(),
                movement.getCreatedByRole(),
                movement.getReason(),
                movement.getOccurredAtUtc());
    }

    private String generateShiftCode(User actor, Instant now) {
        String date = LocalDate.ofInstant(now, HOTEL_ZONE).toString().replace("-", "");
        String random = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        return "CS-" + date + "-" + actor.getId() + "-" + random;
    }

    private BigDecimal normalize(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value.stripTrailingZeros();
    }

    private BigDecimal nullSafeMoney(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private String displayName(User user) {
        if (hasText(user.getFullName())) return user.getFullName().trim();
        if (hasText(user.getUsername())) return user.getUsername().trim();
        return "Người dùng #" + user.getId();
    }

    private String trimToNull(String value) {
        return hasText(value) ? value.trim() : null;
    }

    private String appendNote(String existing, String addition) {
        String normalized = trimToNull(addition);
        if (normalized == null) return trimToNull(existing);
        String base = trimToNull(existing);
        String combined = base == null ? normalized : base + "\n" + normalized;
        return combined.substring(0, Math.min(combined.length(), 1000));
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
