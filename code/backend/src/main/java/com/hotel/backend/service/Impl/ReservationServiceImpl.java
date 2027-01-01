package com.hotel.backend.service.Impl;

import com.hotel.backend.constant.AssignStatus;
import com.hotel.backend.constant.CleaningStatus;
import com.hotel.backend.constant.HoldStatus;
import com.hotel.backend.constant.PaymentStatus;
import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.PaymentPlan;
import com.hotel.backend.constant.PaymentPurpose;
import com.hotel.backend.constant.PricingAlgorithmVersion;
import com.hotel.backend.constant.PricingTransitionReason;
import com.hotel.backend.constant.RateSnapshotStage;
import com.hotel.backend.constant.RefundChannel;
import com.hotel.backend.constant.ReservationStatus;
import com.hotel.backend.constant.ReservationAuditAction;
import com.hotel.backend.constant.ReservationCancellationReasonCode;
import com.hotel.backend.constant.RoomStatus;
import com.hotel.backend.constant.StayPackage;
import com.hotel.backend.constant.UserType;
import com.hotel.backend.constant.WalkInPaymentOption;
import com.hotel.backend.dto.request.AssignRoomRequest;
import com.hotel.backend.dto.request.AddStayGuestRequest;
import com.hotel.backend.dto.request.CancelReservationRequest;
import com.hotel.backend.dto.request.CheckoutRefundRequest;
import com.hotel.backend.dto.request.CheckoutDiscountRequest;
import com.hotel.backend.dto.request.CreateReservationRequest;
import com.hotel.backend.dto.request.CreateWalkInReservationRequest;
import com.hotel.backend.dto.request.CreateWalkInCheckedInRequest;
import com.hotel.backend.dto.request.ExtendReservationRequest;
import com.hotel.backend.dto.request.CustomerProfileRequest;
import com.hotel.backend.dto.request.RoomTypeItemRequest;
import com.hotel.backend.dto.request.ReservationRefundRequest;
import com.hotel.backend.dto.request.RejectReservationRequest;
import com.hotel.backend.dto.request.UpdateReservationRequest;
import com.hotel.backend.dto.request.GuestRequest;
import com.hotel.backend.dto.request.MoveStayGuestRequest;
import com.hotel.backend.dto.request.WalkInPriceOverrideRequest;
import com.hotel.backend.dto.response.*;
import com.hotel.backend.entity.*;
import com.hotel.backend.event.CheckoutReconciliationChangedEvent;
import com.hotel.backend.event.GuestBookingCreatedEvent;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.repository.*;
import com.hotel.backend.service.ReservationService;
import com.hotel.backend.service.PricingService;
import com.hotel.backend.service.ReservationAuditService;
import com.hotel.backend.service.ReservationResponseAssembler;
import com.hotel.backend.service.ReservationInvoiceSnapshotService;
import com.hotel.backend.service.ReservationCustomerProfileService;
import com.hotel.backend.service.ReservationAddOnService;
import com.hotel.backend.service.PricingQuoteCommitmentService;
import com.hotel.backend.service.PricingV2LifecycleService;
import com.hotel.backend.service.ReservationRateSnapshotService;
import com.hotel.backend.service.WalkInPricingService;
import com.hotel.backend.service.AvailabilityPricingService;
import com.hotel.backend.service.RoomInventoryService;
import com.hotel.backend.service.LegacyRoomDeparturePricing;
import com.hotel.backend.service.CustomerProfileClaimService;
import com.hotel.backend.service.PaymentRefundService;
import com.hotel.backend.service.RefundRecipientService;
import com.hotel.backend.service.StayWindowValidationService;
import com.hotel.backend.service.CashierShiftService;
import com.hotel.backend.service.FinancialJournalService;
import com.hotel.backend.util.PaymentUtil;
import com.hotel.backend.util.EmailFormatValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Slf4j(topic = "RESERVATION_SERVICE")
@Service
@RequiredArgsConstructor
public class ReservationServiceImpl implements ReservationService {
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.hotel.backend.service.StaySettlementService settlements;

    private final ReservationRepository          reservationRepository;
    private final ReservationRoomTypeRepository  reservationRoomTypeRepository;
    private final ReservationRoomRepository      reservationRoomRepository;
    private final RoomHoldRepository             roomHoldRepository;
    private final RoomTypeRepository             roomTypeRepository;
    private final UserRepository                 userRepository;
    private final RoomRepository                 roomRepository;
    private final GuestRepository                guestRepository;
    private final PaymentTransactionRepository   paymentTransactionRepository;
    private final ApplicationEventPublisher      eventPublisher;
    private final PricingService                 pricingService;
    private final ReservationAuditService        auditService;
    private final CustomerProfileClaimService    customerProfileClaimService;
    private final PaymentRefundService           paymentRefundService;
    private final com.hotel.backend.service.ReservationCancellationService cancellationService;
    private final RefundRecipientService         refundRecipientService;
    private final ReservationResponseAssembler   responseAssembler;
    private final ReservationInvoiceSnapshotService invoiceSnapshotService;
    private final LegacyRoomDeparturePricing legacyDeparturePricing;
    private final ReservationCustomerProfileService customerProfileService;
    private final ReservationAddOnService reservationAddOnService;
    private final PricingQuoteCommitmentService pricingQuoteCommitmentService;
    private final ReservationRateSnapshotService rateSnapshotService;
    private final PricingV2LifecycleService pricingV2LifecycleService;
    private final WalkInPricingService walkInPricingService;
    private final AvailabilityPricingService availabilityPricingService;
    private final RoomInventoryService roomInventoryService;
    private final StayWindowValidationService stayWindowValidationService;
    private final CashierShiftService cashierShiftService;
    private final FinancialJournalService financialJournalService;

    @Value("${app.reservation.no-show-grace-minutes:360}")
    private long noShowGraceMinutes;
    // ─────────────────────────────────────────────────────────────────────────
    // Tạo đặt phòng
    // ─────────────────────────────────────────────────────────────────────────
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse createReservation(User currentUser, CreateReservationRequest request) {
        return createReservation(currentUser, request, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse createReservation(
            User currentUser,
            CreateReservationRequest request,
            String deterministicGuestToken) {
        log.info("createReservation: userId={} checkIn={} checkOut={}",
                currentUser != null ? currentUser.getId() : null, request.getCheckIn(), request.getCheckOut());

        // 1. Validate ngày
        validateFutureDates(request.getCheckIn(), request.getCheckOut());
        validateReservationRequest(request.getGuestCount(), request.getRoomTypes());

        CustomerProfile customerProfile = currentUser != null
                ? customerProfileService.findOrCreateOnlineCustomerProfile(currentUser)
                : customerProfileService.resolveGuestOnlineCustomerProfile(request.getCustomer());
        String guestToken = currentUser == null
                ? resolveGuestToken(deterministicGuestToken)
                : null;


        // 3. Check availability + tính tiền cho từng room type
        BigDecimal totalAmount = BigDecimal.ZERO;
        int totalCapacity = 0;
        boolean pricingV2Requested =
                pricingQuoteCommitmentService.requestsV2(request);
        PricingQuoteCommitmentService.Commitment pricingCommitment = null;
        WalkInPricingService.Calculation directPricingCalculation = null;

        List<RoomTypeWithPrice> roomTypeWithPrices = new ArrayList<>();

        List<RoomTypeItemRequest> roomTypeRequests = request.getRoomTypes().stream()
                .sorted(Comparator.comparing(RoomTypeItemRequest::getRoomTypeId))
                .toList();

        Map<Long, RoomType> lockedRoomTypes = new LinkedHashMap<>();
        if (pricingV2Requested) {
            for (RoomTypeItemRequest item : roomTypeRequests) {
                RoomType roomType = roomTypeRepository
                        .findByIdForUpdate(item.getRoomTypeId())
                        .orElseThrow(() -> new AppException(
                                ErrorCode.ROOM_TYPE_NOT_FOUND));
                requireSellableRoomType(roomType);
                lockedRoomTypes.put(roomType.getId(), roomType);
            }
            pricingCommitment = pricingQuoteCommitmentService
                    .validateForReservation(request, lockedRoomTypes);
            for (PricingQuoteCommitmentService.CommittedLine line
                    : pricingCommitment.lines()) {
                checkAvailabilityOrThrow(
                        line.roomType(),
                        line.quantity(),
                        request.getCheckIn(),
                        pricingCommitment.inventoryProtectedUntil(),
                        null);
                totalCapacity += roomCapacity(line.roomType()) * line.quantity();
                roomTypeWithPrices.add(new RoomTypeWithPrice(
                        line.roomType(),
                        line.quantity(),
                        line.breakdown().roomChargePerRoom(),
                        line.breakdown().lineTotalBeforeServices(),
                        line.lineGuestCount(),
                        line.breakdown().roomCharge(),
                        line.breakdown().appliedPackage()));
            }
            totalAmount = pricingCommitment.totalAmount();
        } else {
            pricingQuoteCommitmentService
                    .validateLegacyReservationAllowed();
            for (RoomTypeItemRequest item : roomTypeRequests) {
                RoomType roomType = roomTypeRepository
                        .findByIdForUpdate(item.getRoomTypeId())
                        .orElseThrow(() -> new AppException(
                                ErrorCode.ROOM_TYPE_NOT_FOUND));
                requireSellableRoomType(roomType);
                lockedRoomTypes.put(roomType.getId(), roomType);
            }
            directPricingCalculation = walkInPricingService
                    .calculateIfEligible(
                            request.getCheckIn(),
                            request.getCheckOut(),
                            request.getGuestCount(),
                            roomTypeRequests.stream()
                                    .map(item -> new WalkInPricingService.LineInput(
                                            lockedRoomTypes.get(item.getRoomTypeId()),
                                            item.getQuantity(),
                                            item.getLineGuestCount(),
                                            item.getQuantity()))
                                    .toList())
                    .orElseThrow(() -> new AppException(
                            ErrorCode.PRICING_ENGINE_DISABLED,
                            "Bảng giá giờ/đêm/ngày chưa được bật đầy đủ"));
            for (WalkInPricingService.CalculatedLine line
                    : directPricingCalculation.lines()) {
                checkAvailabilityOrThrow(
                        line.roomType(),
                        line.quantity(),
                        request.getCheckIn(),
                        directPricingCalculation.inventoryProtectedUntil(),
                        null);
                totalCapacity += roomCapacity(line.roomType()) * line.quantity();
                roomTypeWithPrices.add(new RoomTypeWithPrice(
                        line.roomType(),
                        line.quantity(),
                        line.breakdown().roomChargePerRoom(),
                        line.breakdown().lineTotalBeforeServices(),
                        line.lineGuestCount(),
                        line.breakdown().roomCharge(),
                        line.breakdown().appliedPackage()));
            }
            totalAmount = directPricingCalculation.totalBeforeServices();
        }

        validateCapacity(request.getGuestCount(), totalCapacity);

        ReservationAddOnService.BookingQuote bookingServices =
                pricingCommitment != null
                        ? pricingCommitment.bookingServices()
                        : reservationAddOnService.quoteBookingTimeForPackageCycles(
                                request.getServices(),
                                request.getGuestCount(),
                                Objects.requireNonNull(directPricingCalculation)
                                        .packageCycles());
        if (pricingCommitment == null) {
            totalAmount = totalAmount.add(bookingServices.totalAmount());
        }

        PaymentPlan paymentPlan = request.getPaymentPlan() != null
                ? request.getPaymentPlan() : PaymentPlan.DEPOSIT_50;
        if (!List.of(PaymentPlan.DEPOSIT_50, PaymentPlan.PREPAY_100).contains(paymentPlan)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Đặt phòng online chỉ hỗ trợ cọc 50% hoặc thanh toán toàn bộ 100%");
        }
        BigDecimal requiredInitialPayment = paymentPlan == PaymentPlan.PREPAY_100
                ? totalAmount
                : totalAmount.multiply(BigDecimal.valueOf(0.5))
                        .setScale(0, RoundingMode.CEILING);

        // 4. Tạo Reservation
        Reservation reservation = Reservation.builder()
                .reservationCode(generateCode())
                .guestToken(guestToken)
                .customerProfile(customerProfile)
                .checkIn(request.getCheckIn())
                .checkOut(request.getCheckOut())
                .pricingVersion(PricingAlgorithmVersion.MOTEL_PACKAGE_V2)
                .displayPackageSummary(pricingCommitment != null
                        ? pricingCommitment.displayPackage()
                        : directPricingCalculation.displayPackage())
                .inventoryProtectedUntil(pricingCommitment != null
                        ? pricingCommitment.inventoryProtectedUntil()
                        : directPricingCalculation.inventoryProtectedUntil())
                .totalAmount(totalAmount)
                .paymentPlan(paymentPlan)
                .requiredInitialPayment(requiredInitialPayment)
                .guestCount(request.getGuestCount())
                .note(request.getNote())
                .status(ReservationStatus.PAYMENT_PENDING)
                .build();
        reservationRepository.save(reservation);
        reservationAddOnService.attachBookingTime(
                reservation, bookingServices, currentUser);

        // 5. Chỉ tạo chi tiết phòng. RoomHold chỉ được tạo khi khách mở QR
        // thanh toán, tránh khóa tồn kho khi khách mới điền xong biểu mẫu.
        Map<Long, ReservationRoomType> savedReservationLines =
                new LinkedHashMap<>();

        for (RoomTypeWithPrice item : roomTypeWithPrices) {
            ReservationRoomType rrt = ReservationRoomType.builder()
                    .reservation(reservation)
                    .roomType(item.roomType())
                    .quantity(item.quantity())
                    .roomPrice(item.price())
                    .subtotal(item.subtotal())
                    .lineGuestCount(item.lineGuestCount())
                    .minimumCommittedRoomCharge(
                            item.minimumCommittedRoomCharge())
                    .maxPackageReached(item.maxPackageReached())
                    .build();
            reservationRoomTypeRepository.save(rrt);
            savedReservationLines.put(item.roomType().getId(), rrt);

            // ReservationRoom placeholder (1 row per unit, room chưa assign)
            for (int i = 0; i < item.quantity(); i++) {
                ReservationRoom rr = ReservationRoom.builder()
                        .reservationRoomType(rrt)
                        .status(AssignStatus.PENDING_ASSIGN)
                        .build();
                reservationRoomRepository.save(rr);
            }

        }

        if (pricingCommitment != null) {
            rateSnapshotService.createCommitmentSnapshots(
                    reservation, savedReservationLines, pricingCommitment);
            pricingQuoteCommitmentService.recordCommitment(
                    pricingCommitment, reservation);
        } else {
            rateSnapshotService.createWalkInSnapshots(
                    reservation,
                    savedReservationLines,
                    Objects.requireNonNull(directPricingCalculation),
                    bookingServices.totalAmount());
        }

        log.info("Reservation created: code={} total={}", reservation.getReservationCode(), totalAmount);
        ReservationResponse response =
                responseAssembler.withRoomTypeDetails(reservation);
        response.setGuestToken(guestToken);
        return responseAssembler.applyRefundSummary(response);
    }

    private String resolveGuestToken(String deterministicGuestToken) {
        if (!hasText(deterministicGuestToken)) {
            return generateGuestToken();
        }
        String normalized = deterministicGuestToken.trim();
        if (normalized.length() > 64) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Guest reservation token không hợp lệ");
        }
        return normalized;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void activatePaymentHolds(Long reservationId, LocalDateTime expiresAt) {
        LocalDateTime now = PaymentUtil.hotelNow();
        if (expiresAt == null || !expiresAt.isAfter(now)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Thời hạn giữ phòng cho mã QR không hợp lệ");
        }

        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        if (reservation.getStatus() != ReservationStatus.PAYMENT_PENDING) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ phiên đang chờ đặt cọc mới được tạo giữ phòng thanh toán");
        }

        List<ReservationRoomType> items = reservationRoomTypeRepository
                .findDetailsByReservationId(reservation.getId());
        if (items.isEmpty()) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Phiên đặt phòng không có loại phòng để giữ");
        }

        // Khóa RoomType theo thứ tự ổn định rồi kiểm tra lại tồn kho ngay tại
        // thời điểm phát hành QR. Hai khách cùng chọn phòng vẫn có thể nhập form,
        // nhưng chỉ QR được tạo trước mới giành được suất cuối cùng.
        for (ReservationRoomType item : items) {
            RoomType lockedRoomType = roomTypeRepository.findByIdForUpdate(item.getRoomType().getId())
                    .orElseThrow(() -> new AppException(ErrorCode.ROOM_TYPE_NOT_FOUND));
            checkAvailabilityOrThrow(
                    lockedRoomType,
                    item.getQuantity(),
                    reservation.getCheckIn(),
                    availabilityEnd(reservation),
                    reservation.getId());
        }

        for (ReservationRoomType item : items) {
            RoomHold hold = item.getRoomHold();
            if (hold == null) {
                hold = RoomHold.builder()
                        .reservationRoomType(item)
                        .expiresAt(expiresAt)
                        .status(HoldStatus.ACTIVE)
                        .build();
                item.setRoomHold(hold);
            } else {
                hold.setExpiresAt(expiresAt);
                hold.setStatus(HoldStatus.ACTIVE);
            }
            roomHoldRepository.save(hold);
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void convertHoldsAfterPayment(Long reservationId) {
        // Payment completion and hold expiry both lock the reservation aggregate
        // before mutating its holds.
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));

        if (reservation.getStatus() != ReservationStatus.PAYMENT_PENDING) {
            log.info("Reservation {} không còn PAYMENT_PENDING, bỏ qua hoàn tất thanh toán cọc", reservationId);
            return;
        }

        List<ReservationRoomType> items = reservationRoomTypeRepository
                .findDetailsByReservationId(reservation.getId());
        boolean holdsAreValid = !items.isEmpty()
                && items.stream().allMatch(rrt -> {
                    RoomHold hold = rrt.getRoomHold();
                    return hold != null
                            && hold.getStatus() == HoldStatus.ACTIVE
                            && hold.getExpiresAt().isAfter(PaymentUtil.hotelNow());
                });
        if (!holdsAreValid) {
            throw new AppException(ErrorCode.ROOM_HOLD_EXPIRED);
        }

        items.forEach(rrt -> {
            RoomHold hold = rrt.getRoomHold();
            if (hold != null && hold.getStatus() == HoldStatus.ACTIVE) {
                hold.setStatus(HoldStatus.CONVERTED);
                roomHoldRepository.save(hold);
                log.info("RoomHold {} chuyển sang CONVERTED sau khi thanh toán thành công", hold.getId());
            }
        });

        // Thanh toán cọc chỉ hoàn tất bước tạo đơn. Staff vẫn phải xác nhận đơn sau đó.
        reservation.setStatus(ReservationStatus.DRAFT);
        reservationRepository.save(reservation);
        notifyGuestOfDeposit(reservation);
        log.info("Reservation {} chuyển sang DRAFT sau khi thanh toán thành công, chờ staff xác nhận", reservationId);
    }

    private void notifyGuestOfDeposit(Reservation reservation) {
        if (reservation.getGuestToken() != null && reservation.getCustomerProfile() != null) {
            eventPublisher.publishEvent(new GuestBookingCreatedEvent(
                    reservation.getId(),
                    reservation.getCustomerProfile().getEmail(),
                    reservation.getGuestToken()));
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void cancelForPaymentFailure(Long reservationId, String reasonCode, String message) {
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        if (reservation.getStatus() != ReservationStatus.PAYMENT_PENDING) {
            return;
        }
        releaseReservationHolds(reservation);
        reservation.setStatusBeforeCancellation(null);
        reservation.setCancellationFee(BigDecimal.ZERO);
        reservation.setRefundableAmount(BigDecimal.ZERO);
        String normalizedCode = hasText(reasonCode) ? reasonCode.trim() : "PAYMENT_FAILURE";
        String normalizedMessage = hasText(message) ? message.trim() : normalizedCode;
        reservation.setCancellationReason(normalizedCode + ": " + normalizedMessage);
        reservation.setCancellationReasonCode(normalizedCode);
        reservation.setLastActivityAt(LocalDateTime.now());
        reservation.setStatus(ReservationStatus.CANCELLED);
        reservationRepository.save(reservation);
        auditService.recordSystem(
                reservation,
                "RESERVATION",
                String.valueOf(reservationId),
                ReservationAuditAction.CANCEL,
                "Tự động hủy do payment không được chấp nhận: " + normalizedCode,
                Map.of("status", ReservationStatus.PAYMENT_PENDING.name()),
                Map.of("status", ReservationStatus.CANCELLED.name()),
                Map.of("reasonCode", normalizedCode),
                UUID.randomUUID().toString(),
                "PAYMENT_FAILURE_CANCELLED:" + reservationId + ":" + normalizedCode);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean recoverOnTimeDepositPayment(
            Long reservationId,
            String paymentId,
            Instant providerOccurredAt) {
        if (reservationId == null || paymentId == null || providerOccurredAt == null) return false;
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        if (reservation.getStatus() != ReservationStatus.CANCELLED
                || !"PAYMENT_SESSION_EXPIRED".equals(reservation.getCancellationReasonCode())) {
            return false;
        }
        PaymentTransaction payment = paymentTransactionRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                        "Không tìm thấy payment cần khôi phục"));
        if (payment.getPurpose() != PaymentPurpose.DEPOSIT
                || payment.getStatus() != PaymentStatus.CANCELLED
                || (payment.getExpiresAtUtc() == null && payment.getExpiresAt() == null)) {
            return false;
        }
        Instant createdAt = payment.getCreatedAt() != null
                ? payment.getCreatedAt().atZone(PaymentUtil.HOTEL_ZONE).toInstant()
                : null;
        Instant expiresAt = payment.effectiveExpiryUtc();
        if ((createdAt != null && providerOccurredAt.isBefore(createdAt.truncatedTo(java.time.temporal.ChronoUnit.SECONDS)))
                || !providerOccurredAt.isBefore(expiresAt)) {
            return false;
        }

        List<ReservationRoomType> items = reservationRoomTypeRepository
                .findDetailsByReservationId(reservationId);
        if (items.isEmpty()) return false;
        // Lock all RoomTypes in deterministic order before checking availability.
        for (ReservationRoomType item : items.stream()
                .sorted(Comparator.comparing(item -> item.getRoomType().getId()))
                .toList()) {
            RoomType roomType = roomTypeRepository.findByIdForUpdate(item.getRoomType().getId())
                    .orElseThrow(() -> new AppException(ErrorCode.ROOM_TYPE_NOT_FOUND));
            if (!hasAvailability(roomType, item.getQuantity(), reservation.getCheckIn(),
                    availabilityEnd(reservation), reservationId)) {
                return false;
            }
        }
        roomHoldRepository.findByReservationIdForUpdate(reservationId);
        // A rejected recovery is committed alongside the refund. Validate every hold first.
        for (ReservationRoomType item : items) {
            RoomHold hold = item.getRoomHold();
            if (hold == null || (hold.getStatus() != HoldStatus.EXPIRED
                    && hold.getStatus() != HoldStatus.ACTIVE && hold.getStatus() != HoldStatus.CONVERTED)) {
                return false;
            }
        }
        for (ReservationRoomType item : items) {
            RoomHold hold = item.getRoomHold();
            if (hold.getStatus() == HoldStatus.EXPIRED || hold.getStatus() == HoldStatus.ACTIVE) {
                hold.setStatus(HoldStatus.CONVERTED);
                roomHoldRepository.save(hold);
            }
        }
        reservation.setStatus(ReservationStatus.DRAFT);
        reservation.setStatusBeforeCancellation(null);
        reservation.setCancellationReasonCode("RECOVERED_ON_TIME_PAYMENT");
        reservation.setCancellationReason(null);
        reservation.setCancellationFee(BigDecimal.ZERO);
        reservation.setRefundableAmount(BigDecimal.ZERO);
        reservation.setLastActivityAt(LocalDateTime.now());
        reservationRepository.save(reservation);
        notifyGuestOfDeposit(reservation);
        auditService.record(reservation, ReservationAuditAction.RECOVERED_ON_TIME_PAYMENT,
                "providerOccurredAt=" + providerOccurredAt);
        return true;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Tạo đặt phòng vãng lai (staff tạo hộ, check-in trực tiếp — bỏ qua DRAFT/Hold/Payment)
    // ─────────────────────────────────────────────────────────────────────────
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse createWalkInReservation(CreateWalkInReservationRequest request) {
        LocalDateTime actualCheckIn = LocalDateTime.now();
        log.info("createWalkInReservation: customerProfileId={} actualCheckIn={} expectedCheckOut={}",
                request.getCustomerProfileId(), actualCheckIn, request.getCheckOut());

        validateInterval(actualCheckIn, request.getCheckOut());
        validateReservationRequest(request.getGuestCount(), request.getRoomTypes());

        CustomerProfile customerProfile = customerProfileService.resolveWalkInCustomerProfile(request);

        BigDecimal totalAmount;
        int totalCapacity = 0;

        List<RoomTypeWithPrice> roomTypeWithPrices = new ArrayList<>();

        List<RoomTypeItemRequest> roomTypeRequests = request.getRoomTypes().stream()
                .sorted(Comparator.comparing(RoomTypeItemRequest::getRoomTypeId))
                .toList();

        Map<Long, RoomType> lockedRoomTypes = new LinkedHashMap<>();
        for (RoomTypeItemRequest item : roomTypeRequests) {
            RoomType roomType = roomTypeRepository.findByIdForUpdate(item.getRoomTypeId())
                    .orElseThrow(() -> new AppException(ErrorCode.ROOM_TYPE_NOT_FOUND));
            requireSellableRoomType(roomType);
            lockedRoomTypes.put(roomType.getId(), roomType);
            totalCapacity += roomCapacity(roomType) * item.getQuantity();
        }
        validateCapacity(request.getGuestCount(), totalCapacity);

        WalkInPricingService.Calculation pricingCalculation =
                walkInPricingService.calculateIfEligible(
                                actualCheckIn,
                                request.getCheckOut(),
                                request.getGuestCount(),
                                roomTypeRequests.stream()
                                        .map(item -> new WalkInPricingService.LineInput(
                                                lockedRoomTypes.get(
                                                        item.getRoomTypeId()),
                                                item.getQuantity(),
                                                item.getLineGuestCount(),
                                                0))
                                        .toList())
                        .orElseThrow(() -> new AppException(
                                ErrorCode.PRICING_ENGINE_DISABLED,
                                "Bảng giá giờ/đêm/ngày chưa được bật đầy đủ"));
        for (WalkInPricingService.CalculatedLine line
                : pricingCalculation.lines()) {
            checkAvailabilityOrThrow(
                    line.roomType(),
                    line.quantity(),
                    actualCheckIn,
                    pricingCalculation.inventoryProtectedUntil(),
                    null);
            roomTypeWithPrices.add(new RoomTypeWithPrice(
                    line.roomType(),
                    line.quantity(),
                    line.breakdown().roomChargePerRoom(),
                    line.breakdown().lineTotalBeforeServices(),
                    line.lineGuestCount(),
                    line.breakdown().roomCharge(),
                    line.breakdown().appliedPackage()));
        }
        totalAmount = pricingCalculation.totalBeforeServices();

        ReservationAddOnService.BookingQuote bookingServices =
                reservationAddOnService.quoteBookingTimeForPackageCycles(
                        request.getServices(),
                        request.getGuestCount(),
                        pricingCalculation.packageCycles());
        totalAmount = totalAmount.add(bookingServices.totalAmount());

        // Tạo Reservation — đi thẳng CONFIRMED, không qua DRAFT/Hold/Payment
        Reservation reservation = Reservation.builder()
                .reservationCode(generateCode())
                .customerProfile(customerProfile)
                .checkIn(actualCheckIn)
                .checkOut(request.getCheckOut())
                .pricingVersion(PricingAlgorithmVersion.MOTEL_PACKAGE_V2)
                .displayPackageSummary(pricingCalculation.displayPackage())
                .inventoryProtectedUntil(
                        pricingCalculation.inventoryProtectedUntil())
                .totalAmount(totalAmount)
                .paymentPlan(PaymentPlan.PAY_AT_HOTEL)
                .requiredInitialPayment(BigDecimal.ZERO)
                .guestCount(request.getGuestCount())
                .note(request.getNote())
                .status(ReservationStatus.CONFIRMED)
                .build();
        reservationRepository.save(reservation);
        reservationAddOnService.attachBookingTime(
                reservation, bookingServices, null);

        // Tạo ReservationRoomType + ReservationRoom (placeholder) — KHÔNG tạo RoomHold
        Map<Long, ReservationRoomType> savedReservationLines =
                new LinkedHashMap<>();

        for (RoomTypeWithPrice item : roomTypeWithPrices) {
            ReservationRoomType rrt = ReservationRoomType.builder()
                    .reservation(reservation)
                    .roomType(item.roomType())
                    .quantity(item.quantity())
                     .roomPrice(item.price())
                     .subtotal(item.subtotal())
                     .lineGuestCount(item.lineGuestCount())
                     .minimumCommittedRoomCharge(
                             item.minimumCommittedRoomCharge())
                     .maxPackageReached(item.maxPackageReached())
                     .build();
            reservationRoomTypeRepository.save(rrt);
            savedReservationLines.put(item.roomType().getId(), rrt);

            for (int i = 0; i < item.quantity(); i++) {
                ReservationRoom rr = ReservationRoom.builder()
                        .reservationRoomType(rrt)
                        .status(AssignStatus.PENDING_ASSIGN)
                        .build();
                reservationRoomRepository.save(rr);
            }

        }

        rateSnapshotService.createWalkInSnapshots(
                reservation,
                savedReservationLines,
                pricingCalculation,
                bookingServices.totalAmount());

        log.info("Walk-in reservation created & confirmed: code={} total={}",
                reservation.getReservationCode(), totalAmount);
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    /**
     * Compatibility-v2 walk-in aggregate. Reservation, concrete room
     * assignments, guests, CHECKED_IN transition and optional CASH receipt are
     * committed together. A SEPAY session is intentionally created by the
     * controller only after this transaction returns and commits.
     */
    private record WalkInPlan(
            LocalDateTime actualCheckIn,
            Map<Long, RoomType> lockedRoomTypes,
            Map<Long, Room> lockedRooms,
            Map<Long, List<AssignRoomRequest>> assignmentsByRoomType,
            Map<Long, WalkInPriceOverrideRequest> priceOverrides,
            WalkInPricingService.Calculation pricingCalculation,
            Map<Long, BigDecimal> priceByRoomType,
            Map<Long, BigDecimal> systemPriceByRoomType,
            Map<Long, WalkInPricingService.CalculatedLine> calculatedLineByRoomType,
            ReservationAddOnService.BookingQuote bookingServices,
            int submittedGuestCount,
            BigDecimal totalAmount,
            long remainingAmount) {}

    // Both paths validate the same rooms and rates in the same lock order.
    // No guest, reservation, hold or payment is persisted while quoting.
    private WalkInPlan prepareWalkIn(CreateWalkInCheckedInRequest request, User currentUser) {
        if (currentUser == null
                || !List.of(UserType.ADMIN, UserType.STAFF).contains(currentUser.getType())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ Staff/Admin được tạo walk-in");
        }

        validateWalkInInputDetails(request);

        LocalDateTime actualCheckIn = LocalDateTime.now();
        validateInterval(actualCheckIn, request.getCheckOut());
        if (request.getRooms() == null || request.getRooms().isEmpty()) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Phải chọn ít nhất một phòng vật lý");
        }

        List<AssignRoomRequest> assignments = request.getRooms().stream()
                .sorted(Comparator.comparing(AssignRoomRequest::getRoomId))
                .toList();
        Set<Long> requestedRoomIds = new HashSet<>();
        for (AssignRoomRequest assignment : assignments) {
            if (assignment.getRoomId() == null || !requestedRoomIds.add(assignment.getRoomId())) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        "Danh sách walk-in có phòng trùng hoặc thiếu roomId");
            }
        }

        // Discover RoomType IDs without taking Room locks, then follow the
        // canonical lock order: RoomType ascending -> Room ascending.
        Map<Long, Long> typeByRoom = new HashMap<>();
        for (var key : roomRepository.findAssignmentKeys(requestedRoomIds)) {
            if (key.getTypeId() == null) throw new AppException(ErrorCode.ROOM_WRONG_TYPE);
            typeByRoom.put(key.getRoomId(), key.getTypeId());
        }
        if (!typeByRoom.keySet().equals(requestedRoomIds)) {
            throw new AppException(ErrorCode.ROOM_NOT_FOUND);
        }

        Map<Long, RoomType> lockedRoomTypes = new LinkedHashMap<>();
        for (Long roomTypeId : typeByRoom.values().stream().distinct().sorted().toList()) {
            RoomType roomType = roomTypeRepository.findByIdForUpdate(roomTypeId)
                    .orElseThrow(() -> new AppException(ErrorCode.ROOM_TYPE_NOT_FOUND));
            requireSellableRoomType(roomType);
            lockedRoomTypes.put(roomTypeId, roomType);
        }

        Map<Long, Room> lockedRooms = new LinkedHashMap<>();
        for (Long roomId : requestedRoomIds.stream().sorted().toList()) {
            Room room = roomRepository.findByIdForUpdate(roomId)
                    .orElseThrow(() -> new AppException(ErrorCode.ROOM_NOT_FOUND));
            Long roomTypeId = room.getRoomType() != null ? room.getRoomType().getId() : null;
            if (!typeByRoom.get(roomId).equals(roomTypeId)) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        "Hạng phòng đã thay đổi. Vui lòng tải lại danh sách phòng.");
            }
            if (!room.canReceiveGuest()) {
                throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE,
                        String.format("Phòng '%s' chưa sẵn sàng để nhận khách", room.getRoomName()));
            }
            if (reservationRoomRepository.existsByRoomIdAndStatusIn(
                    roomId, List.of(AssignStatus.ASSIGNED, AssignStatus.CHECKED_IN))) {
                throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE,
                        String.format("Phòng '%s' đã được gán cho reservation khác", room.getRoomName()));
            }
            lockedRooms.put(roomId, room);
        }

        int selectedRoomCapacity = lockedRooms.values().stream()
                .mapToInt(room -> roomCapacity(room.getRoomType()))
                .sum();
        validateCapacity(request.getGuestCount(), selectedRoomCapacity);

        int submittedGuestCount = 0;
        Map<Long, List<AssignRoomRequest>> assignmentsByRoomType = new LinkedHashMap<>();
        for (AssignRoomRequest assignment : assignments) {
            List<GuestRequest> guests = assignment.getGuests();
            if (guests == null || guests.isEmpty()) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        "Mỗi phòng walk-in phải có ít nhất một khách");
            }
            long primaryCount = guests.stream()
                    .filter(guest -> Boolean.TRUE.equals(guest.getIsPrimary()))
                    .count();
            if (primaryCount == 0) {
                throw new AppException(ErrorCode.GUEST_PRIMARY_REQUIRED);
            }
            if (primaryCount > 1) {
                throw new AppException(ErrorCode.GUEST_MULTIPLE_PRIMARY);
            }

            Room room = lockedRooms.get(assignment.getRoomId());
            if (guests.size() > roomCapacity(room.getRoomType())) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        String.format("Số khách vượt sức chứa phòng '%s'", room.getRoomName()));
            }
            submittedGuestCount += guests.size();
            assignmentsByRoomType
                    .computeIfAbsent(room.getRoomType().getId(), ignored -> new ArrayList<>())
                    .add(assignment);
        }
        if (submittedGuestCount > request.getGuestCount()) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    String.format("Walk-in khai báo tối đa %d khách nhưng danh sách phòng có %d khách",
                            request.getGuestCount(), submittedGuestCount));
        }

        Map<Long, WalkInPriceOverrideRequest> priceOverrides = new LinkedHashMap<>();
        if (request.getPriceOverrides() != null) {
            for (WalkInPriceOverrideRequest override : request.getPriceOverrides()) {
                if (!lockedRoomTypes.containsKey(override.getRoomTypeId())) {
                    throw new AppException(ErrorCode.INVALID_REQUEST,
                            "Chỉ được thay giá cho loại phòng đã chọn trong walk-in");
                }
                if (priceOverrides.putIfAbsent(override.getRoomTypeId(), override) != null) {
                    throw new AppException(ErrorCode.INVALID_REQUEST,
                            "Mỗi loại phòng chỉ được khai báo một mức giá thay thế");
                }
            }
        }

        WalkInPricingService.Calculation pricingCalculation =
                walkInPricingService.calculateIfEligible(
                                actualCheckIn,
                                request.getCheckOut(),
                                request.getGuestCount(),
                                assignmentsByRoomType.entrySet().stream()
                                        .map(entry ->
                                                new WalkInPricingService.LineInput(
                                                        lockedRoomTypes.get(
                                                                entry.getKey()),
                                                        entry.getValue().size(),
                                                        null,
                                                        entry.getValue().stream()
                                                                .map(AssignRoomRequest::getGuests)
                                                                .filter(Objects::nonNull)
                                                                .mapToInt(List::size)
                                                                .sum()))
                                        .toList())
                        .orElseThrow(() -> new AppException(
                                ErrorCode.PRICING_ENGINE_DISABLED,
                                "Bảng giá giờ/đêm/ngày chưa được bật đầy đủ"));

        BigDecimal totalAmount;
        Map<Long, BigDecimal> priceByRoomType = new LinkedHashMap<>();
        Map<Long, BigDecimal> systemPriceByRoomType = new LinkedHashMap<>();
        Map<Long, WalkInPricingService.CalculatedLine>
                calculatedLineByRoomType = new LinkedHashMap<>();
        totalAmount = pricingCalculation.totalBeforeServices();
        for (WalkInPricingService.CalculatedLine line
                : pricingCalculation.lines()) {
            checkAvailabilityOrThrow(
                    line.roomType(),
                    line.quantity(),
                    actualCheckIn,
                    pricingCalculation.inventoryProtectedUntil(),
                    null);
            calculatedLineByRoomType.put(
                    line.roomType().getId(), line);
            BigDecimal systemPrice = line.breakdown().roomChargePerRoom();
            systemPriceByRoomType.put(line.roomType().getId(), systemPrice);
            WalkInPriceOverrideRequest override =
                    priceOverrides.get(line.roomType().getId());
            BigDecimal appliedPrice = override != null
                    ? override.getNewUnitPrice()
                    : systemPrice;
            priceByRoomType.put(line.roomType().getId(), appliedPrice);
            if (override != null && systemPrice.compareTo(appliedPrice) != 0) {
                totalAmount = totalAmount
                        .subtract(line.breakdown().roomCharge())
                        .add(appliedPrice.multiply(
                                BigDecimal.valueOf(line.quantity())));
            }
        }

        ReservationAddOnService.BookingQuote bookingServices =
                reservationAddOnService.quoteBookingTimeForPackageCycles(
                        request.getServices(),
                        request.getGuestCount(),
                        pricingCalculation.packageCycles());
        totalAmount = totalAmount.add(bookingServices.totalAmount());

        long remainingAmount = totalAmount.setScale(0, RoundingMode.CEILING).longValueExact();
        return new WalkInPlan(actualCheckIn, lockedRoomTypes, lockedRooms, assignmentsByRoomType,
                priceOverrides, pricingCalculation, priceByRoomType, systemPriceByRoomType,
                calculatedLineByRoomType, bookingServices, submittedGuestCount, totalAmount, remainingAmount);
    }

    @Override
    @Transactional
    public WalkInQuote quoteWalkIn(CreateWalkInCheckedInRequest request, User currentUser) {
        WalkInPlan plan = prepareWalkIn(request, currentUser);
        var shift = cashierShiftService.current(currentUser);
        return new WalkInQuote(plan.remainingAmount(), shift == null ? 0L : shift.id(), currentUser.getId());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public WalkInReservationResponse createWalkInCheckedIn(
            CreateWalkInCheckedInRequest request,
            User currentUser,
            String ipAddress) {
        WalkInPlan plan = prepareWalkIn(request, currentUser);
        long remainingAmount = plan.remainingAmount();
        Guest cashPayer = null;
        if (request.getPaymentOption() == WalkInPaymentOption.CASH) {
            if (request.getPaymentAmount() == null || request.getExpectedTotal() == null
                    || request.getExpectedOperatorId() == null || request.getExpectedShiftId() == null) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        "Hãy tải lại báo giá và xác nhận số tiền mặt thực nhận trước khi nhận phòng.");
            }
            if (!Objects.equals(request.getExpectedOperatorId(), currentUser.getId())
                    || request.getExpectedTotal() != remainingAmount) {
                throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                        "Tổng tiền hoặc người thu đã thay đổi. Hãy kiểm tra lại trước khi nhận phòng.");
            }
        }
        Long paymentAmount = null;
        if (request.getPaymentOption() != WalkInPaymentOption.UNPAID) {
            paymentAmount = request.getPaymentAmount() != null
                    ? request.getPaymentAmount() : remainingAmount;
            if (paymentAmount <= 0 || paymentAmount > remainingAmount) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        String.format("Số tiền walk-in phải từ 1 đến %,d VND", remainingAmount));
            }
        }

        CustomerProfile customerProfile = customerProfileService.resolveWalkInCustomerProfile(
                request.getCustomerProfileId(), request.getCustomer());
        Reservation reservation = Reservation.builder()
                .reservationCode(generateCode())
                .customerProfile(customerProfile)
                .checkIn(plan.actualCheckIn())
                .checkOut(request.getCheckOut())
                .actualCheckIn(plan.actualCheckIn())
                .pricingVersion(plan.priceOverrides().isEmpty()
                        ? PricingAlgorithmVersion.MOTEL_PACKAGE_V2
                        : PricingAlgorithmVersion.LEGACY_V1)
                .displayPackageSummary(plan.priceOverrides().isEmpty()
                        ? plan.pricingCalculation().displayPackage()
                        : null)
                .inventoryProtectedUntil(plan.priceOverrides().isEmpty()
                        ? plan.pricingCalculation().inventoryProtectedUntil()
                        : null)
                .totalAmount(plan.totalAmount())
                .paymentPlan(PaymentPlan.PAY_AT_HOTEL)
                .requiredInitialPayment(BigDecimal.ZERO)
                .guestCount(request.getGuestCount())
                .note(request.getNote())
                .status(ReservationStatus.CHECKED_IN)
                .lastActivityAt(plan.actualCheckIn())
                .build();
        reservation = reservationRepository.save(reservation);
        reservationAddOnService.attachBookingTime(
                reservation, plan.bookingServices(), currentUser);

        Map<Long, ReservationRoomType> savedReservationLines =
                new LinkedHashMap<>();
        for (Map.Entry<Long, List<AssignRoomRequest>> entry : plan.assignmentsByRoomType().entrySet()) {
            RoomType roomType = plan.lockedRoomTypes().get(entry.getKey());
            BigDecimal price = plan.priceByRoomType().get(entry.getKey());
            WalkInPricingService.CalculatedLine calculatedLine =
                    plan.calculatedLineByRoomType().get(entry.getKey());
            BigDecimal subtotal = price
                    .multiply(BigDecimal.valueOf(entry.getValue().size()))
                    .add(calculatedLine.breakdown().extraGuestCharge());
            ReservationRoomType reservationRoomType = reservationRoomTypeRepository.save(
                    ReservationRoomType.builder()
                            .reservation(reservation)
                            .roomType(roomType)
                            .quantity(entry.getValue().size())
                            .roomPrice(price)
                            .subtotal(subtotal)
                            .lineGuestCount(calculatedLine.lineGuestCount())
                            .minimumCommittedRoomCharge(price.multiply(
                                    BigDecimal.valueOf(entry.getValue().size())))
                            .maxPackageReached(
                                    calculatedLine.breakdown().appliedPackage())
                            .build());
            savedReservationLines.put(
                    roomType.getId(), reservationRoomType);

            WalkInPriceOverrideRequest override = plan.priceOverrides().get(entry.getKey());
            BigDecimal systemPrice = plan.systemPriceByRoomType().get(entry.getKey());
            if (override != null && systemPrice.compareTo(price) != 0) {
                auditService.record(
                        reservation,
                        "RESERVATION_ROOM_TYPE",
                        String.valueOf(reservationRoomType.getId()),
                        ReservationAuditAction.PRICE_OVERRIDDEN,
                        "Thay giá walk-in cho " + roomType.getTypeName(),
                        Map.of(
                                "unitPrice", systemPrice,
                                "subtotal", systemPrice.multiply(BigDecimal.valueOf(entry.getValue().size()))),
                        Map.of(
                                "unitPrice", price,
                                "subtotal", price.multiply(BigDecimal.valueOf(entry.getValue().size()))),
                        Map.of(
                                "roomTypeId", roomType.getId(),
                                "roomTypeName", roomType.getTypeName(),
                                "quantity", entry.getValue().size(),
                                "reasonCode", override.getReasonCode().trim(),
                                "note", override.getNote().trim()),
                        "walk-in:" + reservation.getId(),
                        "PRICE_OVERRIDDEN:" + reservation.getId() + ":" + roomType.getId());
            }

            for (AssignRoomRequest assignment : entry.getValue()) {
                Room room = plan.lockedRooms().get(assignment.getRoomId());
                ensureRoomHasNoOverlappingAssignment(room, reservation);
                ReservationRoom reservationRoom = reservationRoomRepository.save(
                        ReservationRoom.builder()
                                .reservationRoomType(reservationRoomType)
                                .room(room)
                                .assignedBy(currentUser)
                                .status(AssignStatus.CHECKED_IN)
                                .build());
                for (GuestRequest guestRequest : assignment.getGuests()) {
                    Guest savedGuest = guestRepository.save(Guest.builder()
                            .reservationRoom(reservationRoom)
                            .fullName(guestRequest.getFullName())
                            .phone(guestRequest.getPhone())
                            .email(guestRequest.getEmail())
                            .idCardNumber(guestRequest.getIdCardNumber())
                            .idCardType(guestRequest.getIdCardType())
                            .dateOfBirth(guestRequest.getDateOfBirth())
                            .nationality(guestRequest.getNationality())
                            .isPrimary(guestRequest.getIsPrimary())
                            .build());
                    if (request.getPaymentOption() == WalkInPaymentOption.CASH && Boolean.TRUE.equals(guestRequest.getCashPayer())) {
                        if (cashPayer != null) throw new AppException(ErrorCode.INVALID_REQUEST,
                                "Chỉ chọn một người thực nộp cho biên nhận này.");
                        cashPayer = savedGuest;
                    }
                }
                room.setStatus(RoomStatus.CHECKED_IN);
                roomRepository.save(room);
            }
        }

        if (plan.priceOverrides().isEmpty()) {
            rateSnapshotService.createWalkInSnapshots(
                    reservation,
                    savedReservationLines,
                    plan.pricingCalculation(),
                    plan.bookingServices().totalAmount());
        }

        PaymentResponse paymentResponse = null;
        String paymentCreationStatus = "NOT_REQUESTED";
        if (request.getPaymentOption() == WalkInPaymentOption.CASH) {
            PaymentTransaction cashPayment = paymentTransactionRepository.saveAndFlush(
                    PaymentTransaction.builder()
                            .reservation(reservation)
                            .txnRef(PaymentUtil.generateTxnRef("CASH-WALKIN-" + reservation.getId()))
                            .provider(PaymentProvider.CASH)
                            .purpose(PaymentPurpose.WALK_IN)
                            .cashOrigin(CashOrigin.confirmed(cashPayer, request.getExternalCashPayer(),
                                    currentUser.getId(), request.getExpectedShiftId()))
                            .status(PaymentStatus.SUCCESS)
                            .amount(paymentAmount)
                            .expectedAmount(paymentAmount)
                            .receivedAmount(paymentAmount)
                            .acceptedAmount(paymentAmount)
                            .refundRequiredAmount(0L)
                            .currency("VND")
                            .orderInfo("Thu tiền mặt walk-in " + reservation.getReservationCode())
                            .ipAddress(ipAddress)
                            .paidAt(plan.actualCheckIn())
                            .paidAtUtc(plan.actualCheckIn().atZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).toInstant())
                            .message("Thanh toán tiền mặt walk-in thành công")
                            .build());
            paymentResponse = PaymentResponse.from(cashPayment);
            paymentCreationStatus = "SUCCESS";
            cashierShiftService.recordCashPayment(cashPayment, currentUser, request.getExpectedShiftId().toString());
            financialJournalService.postPayment(cashPayment);
            auditService.record(reservation, ReservationAuditAction.PAYMENT_RECEIVED,
                    "Thu tiền mặt walk-in " + paymentAmount + " VND");
        } else if (request.getPaymentOption() == WalkInPaymentOption.SEPAY) {
            paymentCreationStatus = "NOT_CREATED";
        }

        auditService.record(reservation, ReservationAuditAction.CHECK_IN,
                "Tạo walk-in và check-in nguyên tử " + plan.lockedRooms().size()
                        + " phòng, " + plan.submittedGuestCount() + " khách");
        ReservationResponse reservationResponse = responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
        return WalkInReservationResponse.builder()
                .reservationCreated(true)
                .reservation(reservationResponse)
                .paymentCreationStatus(paymentCreationStatus)
                .paymentInstructions(paymentResponse)
                .build();
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Lấy đặt phòng
    // ─────────────────────────────────────────────────────────────────────────
    @Override
    @Transactional(readOnly = true)
    public ReservationResponse getReservation(Long reservationId, User currentUser, String guestToken) {
        Reservation reservation = reservationRepository.findByIdWithDetails(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        ensureCanAccessReservation(currentUser, reservation, guestToken);

        ReservationResponse response = responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
        response.setRooms(responseAssembler.assignedRooms(reservation));
        response.setPaidAmount(BigDecimal.valueOf(getNetPaidAmount(reservation.getId())));
        return response;
    }

    @Override
    @Transactional
    public DepositRecovery depositRecovery(Long reservationId, User currentUser, String guestToken) {
        // Serialize with QR issuance. A public availability count alone cannot tell
        // whether this booking is the one currently holding the last room.
        var booking = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        ensureCanAccessReservation(currentUser, booking, guestToken);
        var payments = paymentTransactionRepository.findByReservationId(reservationId);
        if (payments.stream().anyMatch(t -> (t.getReceivedAmount() != null && t.getReceivedAmount() > 0)
                || (t.getAcceptedAmount() != null && t.getAcceptedAmount() > 0)
                || t.getStatus() == PaymentStatus.SUCCESS || t.getStatus() == PaymentStatus.REFUND_PENDING
                || t.getStatus() == PaymentStatus.REFUNDED)) {
            return DepositRecovery.of(DepositRecovery.State.RECEIVED);
        }
        var now = PaymentUtil.hotelNow();
        var holds = roomHoldRepository.findByReservationId(reservationId);
        if (booking.getStatus() != ReservationStatus.PAYMENT_PENDING) {
            return DepositRecovery.of(booking.getStatus() == ReservationStatus.CANCELLED
                    ? DepositRecovery.State.EXPIRED : DepositRecovery.State.CHECK);
        }
        var lines = reservationRoomTypeRepository.findDetailsByReservationId(reservationId);
        if (lines.isEmpty()) return DepositRecovery.of(DepositRecovery.State.CHECK);
        if (!payments.isEmpty() || !holds.isEmpty()) {
            if (payments.size() != 1 || holds.size() != lines.size()) {
                return DepositRecovery.of(DepositRecovery.State.CHECK);
            }
            var qr = payments.get(0);
            if (qr.getPurpose() != PaymentPurpose.DEPOSIT || qr.getProvider() != PaymentProvider.SEPAY) {
                return DepositRecovery.of(DepositRecovery.State.CHECK);
            }
            if (qr.getStatus() == PaymentStatus.CANCELLED || !qr.hasLiveExpiry()
                    || holds.stream().anyMatch(h -> h.getStatus() != HoldStatus.ACTIVE
                            || !h.getExpiresAt().isAfter(now))) {
                return DepositRecovery.of(DepositRecovery.State.EXPIRED);
            }
            return qr.getStatus() == PaymentStatus.PENDING
                    ? new DepositRecovery(DepositRecovery.State.RESUME, qr.getId())
                    : DepositRecovery.of(DepositRecovery.State.CHECK);
        }
        if (!booking.getCheckIn().isAfter(now)) return DepositRecovery.of(DepositRecovery.State.EXPIRED);
        boolean available = lines.stream().allMatch(line -> hasAvailability(
                line.getRoomType(), line.getQuantity(), booking.getCheckIn(), availabilityEnd(booking), reservationId));
        return DepositRecovery.of(available ? DepositRecovery.State.RETRY : DepositRecovery.State.NO_STOCK);
    }

    @Override
    @Transactional(readOnly = true)
    public ReservationResponse lookupGuestReservation(String guestToken) {
        if (!hasText(guestToken)) {
            throw new AppException(ErrorCode.RESERVATION_NOT_OWNER);
        }

        Reservation reservation = reservationRepository.findByGuestTokenWithDetails(guestToken)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_OWNER));

        return responseAssembler.withRoomTypeDetailsAndRefundSummary(reservation);
    }

    @Override
  @Transactional(rollbackFor = Exception.class)
  public List<ReservationResponse> getMyReservations(User currentUser) {
      if (currentUser == null) {
          throw new AppException(ErrorCode.CUSTOMER_NOT_FOUND);
      }

      // Đồng bộ các reservation guest cũ có cùng email vào hồ sơ đã
      // xác thực. Việc này xử lý cả dữ liệu được tạo trước khi frontend
      // khôi phục access token đúng cách qua refresh cookie HttpOnly.
      customerProfileClaimService.claimForVerifiedUser(currentUser.getId());

      List<Reservation> reservations = reservationRepository
            .findByLinkedUserIdOrderByCreatedAtDesc(currentUser.getId());
      return responseAssembler.withBatchDetailsAndRefundSummary(reservations);
  }
    // ─────────────────────────────────────────────────────────────────────────
    // Hủy đặt phòng
    // ─────────────────────────────────────────────────────────────────────────
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse cancelReservation(
            Long reservationId,
            CancelReservationRequest request,
            User currentUser,
            String guestToken) {
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
        .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        ensureCanAccessReservation(currentUser, reservation, guestToken);

        ensureNoPendingCancellationRefund(reservation);

        if (!List.of(ReservationStatus.DRAFT, ReservationStatus.CONFIRMED)
                .contains(reservation.getStatus())) {
            throw new AppException(ErrorCode.RESERVATION_CANNOT_CANCEL);
        }

        reservation.setStatusBeforeCancellation(reservation.getStatus());
        reservation.setStatus(ReservationStatus.CANCELLATION_PENDING);
        reservation.setCancellationReason(request.getCancellationReason());
        reservationRepository.save(reservation);
        if (request.getRefundRecipient() != null) {
            refundRecipientService.submit(
                    reservationId, request.getRefundRecipient(), currentUser, guestToken);
        }
        auditService.record(reservation, ReservationAuditAction.CANCEL, "Khách gửi yêu cầu hủy");

        log.info("Cancellation requested: reservationId={} previousStatus={}",
                reservationId, reservation.getStatusBeforeCancellation());
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse approveCancellation(Long reservationId, CancelReservationRequest request) {
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        if (reservation.getStatus() != ReservationStatus.CANCELLATION_PENDING) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Reservation không có yêu cầu hủy đang chờ duyệt");
        }
        if (ReservationCancellationReasonCode.isRefundPending(
                reservation.getCancellationReasonCode())) {
            return responseAssembler
                    .withRoomTypeDetailsAndRefundSummary(reservation);
        }

        // Chỉ hoàn số tiền khách sạn còn thực giữ; các khoản đã hoàn thành phải
        // được trừ và các khoản đang chờ vẫn được sổ refund giữ hạn mức.
        long paidAmount = getNetPaidAmount(reservationId);
        long alreadyPendingRefund = paymentRefundService.getOutstandingReservedRefundAmount(reservationId);
        CancellationAmounts amounts = resolveCancellationAmounts(
                request, paidAmount, reservation.getCancellationReason());
        RefundChannel refundChannel = amounts.refundAmount() > 0L
                ? requireOnlineCancellationRefundChannel(request.getRefundChannel()) : null;
        long refundableAmount = amounts.refundAmount() + alreadyPendingRefund;

        var decision = cancellationService.capture(reservation, ReservationCancellationReasonCode.CANCELLATION_APPROVED,
                reservation.getCancellationReason(), currentOperator(), false);
        if (amounts.refundAmount() > 0L) {
            paymentRefundService.requestCancellationRefund(
                    reservationId,
                    amounts.refundAmount(),
                    refundChannel,
                    "Staff/Admin duyệt hủy reservation " + reservation.getReservationCode(),
                    currentOperator(),
                    amounts.originalAmount(),
                    amounts.penaltyAmount(),
                    amounts.policyApplied(),
                    amounts.policyNote(), decision.getId());
        }

        reservation.setCancellationFee(BigDecimal.valueOf(amounts.penaltyAmount()));
        reservation.setRefundableAmount(BigDecimal.valueOf(refundableAmount));
        cancellationService.finish(reservation, decision);
        auditService.record(reservation, "RESERVATION", String.valueOf(reservationId), ReservationAuditAction.CANCEL,
                "Đã duyệt hủy và giải phóng phòng. Số tiền cần hoàn " + amounts.refundAmount() + " VND",
                Map.of("status", ReservationStatus.CANCELLATION_PENDING.name()),
                Map.of("status", ReservationStatus.CANCELLED.name()),
                cancellationAuditDetail(amounts, refundChannel),
                UUID.randomUUID().toString(),
                null);

        log.info("Cancellation approved: reservationId={} paid={} fee={} refund={}",
                reservationId, paidAmount, amounts.penaltyAmount(), amounts.refundAmount());
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse rejectCancellation(Long reservationId) {
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        if (reservation.getStatus() != ReservationStatus.CANCELLATION_PENDING) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Reservation không có yêu cầu hủy đang chờ duyệt");
        }
        ensureNoPendingCancellationRefund(reservation);
        ReservationStatus restoredStatus = reservation.getStatusBeforeCancellation();
        if (!List.of(ReservationStatus.DRAFT, ReservationStatus.CONFIRMED).contains(restoredStatus)) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Không xác định được trạng thái cần khôi phục");
        }
        reservation.setStatus(restoredStatus);
        reservation.setStatusBeforeCancellation(null);
        reservation.setCancellationReason(null);
        reservation.setCancellationReasonCode(null);
        reservation.setCancellationFee(BigDecimal.ZERO);
        reservation.setRefundableAmount(BigDecimal.ZERO);
        reservationRepository.save(reservation);
        auditService.record(reservation, ReservationAuditAction.CANCEL, "Từ chối yêu cầu hủy");
        log.info("Cancellation rejected: reservationId={} restoredStatus={}", reservationId, restoredStatus);
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse cancelByStaff(Long reservationId, CancelReservationRequest request) {
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        ReservationStatus oldStatus = reservation.getStatus();
        if (!List.of(ReservationStatus.DRAFT, ReservationStatus.CONFIRMED,
                ReservationStatus.CANCELLATION_PENDING).contains(reservation.getStatus())) {
            throw new AppException(ErrorCode.RESERVATION_CANNOT_CANCEL);
        }
        if (ReservationCancellationReasonCode.isRefundPending(
                reservation.getCancellationReasonCode())) {
            return responseAssembler
                    .withRoomTypeDetailsAndRefundSummary(reservation);
        }

        // Không dùng tổng SUCCESS thô vì có thể đã tồn tại refund ledger trước đó.
        long paidAmount = getNetPaidAmount(reservationId);
        long alreadyPendingRefund = paymentRefundService.getOutstandingReservedRefundAmount(reservationId);
        CancellationAmounts amounts = resolveCancellationAmounts(
                request, paidAmount, reservation.getCancellationReason());
        RefundChannel refundChannel = amounts.refundAmount() > 0L
                ? requireStaffRefundChannel(request.getRefundChannel()) : null;
        long refundableAmount = amounts.refundAmount() + alreadyPendingRefund;
        if (!hasText(request.getCancellationReason())) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Cần ghi lý do hủy đặt phòng");
        }
        var decision = cancellationService.capture(reservation, ReservationCancellationReasonCode.STAFF_CANCELLED,
                request.getCancellationReason().trim(), currentOperator(), false);
        if (amounts.refundAmount() > 0L) {
            paymentRefundService.requestCancellationRefund(
                    reservationId,
                    amounts.refundAmount(),
                    refundChannel,
                    "Staff/Admin hủy reservation " + reservation.getReservationCode(),
                    currentOperator(),
                    amounts.originalAmount(),
                    amounts.penaltyAmount(),
                    amounts.policyApplied(),
                    amounts.policyNote(), decision.getId());
        }

        reservation.setCancellationReason(hasText(request.getCancellationReason())
                ? request.getCancellationReason().trim()
                : "Staff/Admin chủ động hủy đơn");
        reservation.setCancellationFee(BigDecimal.valueOf(amounts.penaltyAmount()));
        reservation.setRefundableAmount(BigDecimal.valueOf(refundableAmount));
        cancellationService.finish(reservation, decision);
        var detail = cancellationAuditDetail(amounts, refundChannel);
        detail.put("cancellationId", decision.getId());
        auditService.record(reservation, "RESERVATION", String.valueOf(reservationId), ReservationAuditAction.CANCEL,
                "Nhân viên đã hủy và giải phóng phòng. Số tiền cần hoàn " + amounts.refundAmount() + " VND",
                Map.of("status", oldStatus.name()), Map.of("status", ReservationStatus.CANCELLED.name()),
                detail, UUID.randomUUID().toString(), "STAFF_CANCELLATION:" + decision.getId());

        log.info("Staff cancellation: reservationId={} refundRequested={} refundAmount={}",
                reservationId, amounts.refundAmount() > 0L, amounts.refundAmount());
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Confirm đặt phòng
    // ─────────────────────────────────────────────────────────────────────────
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse confirmReservation(Long reservationId) {
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
        .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));

        ensureNoPendingCancellationRefund(reservation);

        if (reservation.getStatus() != ReservationStatus.DRAFT) {
            throw new AppException(ErrorCode.RESERVATION_CANNOT_CONFIRM);
        }



        long requiredDeposit = getRequiredDepositAmount(reservation);
        // Dùng số tiền ròng trong ledger thay vì chỉ đếm payment SUCCESS.
        // Payment SePay có phần thừa sẽ mang REFUND_PENDING nhưng phần cọc
        // hợp lệ vẫn phải được phép xác nhận reservation.
        long netPaid = getNetPaidAmount(reservationId);
        if (netPaid < requiredDeposit) {
            throw new AppException(ErrorCode.RESERVATION_PAYMENT_REQUIRED,
                    String.format("Cần thanh toán tối thiểu %,d VND để xác nhận đặt phòng", requiredDeposit));
        }
        

        // Kiểm tra hold chưa expired
        // Kiểm tra hold — chấp nhận cả ACTIVE (chưa qua convertHoldsAfterPayment)
        // và CONVERTED (đã qua convertHoldsAfterPayment từ IPN)
        reservation.getRoomTypes().forEach(rrt -> {
            RoomHold hold = rrt.getRoomHold();
            if (hold == null) {
                throw new AppException(ErrorCode.ROOM_HOLD_EXPIRED);
            }
            if (hold.getStatus() == HoldStatus.ACTIVE) {
                if (hold.getExpiresAt().isBefore(PaymentUtil.hotelNow())) {
                    throw new AppException(ErrorCode.ROOM_HOLD_EXPIRED);
                }
                hold.setStatus(HoldStatus.CONVERTED);
                roomHoldRepository.save(hold);
            } else if (hold.getStatus() != HoldStatus.CONVERTED) {
                // EXPIRED hoặc RELEASED → không hợp lệ
                throw new AppException(ErrorCode.ROOM_HOLD_EXPIRED);
            }
            // Nếu đã CONVERTED rồi (do IPN xử lý trước) → bỏ qua, không làm gì thêm
        });

        // A maintenance withdrawal may have removed capacity after the deposit was paid.
        // Recheck under the same type locks as QR issuance, excluding this booking's own holds.
        var quantities = new java.util.TreeMap<Long, Integer>();
        for (var line : reservation.getRoomTypes()) {
            quantities.merge(line.getRoomType().getId(), line.getQuantity(), Math::addExact);
        }
        for (var item : quantities.entrySet()) {
            var type = roomTypeRepository.findByIdForUpdate(item.getKey())
                    .orElseThrow(() -> new AppException(ErrorCode.ROOM_NOT_AVAILABLE));
            if (!hasAvailability(type, item.getValue(), availabilityStart(reservation),
                    availabilityEnd(reservation), reservationId)) {
                throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE, "Không đủ phòng loại " + type.getTypeName()
                        + " cho đơn " + reservation.getReservationCode() + ". Đã giữ tiền cọc, cần bố trí lại phòng trước khi xác nhận.");
            }
        }

        reservation.setStatus(ReservationStatus.CONFIRMED);
        reservationRepository.saveAndFlush(reservation);
        auditService.recordDeskTransition(reservation, ReservationAuditAction.CONFIRM, ReservationStatus.DRAFT,
                netPaid, "Xác nhận đơn sau khi kiểm tra tiền cọc");

        log.info("Reservation confirmed: id={}", reservationId);
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Check availability
    // ─────────────────────────────────────────────────────────────────────────
    @Override
@Transactional(readOnly = true)
public List<AvailabilityResponse> checkAvailability(LocalDateTime checkIn, LocalDateTime checkOut) {
    validateFutureDates(checkIn, checkOut);
    LocalDateTime now = LocalDateTime.now();
    long hours = pricingService.billableHours(checkIn, checkOut);

    List<RoomType> roomTypes = roomTypeRepository.findAllActiveWithFacilities();
    Map<Long, Integer> totalByRoomType = quantityByRoomType(
            roomTypeRepository.countAvailableRoomsGroupedByType(false));
    Map<Long, AvailabilityPricingService.Estimate> estimatesByRoomType =
            availabilityPricingService.estimateAll(
                    roomTypes, checkIn, checkOut);
    Map<Long, LocalDateTime> protectedEnds = new HashMap<>();
    estimatesByRoomType.forEach((typeId, estimate) -> protectedEnds.put(typeId, estimate.inventoryProtectedUntil()));
    Map<Long, RoomInventoryService.Demand> demandByType = roomInventoryService.demand(checkIn, protectedEnds, null, now);

    return roomTypes.stream()
            .filter(rt -> estimatesByRoomType.containsKey(rt.getId()))
            .map(rt -> {
        int total = totalByRoomType.getOrDefault(rt.getId(), 0);
        AvailabilityPricingService.Estimate pricingEstimate =
                estimatesByRoomType.get(rt.getId());
        var demand = demandByType.getOrDefault(rt.getId(), RoomInventoryService.Demand.NONE);
        int available = Math.max(0, total - demand.total());
 
        return AvailabilityResponse.builder()
                .roomTypeId(rt.getId())
                .roomTypeName(rt.getTypeName())
                .roomTypeNameEn(rt.getTypeNameEn())
                .description(rt.getDescription())
                .descriptionEn(rt.getDescriptionEn())
                .firstBlockMinutes(pricingEstimate.firstBlockMinutes())
                .firstBlockPrice(pricingEstimate.firstBlockPrice())
                .estimatedPricePerRoom(
                        pricingEstimate.estimatedPricePerRoom())
                .estimatedPackage(pricingEstimate.estimatedPackage())
                .includedGuestsPerRoom(pricingEstimate.includedGuests())
                .maxGuestsPerRoom(roomCapacity(rt))
                .extraGuestPrice(pricingEstimate.extraGuestPrice())
                .imageUrl(rt.getImageUrl())
                .imageUrls(rt.getImageUrls() == null || rt.getImageUrls().isEmpty()
                        ? (rt.getImageUrl() == null ? List.of() : List.of(rt.getImageUrl()))
                        : List.copyOf(rt.getImageUrls()))
                .checkIn(checkIn)
                .checkOut(checkOut)
                .totalHours(hours)
                .totalRooms(total)
                .bookedRooms(demand.booked())
                .heldRooms(demand.held())
                .availableRooms(available)
                .build();
    }).toList();
}

    private Map<Long, Integer> quantityByRoomType(
            List<RoomTypeQuantityProjection> rows) {
        Map<Long, Integer> quantities = new HashMap<>();
        for (RoomTypeQuantityProjection row : rows) {
            if (row.getRoomTypeId() == null || row.getQuantity() == null) {
                continue;
            }
            quantities.put(
                    row.getRoomTypeId(),
                    Math.toIntExact(row.getQuantity()));
        }
        return quantities;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse checkIn(Long reservationId, List<AssignRoomRequest> requests) {
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));

        ensureNoPendingCancellationRefund(reservation);

        if (reservation.getStatus() != ReservationStatus.CONFIRMED) {
            throw new AppException(ErrorCode.RESERVATION_CANNOT_CHECKIN);
        }
        LocalDateTime actualCheckIn = LocalDateTime.now();
        pricingV2LifecycleService.validateCheckInTime(reservation, actualCheckIn);
        if (requests == null || requests.isEmpty()) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Phải chọn phòng để check-in");
        }

        // Lấy tất cả ReservationRoom cần assign
        List<ReservationRoom> reservationRooms = 
                reservationRoomRepository.findAllByReservationId(reservationId);

        if (requests.size() != reservationRooms.size()) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Số phòng gán không khớp với số phòng đặt");
        }

        int submittedGuestCount = requests.stream()
                .mapToInt(request -> request.getGuests() == null ? 0 : request.getGuests().size())
                .sum();
        int declaredGuestCount = reservation.getGuestCount() != null
                ? reservation.getGuestCount() : 0;

        // Giữ thứ tự khóa cố định cho mọi luồng gán phòng: RoomType tăng dần
        // trước, sau đó mới đến Room tăng dần. Điều này tránh deadlock khi hai
        // reservation check-in đồng thời với nhiều loại phòng giao nhau.
        List<Long> reservationRoomTypeIds = reservationRooms.stream()
                .map(ReservationRoom::getReservationRoomType)
                .filter(Objects::nonNull)
                .map(ReservationRoomType::getRoomType)
                .filter(Objects::nonNull)
                .map(RoomType::getId)
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .toList();
        for (Long roomTypeId : reservationRoomTypeIds) {
            roomTypeRepository.findByIdForUpdate(roomTypeId)
                    .orElseThrow(() -> new AppException(ErrorCode.ROOM_TYPE_NOT_FOUND));
        }

        // Pricing V2 uses the real arrival time while preserving the immutable
        // booking commitment as its minimum charge. A late arrival can extend
        // the overnight entitlement, so revalidate the new protection window
        // before assigning any physical room. Any later validation error rolls
        // this snapshot and all entity changes back with the check-in
        // transaction.
        reservation.setActualCheckIn(actualCheckIn);
        boolean pricingV2Reservation =
                pricingV2LifecycleService.supports(reservation);
        if (!pricingV2Reservation && submittedGuestCount > declaredGuestCount) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    String.format(
                            "Reservation legacy khai báo tối đa %d khách nhưng danh sách check-in có %d khách",
                            declaredGuestCount, submittedGuestCount));
        }
        Map<Long, Integer> committedMaxGuestsByReservationLine =
                new HashMap<>();
        if (pricingV2Reservation) {
            PricingV2LifecycleService.Projection checkInProjection =
                    pricingV2LifecycleService.project(
                            reservation, reservation.getCheckOut());
            for (PricingV2LifecycleService.LineProjection projectedLine
                    : checkInProjection.lines()) {
                Integer committedMaxGuests = projectedLine.commitment()
                        .getMaxGuestsSnapshot();
                if (committedMaxGuests != null) {
                    committedMaxGuestsByReservationLine.put(
                            projectedLine.reservationLine().getId(),
                            Math.max(1, committedMaxGuests));
                }
            }
            List<ReservationRoomType> pricingLines =
                    reservationRoomTypeRepository
                            .findDetailsByReservationId(reservationId);
            for (ReservationRoomType line : pricingLines) {
                checkAvailabilityOrThrow(
                        line.getRoomType(),
                        line.getQuantity(),
                        availabilityStart(reservation),
                        checkInProjection.inventoryProtectedUntil(),
                        reservationId);
            }
        }

        List<AssignRoomRequest> sortedRequests = requests.stream()
                .sorted(Comparator.comparing(AssignRoomRequest::getRoomId))
                .toList();
        Set<Long> usedReservationRoomIds = new HashSet<>();
        Set<Long> usedRoomIds = new HashSet<>();
        Map<Long, Integer> actualGuestsByReservationLine =
                new LinkedHashMap<>();

        // Gán phòng + CHECKED_IN từng ReservationRoom
        for (AssignRoomRequest req : sortedRequests) {
            Room room = roomRepository.findByIdForUpdate(req.getRoomId())
                    .orElseThrow(() -> new AppException(ErrorCode.ROOM_NOT_FOUND));

            if (!room.canReceiveGuest()) {
                throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE,
                        String.format("Phòng '%s' chưa sẵn sàng để nhận khách", room.getRoomName()));
            }

            if (!usedRoomIds.add(room.getId())) {
                throw new AppException(ErrorCode.ROOM_ALREADY_ASSIGNED,
                        String.format("Phòng '%s' bị gửi trùng trong yêu cầu check-in", room.getRoomName()));
            }

            ReservationRoom rr = resolveReservationRoomForCheckIn(
                    req, reservationRooms, usedReservationRoomIds, room);

            // Kiểm tra đúng room type
            Long expectedRoomTypeId = rr.getReservationRoomType().getRoomType().getId();
            if (!room.getRoomType().getId().equals(expectedRoomTypeId)) {
                throw new AppException(ErrorCode.ROOM_WRONG_TYPE);
            }

            // Kiểm tra phòng chưa bị assign cho reservation khác đang CHECKED_IN
            boolean isOccupied = reservationRoomRepository.existsByRoomIdAndStatus(room.getId(), AssignStatus.CHECKED_IN);
            if (isOccupied) {
                throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE,
                        String.format("Phòng '%s' đang có khách", room.getRoomName()));
            }

            ensureRoomHasNoOverlappingAssignment(room, reservation);

            List<GuestRequest> guests = req.getGuests();
            if (guests == null || guests.isEmpty()) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        String.format("Phòng '%s' phải có ít nhất một khách", room.getRoomName()));
            }
            guests.forEach(this::validateStayGuest);
            // Pricing V2 must honour the immutable capacity accepted when the
            // reservation was committed. A later catalog edit must not turn a
            // paid, valid booking into a check-in failure.
            int roomGuestCapacity = committedMaxGuestsByReservationLine
                    .getOrDefault(
                            rr.getReservationRoomType().getId(),
                            roomCapacity(room.getRoomType()));
            if (guests.size() > roomGuestCapacity) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        String.format("Phòng '%s' chỉ chứa tối đa %d khách",
                                room.getRoomName(), roomGuestCapacity));
            }
            actualGuestsByReservationLine.merge(
                    rr.getReservationRoomType().getId(),
                    guests.size(),
                    Math::addExact);

            long primaryCount = guests.stream()
            .filter(g -> Boolean.TRUE.equals(g.getIsPrimary()))
            .count();
            if (primaryCount == 0) {
                throw new AppException(ErrorCode.GUEST_PRIMARY_REQUIRED);
            }
            if (primaryCount > 1) {
                throw new AppException(ErrorCode.GUEST_MULTIPLE_PRIMARY);
            }

            List<Guest> existingGuests = guestRepository.findByReservationRoomId(rr.getId());
            if (existingGuests.isEmpty()) {
                for (GuestRequest g : guests) {
                    Guest guest = Guest.builder()
                            .reservationRoom(rr)
                            .fullName(g.getFullName().trim())
                            .phone(trimToNull(g.getPhone()))
                            .email(trimToNull(g.getEmail()))
                            .idCardNumber(trimToNull(g.getIdCardNumber()))
                            .idCardType(g.getIdCardType())
                            .dateOfBirth(g.getDateOfBirth())
                            .nationality(trimToNull(g.getNationality()))
                            .isPrimary(g.getIsPrimary())
                            .build();
                    guestRepository.save(guest);
                }
            } else {
                ensureExistingGuestsMatchCheckInRequest(
                        room.getRoomName(), existingGuests, guests);
                log.info(
                        "ReservationRoom {} đã có bộ hồ sơ khách trùng khớp; "
                                + "tiếp tục check-in theo dữ liệu đã lưu",
                        rr.getId());
            }
            rr.setRoom(room);
            rr.setStatus(AssignStatus.CHECKED_IN);
            reservationRoomRepository.save(rr);

            room.setStatus(RoomStatus.CHECKED_IN);
            roomRepository.save(room);
        }

        if (pricingV2Reservation) {
            pricingV2LifecycleService.applyAutomatic(
                    reservation,
                    reservation.getCheckOut(),
                    RateSnapshotStage.CHECK_IN,
                    actualGuestsByReservationLine);
        }

        // guestCount becomes the actual checked-in headcount. Pricing V2 has
        // already applied any extra-guest charge per reservation line above;
        // every physical room was independently checked against its immutable
        // committed capacity snapshot before reaching this point.
        reservation.setGuestCount(submittedGuestCount);
        reservation.setStatus(ReservationStatus.CHECKED_IN);
        reservationRepository.save(reservation);

        auditService.record(reservation, ReservationAuditAction.CHECK_IN,
                "Check-in " + requests.size() + " phòng, " + submittedGuestCount
                        + " khách (đơn khai báo " + declaredGuestCount + ")");

        log.info("Reservation checked-in: id={}", reservationId);
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    private void ensureExistingGuestsMatchCheckInRequest(
            String roomName,
            List<Guest> existingGuests,
            List<GuestRequest> requestedGuests) {
        Map<String, Long> existingFingerprints = existingGuests.stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        this::guestFingerprint,
                        LinkedHashMap::new,
                        java.util.stream.Collectors.counting()));
        Map<String, Long> requestedFingerprints = requestedGuests.stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        this::guestFingerprint,
                        LinkedHashMap::new,
                        java.util.stream.Collectors.counting()));
        if (!existingFingerprints.equals(requestedFingerprints)) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    String.format(
                            "Phòng '%s' đã có hồ sơ khách khác với dữ liệu check-in. "
                                    + "Hãy kiểm tra lại hồ sơ thay vì bỏ qua hoặc tính tiền theo dữ liệu mới",
                            roomName));
        }
    }

    private String guestFingerprint(Guest guest) {
        return String.join("\u001F",
                normalizedGuestValue(guest.getFullName()),
                normalizedGuestValue(guest.getPhone()),
                normalizedGuestValue(guest.getEmail()),
                normalizedGuestValue(guest.getIdCardNumber()),
                guest.getIdCardType() == null ? "" : guest.getIdCardType().name(),
                guest.getDateOfBirth() == null ? "" : guest.getDateOfBirth().toString(),
                normalizedGuestValue(guest.getNationality()),
                String.valueOf(Boolean.TRUE.equals(guest.getIsPrimary())));
    }

    private String guestFingerprint(GuestRequest guest) {
        return String.join("\u001F",
                normalizedGuestValue(guest.getFullName()),
                normalizedGuestValue(guest.getPhone()),
                normalizedGuestValue(guest.getEmail()),
                normalizedGuestValue(guest.getIdCardNumber()),
                guest.getIdCardType() == null ? "" : guest.getIdCardType().name(),
                guest.getDateOfBirth() == null ? "" : guest.getDateOfBirth().toString(),
                normalizedGuestValue(guest.getNationality()),
                String.valueOf(Boolean.TRUE.equals(guest.getIsPrimary())));
    }

    private String normalizedGuestValue(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse addStayGuest(
            Long reservationId,
            AddStayGuestRequest request) {
        if (request == null || request.getReservationRoomId() == null
                || request.getGuest() == null) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Thiếu phòng hoặc thông tin khách cần thêm");
        }
        Reservation reservation = reservationRepository
                .findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESERVATION_NOT_FOUND));
        if (reservation.getStatus() != ReservationStatus.CHECKED_IN) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Chỉ có thể thêm khách khi đơn đang lưu trú");
        }
        if (!pricingV2LifecycleService.supports(reservation)) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Đơn dùng bảng giá cũ chưa hỗ trợ tự động tính khách phát sinh");
        }
        ensureNoPendingSettlementPayment(reservationId);

        ReservationRoom reservationRoom = reservationRoomRepository
                .findByIdWithStayDetails(request.getReservationRoomId())
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESERVATION_ROOM_NOT_FOUND));
        ReservationRoomType reservationLine =
                reservationRoom.getReservationRoomType();
        if (!Objects.equals(
                reservationLine.getReservation().getId(), reservationId)) {
            throw new AppException(
                    ErrorCode.RESERVATION_ROOM_NOT_FOUND,
                    "Phòng lưu trú không thuộc đơn này");
        }
        if (reservationRoom.getStatus() != AssignStatus.CHECKED_IN
                || reservationRoom.getRoom() == null) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Phòng chưa ở trạng thái đang có khách");
        }

        ensureGuestChangesAllowed(reservationRoom);
        GuestRequest guestRequest = request.getGuest();
        validateStayGuest(guestRequest);
        if (Boolean.TRUE.equals(guestRequest.getIsPrimary())) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Khách thêm trong kỳ lưu trú không thể thay khách chính");
        }
        if (!guestRepository
                .existsByReservationRoomIdAndIsPrimaryTrueAndCheckedOutAtIsNull(
                reservationRoom.getId())) {
            throw new AppException(
                    ErrorCode.GUEST_PRIMARY_REQUIRED);
        }

        PricingV2LifecycleService.Projection currentProjection =
                pricingV2LifecycleService.project(
                        reservation, activeStayPricingCheckout(reservation));
        PricingV2LifecycleService.LineProjection targetLine =
                currentProjection.lines().stream()
                        .filter(line -> Objects.equals(
                                line.reservationLine().getId(),
                                reservationLine.getId()))
                        .findFirst()
                        .orElseThrow(() -> new AppException(
                                ErrorCode.PRICING_QUOTE_MISMATCH,
                                "Không tìm thấy snapshot giá của hạng phòng"));
        int maximumGuestsPerRoom = Math.max(
                1, targetLine.commitment().getMaxGuestsSnapshot());
        long currentRoomGuests = guestRepository
                .countByReservationRoomIdAndCheckedOutAtIsNull(
                        reservationRoom.getId());
        if (currentRoomGuests >= maximumGuestsPerRoom) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    String.format(
                            "Phòng '%s' đã đủ sức chứa tối đa %d khách",
                            reservationRoom.getRoom().getRoomName(),
                            maximumGuestsPerRoom));
        }

        Guest guest = Guest.builder()
                .reservationRoom(reservationRoom)
                .fullName(guestRequest.getFullName().trim())
                .phone(trimToNull(guestRequest.getPhone()))
                .email(trimToNull(guestRequest.getEmail()))
                .idCardNumber(trimToNull(
                        guestRequest.getIdCardNumber()))
                .idCardType(guestRequest.getIdCardType())
                .dateOfBirth(guestRequest.getDateOfBirth())
                .nationality(trimToNull(
                        guestRequest.getNationality()))
                .isPrimary(false)
                .build();
        guestRepository.saveAndFlush(guest);

        Map<Long, Integer> actualGuestsByReservationLine =
                new LinkedHashMap<>();
        for (ReservationLineGuestCountProjection guestCount
                : guestRepository.countActiveGuestsByReservationLine(
                        reservationId)) {
            actualGuestsByReservationLine.put(
                    guestCount.getReservationRoomTypeId(),
                    Math.toIntExact(guestCount.getGuestCount()));
        }
        PricingV2LifecycleService.Projection updatedProjection =
                pricingV2LifecycleService.applyAutomatic(
                        reservation,
                        activeStayPricingCheckout(reservation),
                        RateSnapshotStage.ADJUSTMENT,
                        actualGuestsByReservationLine);
        int actualGuestCount = actualGuestsByReservationLine.values()
                .stream()
                .mapToInt(Integer::intValue)
                .sum();
        reservation.setGuestCount(actualGuestCount + Reservation.departedGuests(reservation.getRoomTypes()));
        reservationRepository.save(reservation);

        PricingV2LifecycleService.LineProjection updatedLine =
                updatedProjection.lines().stream()
                        .filter(line -> Objects.equals(
                                line.reservationLine().getId(),
                                reservationLine.getId()))
                        .findFirst()
                        .orElseThrow();
        long previousLineCharge = targetLine.finalExtraGuestCharge()
                .longValue();
        long updatedLineCharge = updatedLine.finalExtraGuestCharge()
                .longValue();
        auditService.record(
                reservation,
                "GUEST",
                String.valueOf(guest.getId()),
                ReservationAuditAction.GUEST_ADDED_DURING_STAY,
                "Thêm khách " + guest.getFullName() + " vào phòng "
                        + reservationRoom.getRoom().getRoomName(),
                Map.of(
                        "guestCount", actualGuestCount - 1,
                        "lineExtraGuestCharge", previousLineCharge),
                Map.of(
                        "guestCount", actualGuestCount,
                        "lineExtraGuestCharge", updatedLineCharge),
                Map.of(
                        "reservationRoomId", reservationRoom.getId(),
                        "reservationRoomTypeId", reservationLine.getId(),
                        "roomName", reservationRoom.getRoom().getRoomName(),
                        "surchargeAdded",
                        Math.max(0L, updatedLineCharge
                                - previousLineCharge)),
                UUID.randomUUID().toString(),
                null);
        eventPublisher.publishEvent(
                new CheckoutReconciliationChangedEvent(
                        reservationId,
                        "STAY_GUEST_ADDED"));
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse moveStayGuest(
            Long reservationId,
            Long guestId,
            MoveStayGuestRequest request) {
        if (guestId == null || request == null
                || request.getTargetReservationRoomId() == null) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Thiếu khách hoặc phòng đích cần chuyển");
        }
        if (!hasText(request.getReason())
                || request.getReason().trim().length() < 5
                || request.getReason().trim().length() > 500) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Lý do chuyển phòng phải từ 5 đến 500 ký tự");
        }
        Reservation reservation = reservationRepository
                .findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESERVATION_NOT_FOUND));
        if (reservation.getStatus() != ReservationStatus.CHECKED_IN) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Chỉ có thể chuyển phòng cho khách khi đơn đang lưu trú");
        }
        if (!pricingV2LifecycleService.supports(reservation)) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Đơn dùng bảng giá cũ chưa hỗ trợ tự động tính lại khi chuyển khách");
        }
        ensureNoPendingSettlementPayment(reservationId);

        Guest guest = guestRepository.findByIdForUpdate(guestId)
                .orElseThrow(() -> new AppException(
                        ErrorCode.GUEST_NOT_FOUND));
        ReservationRoom sourceRoom = guest.getReservationRoom();
        if (sourceRoom == null
                || !Objects.equals(
                        sourceRoom.getReservationRoomType()
                                .getReservation().getId(),
                        reservationId)) {
            throw new AppException(
                    ErrorCode.GUEST_NOT_FOUND,
                    "Khách lưu trú không thuộc đơn này");
        }
        if (Boolean.TRUE.equals(guest.getIsPrimary())) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Không thể chuyển khách chính bằng thao tác này; hãy cập nhật người đại diện trước");
        }
        if (guest.getCheckedOutAt() != null) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Không thể chuyển phòng cho hồ sơ khách đã checkout");
        }

        ReservationRoom targetRoom = reservationRoomRepository
                .findByIdWithStayDetails(
                        request.getTargetReservationRoomId())
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESERVATION_ROOM_NOT_FOUND));
        if (!Objects.equals(
                targetRoom.getReservationRoomType()
                        .getReservation().getId(),
                reservationId)) {
            throw new AppException(
                    ErrorCode.RESERVATION_ROOM_NOT_FOUND,
                    "Phòng đích không thuộc đơn này");
        }
        if (Objects.equals(sourceRoom.getId(), targetRoom.getId())) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Khách đang ở chính phòng đã chọn");
        }
        if (sourceRoom.getStatus() != AssignStatus.CHECKED_IN
                || targetRoom.getStatus() != AssignStatus.CHECKED_IN
                || sourceRoom.getRoom() == null
                || targetRoom.getRoom() == null) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Cả phòng nguồn và phòng đích phải đang có khách");
        }
        ensureGuestChangesAllowed(sourceRoom);
        ensureGuestChangesAllowed(targetRoom);
        if (!guestRepository
                .existsByReservationRoomIdAndIsPrimaryTrueAndCheckedOutAtIsNull(
                targetRoom.getId())) {
            throw new AppException(ErrorCode.GUEST_PRIMARY_REQUIRED);
        }

        PricingV2LifecycleService.Projection currentProjection =
                pricingV2LifecycleService.project(
                        reservation, activeStayPricingCheckout(reservation));
        PricingV2LifecycleService.LineProjection targetLine =
                currentProjection.lines().stream()
                        .filter(line -> Objects.equals(
                                line.reservationLine().getId(),
                                targetRoom.getReservationRoomType().getId()))
                        .findFirst()
                        .orElseThrow(() -> new AppException(
                                ErrorCode.PRICING_QUOTE_MISMATCH,
                                "Không tìm thấy snapshot giá của phòng đích"));
        int maximumGuestsPerRoom = Math.max(
                1, targetLine.commitment().getMaxGuestsSnapshot());
        long targetGuestCount = guestRepository
                .countByReservationRoomIdAndCheckedOutAtIsNull(
                        targetRoom.getId());
        if (targetGuestCount >= maximumGuestsPerRoom) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    String.format(
                            "Phòng '%s' đã đủ sức chứa tối đa %d khách",
                            targetRoom.getRoom().getRoomName(),
                            maximumGuestsPerRoom));
        }

        Long sourceLineId = sourceRoom.getReservationRoomType().getId();
        Long targetLineId = targetRoom.getReservationRoomType().getId();
        BigDecimal oldExtraGuestCharge = currentProjection
                .extraGuestCharge();
        String sourceRoomName = sourceRoom.getRoom().getRoomName();
        String targetRoomName = targetRoom.getRoom().getRoomName();

        guest.setReservationRoom(targetRoom);
        guestRepository.saveAndFlush(guest);

        Map<Long, Integer> actualGuestsByReservationLine =
                activeGuestCountsByReservationLine(reservationId);
        PricingV2LifecycleService.Projection updatedProjection =
                pricingV2LifecycleService.applyGuestDistributionCorrection(
                        reservation,
                        activeStayPricingCheckout(reservation),
                        actualGuestsByReservationLine);
        int actualGuestCount = actualGuestsByReservationLine.values()
                .stream()
                .mapToInt(Integer::intValue)
                .sum();
        reservation.setGuestCount(actualGuestCount + Reservation.departedGuests(reservation.getRoomTypes()));
        reservationRepository.save(reservation);

        auditService.record(
                reservation,
                "GUEST",
                String.valueOf(guest.getId()),
                ReservationAuditAction.GUEST_MOVED_DURING_STAY,
                "Chuyển khách " + guest.getFullName() + " từ phòng "
                        + sourceRoomName + " sang phòng " + targetRoomName,
                Map.of(
                        "reservationRoomId", sourceRoom.getId(),
                        "reservationRoomTypeId", sourceLineId,
                        "roomName", sourceRoomName,
                        "extraGuestCharge", oldExtraGuestCharge.longValue()),
                Map.of(
                        "reservationRoomId", targetRoom.getId(),
                        "reservationRoomTypeId", targetLineId,
                        "roomName", targetRoomName,
                        "extraGuestCharge", updatedProjection
                                .extraGuestCharge().longValue()),
                Map.of(
                        "reason", request.getReason().trim(),
                        "guestCount", actualGuestCount),
                UUID.randomUUID().toString(),
                null);
        eventPublisher.publishEvent(
                new CheckoutReconciliationChangedEvent(
                        reservationId,
                        "STAY_GUEST_MOVED"));
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    private Map<Long, Integer> activeGuestCountsByReservationLine(
            Long reservationId) {
        Map<Long, Integer> counts = new LinkedHashMap<>();
        for (ReservationLineGuestCountProjection guestCount
                : guestRepository.countActiveGuestsByReservationLine(
                        reservationId)) {
            counts.put(
                    guestCount.getReservationRoomTypeId(),
                    Math.toIntExact(guestCount.getGuestCount()));
        }
        return counts;
    }

    private LocalDateTime activeStayPricingCheckout(
            Reservation reservation) {
        LocalDateTime now = LocalDateTime.now();
        return now.isAfter(reservation.getCheckOut())
                ? now
                : reservation.getCheckOut();
    }

    private void ensureGuestChangesAllowed(ReservationRoom room) {
        if (room.terms().handedOverAt() != null) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Căn " + room.getRoom().getRoomName()
                            + " đã bàn giao và chốt giá. Chỉ thêm hoặc chuyển khách giữa các căn chưa bàn giao.");
        }
    }

    private void validateStayGuest(GuestRequest guest) {
        if (guest == null) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Thiếu thông tin khách lưu trú");
        }
        if (!hasText(guest.getFullName())
                || guest.getFullName().trim().length() < 2) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Họ tên khách phải có ít nhất 2 ký tự");
        }
        if (guest.getFullName().trim().length() > 100) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Họ tên khách không được quá 100 ký tự");
        }
        if (hasText(guest.getPhone())
                && guest.getPhone().trim().length() > 20) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Số điện thoại khách không được quá 20 ký tự");
        }
        if (hasText(guest.getPhone())
                && !isValidVietnamesePhone(guest.getPhone())) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Số điện thoại khách không hợp lệ");
        }
        if (hasText(guest.getEmail())
                && !isValidEmail(guest.getEmail())) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Email khách không đúng định dạng");
        }
        if (hasText(guest.getIdCardNumber())
                && guest.getIdCardNumber().trim().length() < 4) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Số giấy tờ khách phải có ít nhất 4 ký tự");
        }
        if (hasText(guest.getIdCardNumber())
                && guest.getIdCardNumber().trim().length() > 50) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Số giấy tờ khách không được quá 50 ký tự");
        }
        if (hasText(guest.getNationality())
                && guest.getNationality().trim().length() > 100) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Quốc tịch không được quá 100 ký tự");
        }
        if (guest.getDateOfBirth() != null
                && !guest.getDateOfBirth().isBefore(
                        java.time.LocalDate.now())) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Ngày sinh phải nằm trong quá khứ");
        }
    }

    private String trimToNull(String value) {
        return hasText(value) ? value.trim() : null;
    }

    private ReservationRoom resolveReservationRoomForCheckIn(
            AssignRoomRequest request,
            List<ReservationRoom> reservationRooms,
            Set<Long> usedReservationRoomIds,
            Room room) {
        if (request.getReservationRoomId() != null) {
            ReservationRoom slot = reservationRooms.stream()
                    .filter(r -> r.getId().equals(request.getReservationRoomId()))
                    .findFirst().orElseThrow(() -> new AppException(ErrorCode.RESERVATION_ROOM_NOT_FOUND));
            if (!usedReservationRoomIds.add(slot.getId())) {
                throw new AppException(ErrorCode.INVALID_REQUEST, "Căn trong đơn được chọn hai lần.");
            }
            return slot;
        }

        Long roomTypeId = room.getRoomType().getId();

        ReservationRoom rr = reservationRooms.stream()
                .filter(r -> !usedReservationRoomIds.contains(r.getId()))
                .filter(r -> r.getRoom() != null && r.getRoom().getId().equals(room.getId()))
                .findFirst()
                .orElseGet(() -> reservationRooms.stream()
                        .filter(r -> !usedReservationRoomIds.contains(r.getId()))
                        .filter(r -> r.getRoom() == null)
                        .filter(r -> r.getReservationRoomType().getRoomType().getId().equals(roomTypeId))
                        .findFirst()
                        .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_ROOM_NOT_FOUND,
                                String.format("Không còn slot đặt phòng phù hợp cho phòng '%s'",
                                        room.getRoomName()))));

        usedReservationRoomIds.add(rr.getId());
        return rr;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse checkOut(Long reservationId) {
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        String correlationId = UUID.randomUUID().toString();

        if (reservation.getStatus() != ReservationStatus.CHECKED_IN) {
            throw new AppException(ErrorCode.RESERVATION_CANNOT_CHECKOUT);
        }
        List<ReservationServiceResponse> serviceBlockers =
                reservationAddOnService.checkoutBlockers(reservationId);
        if (!serviceBlockers.isEmpty()) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Còn dịch vụ chưa hoàn tất hoặc chưa hủy trước khi checkout");
        }
        ensureNoPendingSettlementPayment(reservationId);
        LocalDateTime now = reservation.getActualCheckOut() != null ? reservation.getActualCheckOut() : LocalDateTime.now();
        applyCheckoutPricing(reservation, now, true);
        // Bắt buộc đã thanh toán đủ tổng tiền sau khi đã cộng phụ phí trả muộn.
        long totalAmount = reservation.getTotalAmount().longValue();
        var funds = paymentRefundService.checkoutFunds(reservationId);
        long outstandingRefund = funds.reserved();
        if (outstandingRefund > 0L) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    String.format("Còn %,d VND đang chờ hoàn tiền thực tế trước khi check-out",
                            outstandingRefund));
        }
        // Sau đối soát, giao dịch có thể là REFUND_PENDING. Phần tiền không hoàn
        // vẫn là tiền khách đã thanh toán hợp lệ để hoàn tất check-out.
        long paidAmount = funds.paid();
        long uncoveredRequiredRefund = funds.uncovered();
        if (uncoveredRequiredRefund > 0L) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    String.format("Còn %,d VND nghĩa vụ hoàn chưa được tạo lại trước khi check-out",
                            uncoveredRequiredRefund));
        }
        if (paidAmount < totalAmount) {
            throw new AppException(ErrorCode.RESERVATION_PAYMENT_REQUIRED,
                    String.format("Còn phải thanh toán %,d VND", totalAmount - paidAmount));
        }
        long refundableAmount = Math.max(0L, paidAmount - totalAmount);
        if (refundableAmount > 0L) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    String.format("Phải hoàn %,d VND tiền thừa trước khi check-out", refundableAmount));
        }
        CheckoutReconciliationResponse reconciliation = buildCheckoutReconciliation(
                reservation, now, funds);
        if (reconciliation.getStatus()
                != com.hotel.backend.constant.CheckoutReconciliationStatus.MATCHED) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Đối soát checkout chưa khớp: "
                            + String.join("; ", reconciliation.getBlockingReasons()));
        }

        // Giải phóng phòng → CHECKED_OUT
        List<ReservationRoom> rooms = 
                reservationRoomRepository.findAllByReservationId(reservationId);

        rooms.forEach(rr -> {
            // This slot may already be occupied by a new stay in the physical room.
            if (rr.getStatus() == AssignStatus.CHECKED_OUT) return;
            rr.setStatus(AssignStatus.CHECKED_OUT);
            reservationRoomRepository.save(rr);
            Room room = rr.getRoom();
            if (room != null) {
                room.setStatus(RoomStatus.AVAILABLE);
                room.setCleaningStatus(CleaningStatus.DIRTY); // cần dọn trước khi cho khách tiếp theo
                roomRepository.save(room);
            }

            // Giữ liên kết với ReservationRoom để lịch sử lưu trú vẫn truy xuất được
            // trong thời gian retention. Trạng thái phòng vật lý đã được giải phóng ở trên.
            List<Guest> guests = guestRepository.findByReservationRoomId(rr.getId());
            guests.forEach(guest -> {
                if (guest.getCheckedOutAt() != null) return;
                guest.setCheckedOutAt(now);
                guestRepository.save(guest);
            });

        });

        reservation.setStatus(ReservationStatus.CHECKED_OUT);
        reservation.setActualCheckOut(now);
        reservationRepository.save(reservation);
        invoiceSnapshotService.createSnapshot(reservation);
        Map<String, Object> reconciliationDetail = new LinkedHashMap<>();
        reconciliationDetail.put("requiredAmount", reconciliation.getRequiredAmount());
        reconciliationDetail.put("acceptedAmount", reconciliation.getAcceptedAmount());
        reconciliationDetail.put("reservedRefundAmount", reconciliation.getReservedRefundAmount());
        reconciliationDetail.put("outstandingAmount", reconciliation.getOutstandingAmount());
        reconciliationDetail.put("deltaAmount", reconciliation.getDeltaAmount());
        reconciliationDetail.put("status", reconciliation.getStatus().name());
        auditService.record(reservation, "RESERVATION", String.valueOf(reservationId),
                ReservationAuditAction.CHECKOUT_RECONCILIATION_PASSED,
                "Đối soát khớp trong transaction checkout",
                null, null, reconciliationDetail, correlationId,
                "CHECKOUT_RECONCILIATION_PASSED:" + reservationId);
        auditService.record(reservation, "RESERVATION", String.valueOf(reservationId),
                ReservationAuditAction.CHECK_OUT,
                "Checkout lúc " + now + ", tổng quyết toán "
                        + reservation.getTotalAmount().toPlainString() + " VND",
                Map.of("status", ReservationStatus.CHECKED_IN.name()),
                Map.of("status", ReservationStatus.CHECKED_OUT.name()),
                Map.of("actualCheckOut", now.toString()),
                correlationId,
                "CHECK_OUT:" + reservationId);

        log.info("Reservation checked-out: id={}", reservationId);
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ExtensionPreview previewExtension(Long reservationId, ExtendReservationRequest request) {
        return planExtension(reservationId, request).quote();
    }

    private record ExtensionPlan(Reservation reservation, ExtensionPreview quote) {}

    private ExtensionPlan planExtension(Long reservationId, ExtendReservationRequest request) {
        if (request == null || request.getNewCheckOut() == null) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Thiếu thời gian trả phòng mới");
        }
        Reservation reservation = reservationRepository
                .findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESERVATION_NOT_FOUND));
        if (reservation.getStatus() != ReservationStatus.CONFIRMED
                && reservation.getStatus()
                        != ReservationStatus.CHECKED_IN) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Chỉ có thể gia hạn đơn đã xác nhận hoặc đang lưu trú");
        }
        if (!pricingV2LifecycleService.supports(reservation)) {
            throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Đơn dùng bảng giá cũ chưa hỗ trợ gia hạn tự động");
        }
        LocalDateTime oldCheckOut = reservation.getCheckOut();
        if (reservation.getActualCheckOut() != null) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Tất cả các căn đã trả. Hãy đối soát phần còn lại của đoàn.");
        }
        LocalDateTime newCheckOut = request.getNewCheckOut();
        if (!newCheckOut.isAfter(oldCheckOut)
                || !newCheckOut.isAfter(LocalDateTime.now())) {
            throw new AppException(
                    ErrorCode.RESERVATION_INVALID_DATE,
                    "Thời gian trả phòng mới phải sau thời gian hiện tại và sau mốc đã đặt");
        }
        stayWindowValidationService.validate(
                reservation.getActualCheckIn() != null
                        ? reservation.getActualCheckIn()
                        : reservation.getCheckIn(),
                newCheckOut);
        ensureNoPendingSettlementPayment(reservationId);

        PricingV2LifecycleService.Projection preview =
                pricingV2LifecycleService.project(
                        reservation, newCheckOut);
        List<ReservationRoomType> roomTypeLines =
                reservationRoomTypeRepository
                        .findDetailsByReservationId(reservationId);
        Map<Long, RoomType> lockedRoomTypes = new LinkedHashMap<>();
        roomTypeLines.stream()
                .map(line -> line.getRoomType().getId())
                .distinct()
                .sorted()
                .forEach(roomTypeId -> lockedRoomTypes.put(
                        roomTypeId,
                        roomTypeRepository.findByIdForUpdate(roomTypeId)
                                .orElseThrow(() -> new AppException(
                                        ErrorCode.ROOM_TYPE_NOT_FOUND))));
        for (ReservationRoomType line : roomTypeLines) {
            int remainingRooms = line.getQuantity() - (int) line.getRooms().stream()
                    .filter(slot -> slot.getDeparture() != null).count();
            if (remainingRooms == 0) continue;
            checkAvailabilityOrThrow(
                    lockedRoomTypes.get(line.getRoomType().getId()),
                    remainingRooms,
                    remainingRooms == line.getQuantity() ? reservation.getCheckIn() : oldCheckOut,
                    preview.inventoryProtectedUntil(),
                    reservationId);
        }

        List<String> rooms = new java.util.ArrayList<>();
        for (var line : roomTypeLines) {
            var assigned = line.getRooms().stream()
                    .filter(slot -> slot.getDeparture() == null && slot.getRoom() != null)
                    .map(slot -> slot.getRoom().getRoomName()).toList();
            rooms.addAll(assigned);
            int unassigned = line.getQuantity() - assigned.size() - (int) line.getRooms().stream()
                    .filter(slot -> slot.getDeparture() != null).count();
            if (unassigned > 0) rooms.add(line.getRoomType().getTypeName() + " × " + unassigned);
        }
        rooms.sort(String::compareTo);
        var services = reservationAddOnService.previewExtension(reservation, newCheckOut, preview.packageCycles());
        long total = preview.projectedTotalAmount().add(services.additionalCharge()).longValueExact();
        long paid = getNetPaidAmount(reservationId);
        return new ExtensionPlan(reservation, new ExtensionPreview(
                reservationId, reservation.getVersion(), reservation.getStatus().name(), rooms, oldCheckOut, newCheckOut,
                reservation.getTotalAmount().longValueExact(), preview.deltaAmount().longValueExact(),
                services.additionalCharge().longValueExact(), total, paid, Math.max(0L, total - paid)));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse extendStay(Long reservationId, ExtendReservationRequest request) {
        var plan = planExtension(reservationId, request);
        if (request.getExpectedPreview() != null && !request.getExpectedPreview().equals(plan.quote())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Thông tin gia hạn đã thay đổi. Vui lòng xem lại giá và phạm vi gia hạn.");
        }
        Reservation reservation = plan.reservation();
        LocalDateTime oldCheckOut = reservation.getCheckOut();
        LocalDateTime newCheckOut = request.getNewCheckOut();
        BigDecimal oldTotal = reservation.getTotalAmount();
        LocalDateTime oldProtectedUntil = reservation.getInventoryProtectedUntil();
        reservation.setCheckOut(newCheckOut);
        PricingV2LifecycleService.Projection applied =
                pricingV2LifecycleService.apply(
                        reservation,
                        newCheckOut,
                        RateSnapshotStage.EXTENSION,
                        PricingTransitionReason.EXTENSION);
        ReservationAddOnService.ExtensionAdjustment serviceAdjustment =
                reservationAddOnService
                        .repriceBookingTimeForExtension(
                                reservation,
                                newCheckOut,
                                applied.packageCycles());
        if (serviceAdjustment.additionalCharge().signum() > 0) {
            reservation.setTotalAmount(
                    reservation.getTotalAmount().add(
                            serviceAdjustment.additionalCharge()));
        }
        if (reservation.getTotalAmount().longValueExact() != plan.quote().newTotal()) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Giá đã thay đổi. Vui lòng xem lại trước khi xác nhận.");
        }
        reservation.setLastActivityAt(LocalDateTime.now());
        reservationRepository.save(reservation);

        Map<String, Object> oldValue = new LinkedHashMap<>();
        oldValue.put("checkOut", oldCheckOut);
        oldValue.put("inventoryProtectedUntil", oldProtectedUntil);
        oldValue.put("totalAmount", oldTotal);
        Map<String, Object> newValue = new LinkedHashMap<>();
        newValue.put("checkOut", newCheckOut);
        newValue.put(
                "inventoryProtectedUntil",
                applied.inventoryProtectedUntil());
        newValue.put(
                "totalAmount",
                reservation.getTotalAmount());
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put(
                "pricingDelta",
                applied.deltaAmount());
        detail.put(
                "serviceDelta",
                serviceAdjustment.additionalCharge());
        detail.put(
                "repricedServiceOrders",
                serviceAdjustment.updatedOrders());
        detail.put(
                "totalDelta",
                reservation.getTotalAmount().subtract(oldTotal));
        detail.put(
                "displayPackage",
                applied.displayPackage().name());
        detail.put(
                "reason",
                hasText(request.getReason())
                        ? request.getReason().trim()
                        : "Khách yêu cầu gia hạn");
        auditService.record(
                reservation,
                "RESERVATION",
                String.valueOf(reservationId),
                ReservationAuditAction.RESERVATION_EXTENDED,
                "Gia hạn lưu trú đến " + newCheckOut,
                oldValue,
                newValue,
                detail,
                UUID.randomUUID().toString(),
                "RESERVATION_EXTENDED:"
                        + reservationId
                        + ":"
                        + newCheckOut);
        eventPublisher.publishEvent(
                new CheckoutReconciliationChangedEvent(
                        reservationId,
                        "RESERVATION_EXTENDED"));
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse rejectConfirmation(
            Long reservationId,
            RejectReservationRequest request) {
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        ensureNoPendingCancellationRefund(reservation);
        if (reservation.getStatus() != ReservationStatus.DRAFT) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ reservation đang chờ xác nhận mới có thể bị từ chối");
        }
        String reason = request != null && request.getReason() != null
                ? request.getReason().trim() : "";
        if (reason.isBlank()) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Lý do từ chối đặt phòng không được để trống");
        }

        long acceptedPaid = getNetPaidAmount(reservationId);
        long existingRequiredRefund = paymentRefundService
                .getOutstandingReservedRefundAmount(reservationId);
        RefundChannel refundChannel = acceptedPaid > 0L
                ? requireStaffRefundChannel(request.getRefundChannel()) : null;
        var decision = cancellationService.capture(reservation, ReservationCancellationReasonCode.STAFF_REJECTED,
                reason, currentOperator(), false);
        if (acceptedPaid > 0L) {
            paymentRefundService.requestCancellationRefund(
                    reservationId,
                    acceptedPaid,
                    refundChannel,
                    "Staff/Admin từ chối booking " + reservation.getReservationCode()
                            + ": " + reason,
                    currentOperator(), acceptedPaid, 0L, "NO_PENALTY", null, decision.getId());
        }
        reservation.setCancellationReason(reason);
        reservation.setCancellationReasonCode("STAFF_REJECTED");
        reservation.setCancellationFee(BigDecimal.ZERO);
        reservation.setRefundableAmount(BigDecimal.valueOf(acceptedPaid + existingRequiredRefund));
        cancellationService.finish(reservation, decision);
        auditService.record(reservation, "RESERVATION", reservationId.toString(), ReservationAuditAction.CANCEL,
                "Đã từ chối đặt phòng và giải phóng phòng. Lý do " + reason
                        + ". Số tiền cần hoàn " + (acceptedPaid + existingRequiredRefund) + " VND",
                Map.of("status", ReservationStatus.DRAFT.name()), Map.of("status", ReservationStatus.CANCELLED.name()),
                Map.of("cancellationId", decision.getId()), null, "STAFF_CANCELLATION:" + decision.getId());
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    private static void validateCheckoutTotal(BigDecimal newTotal) {
        // NUMERIC(12, 2) permits ten whole digits. Validate the resulting bill, including the room.
        if (newTotal.signum() < 0 || newTotal.compareTo(BigDecimal.valueOf(9_999_999_999L)) > 0) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Tổng tiền sau điều chỉnh phải từ 0 đến 9.999.999.999 VND.");
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse updateCheckoutAdditionalFee(Long reservationId, CheckoutRefundRequest request) {
        if (request == null || !hasText(request.getReasonCode()) || !hasText(request.getReason())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Điều chỉnh phụ phí bắt buộc có mã lý do và ghi chú");
        }
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        if (reservation.getStatus() != ReservationStatus.CHECKED_IN) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ có thể điều chỉnh phụ phí khi reservation đang CHECKED_IN");
        }
        ensureNoPendingSettlementPayment(reservationId);
        var funds = paymentRefundService.checkoutFunds(reservationId);
        LocalDateTime now = LocalDateTime.now();
        var checkout = buildCheckoutReconciliation(reservation, now, funds);
        if (request.getReservationVersion() == null || !hasText(request.getPaymentRevision())
                || !Objects.equals(request.getReservationVersion(), checkout.getReservationVersion())
                || !Objects.equals(request.getPaymentRevision(), checkout.getPaymentRevision())
                || !Objects.equals(request.getExpectedTotalAmount(), checkout.getRequiredAmount())
                || !Objects.equals(request.getExpectedAdditionalFee(), checkout.getCheckoutAdditionalFee())) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                    "Bảng kê chưa được tải hoặc đã thay đổi. Hãy kiểm tra lại tổng tiền và phụ phí trước khi lưu.");
        }
        // A revised bill can invalidate an existing unpaid refund proposal. Keep its reservation
        // and review flow intact. A mismatched bank receipt must be handled before repricing.
        if (funds.qrMismatch()) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Hãy xử lý khoản thanh toán lệch trước khi điều chỉnh phụ phí.");
        }
        if (request.getAdditionalFee() == null || request.getAdditionalFee() < 0) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Phụ phí không hợp lệ.");
        }
        applyCheckoutPricing(reservation, now, false);
        long additionalFee = request.getAdditionalFee();
        long allocatedFee = reservationRoomRepository.findAllByReservationId(reservationId).stream()
                .mapToLong(slot -> slot.getDeparture() != null
                        ? slot.getDeparture().getAdditionalFee() : slot.terms().fee()).sum();
        if (additionalFee < allocatedFee) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Đã phân bổ " + allocatedFee + " VND cho các căn. Giảm phần phân bổ trên phiếu còn mở trước khi giảm tổng phụ phí.");
        }
        BigDecimal currentAdditionalFee = reservation.getCheckoutAdditionalFee() != null
                ? reservation.getCheckoutAdditionalFee() : BigDecimal.ZERO;
        BigDecimal oldTotal = reservation.getTotalAmount();
        BigDecimal newTotal = oldTotal.subtract(currentAdditionalFee).add(BigDecimal.valueOf(additionalFee));
        validateCheckoutTotal(newTotal);
        reservation.setTotalAmount(newTotal);
        if (amountOrZero(reservation.getDiscountAmount()).signum() > 0
                && reservation.getTotalAmount().compareTo(reservation.protectedCheckoutAmount()) < 0) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Hãy giảm mức giảm giá của đơn trước khi bớt phụ phí.");
        }
        reservation.setCheckoutAdditionalFee(BigDecimal.valueOf(additionalFee));
        reservation.setRefundableAmount(BigDecimal.ZERO);
        reservationRepository.save(reservation);
        String correlationId = UUID.randomUUID().toString();
        auditService.record(reservation, "RESERVATION", String.valueOf(reservationId),
                ReservationAuditAction.UPDATE_CHECKOUT_FEE,
                "Điều chỉnh phụ phí checkout: " + request.getReason().trim(),
                Map.of(
                        "feeLine", "CHECKOUT_ADDITIONAL_FEE",
                        "amount", currentAdditionalFee.longValue(),
                        "totalAmount", oldTotal.longValue()),
                Map.of(
                        "feeLine", "CHECKOUT_ADDITIONAL_FEE",
                        "amount", additionalFee,
                        "totalAmount", reservation.getTotalAmount().longValue()),
                Map.of(
                        "reasonCode", request.getReasonCode().trim(),
                        "reason", request.getReason().trim()),
                correlationId,
                null);
        eventPublisher.publishEvent(new CheckoutReconciliationChangedEvent(
                reservationId, "CHECKOUT_FEE_UPDATED"));
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse updateCheckoutDiscount(Long reservationId, CheckoutDiscountRequest request) {
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        if (reservation.getStatus() != ReservationStatus.CHECKED_IN) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Chỉ được giảm giá cho đơn đang lưu trú.");
        }
        ensureNoPendingSettlementPayment(reservationId);
        var funds = paymentRefundService.checkoutFunds(reservationId);
        if (funds.blocked() || funds.qrMismatch()) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Hãy xử lý khoản thanh toán hoặc hoàn tiền đang chờ trước khi giảm giá.");
        }
        LocalDateTime now = LocalDateTime.now();
        var checkout = buildCheckoutReconciliation(reservation, now, funds);
        if (!Objects.equals(request.reservationVersion(), checkout.getReservationVersion())
                || !Objects.equals(request.paymentRevision(), checkout.getPaymentRevision())
                || !Objects.equals(request.expectedTotalAmount(), checkout.getRequiredAmount())) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                    "Đơn hoặc thanh toán đã thay đổi. Hãy đối soát lại trước khi giảm giá.");
        }
        BigDecimal discount = request.discountAmount();
        if (discount.signum() < 0 || discount.stripTrailingZeros().scale() > 0
                || discount.compareTo(BigDecimal.valueOf(checkout.getMaxDiscountAmount())) > 0) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Số tiền giảm phải là số nguyên từ 0 đến " + checkout.getMaxDiscountAmount() + " VND.");
        }
        BigDecimal previous = amountOrZero(reservation.getDiscountAmount());
        if (previous.compareTo(discount) == 0) {
            return responseAssembler.withRoomTypeDetailsAndRefundSummary(reservation);
        }
        // Reprice once at the quoted instant. The stored total already includes the old discount.
        applyCheckoutPricing(reservation, now, false);
        BigDecimal oldTotal = reservation.getTotalAmount();
        BigDecimal newTotal = oldTotal.add(previous).subtract(discount);
        validateCheckoutTotal(newTotal);
        reservation.setDiscountAmount(discount);
        reservation.setTotalAmount(newTotal);
        reservationRepository.saveAndFlush(reservation);
        var reasonCode = request.reasonCode() == null ? CheckoutDiscountRequest.Reason.AT_COUNTER : request.reasonCode();
        String note = request.reason() == null ? "" : request.reason().trim();
        auditService.record(reservation, "RESERVATION", reservationId.toString(),
                ReservationAuditAction.UPDATE_CHECKOUT_DISCOUNT,
                "Điều chỉnh giảm giá từ " + previous.longValueExact() + " thành " + discount.longValueExact() + " VND",
                Map.of("discountAmount", previous, "totalAmount", oldTotal),
                Map.of("discountAmount", discount, "totalAmount", newTotal),
                Map.of("reasonCode", reasonCode.name(), "reason", note),
                UUID.randomUUID().toString(), null);
        eventPublisher.publishEvent(new CheckoutReconciliationChangedEvent(reservationId, "CHECKOUT_DISCOUNT_UPDATED"));
        return responseAssembler.withRoomTypeDetailsAndRefundSummary(reservation);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse requestCheckoutRefund(Long reservationId, ReservationRefundRequest request) {
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        if (reservation.getStatus() != ReservationStatus.CHECKED_IN) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ có thể hoàn tiền khi reservation đang CHECKED_IN");
        }
        ensureNoPendingSettlementPayment(reservationId);
        Long version = reservation.getVersion();
        applyCheckoutPricing(reservation, LocalDateTime.now(), false);
        var funds = paymentRefundService.checkoutFunds(reservationId);
        boolean bySource = settlements != null && settlements.managed(reservationId);
        if (bySource && funds.uncovered() == 0) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Hãy chọn đúng nguồn và người nhận trong Đối soát & trả phòng.");
        }
        // Replacing an outside obligation never grants authority over private credit.
        boolean replaceOnly = funds.uncovered() > 0 && (bySource
                || reservationRoomRepository.findAllByReservationId(reservationId).size() > 1);
        long refundableAmount = replaceOnly ? 0L : Math.max(0L, funds.paid() - reservation.getTotalAmount().longValue());
        long uncoveredRequiredRefund = funds.uncovered();
        if (request.getExpectedRefundAmount() != null || request.getPaymentRevision() != null
                || request.getReservationVersion() != null) {
            if (!Objects.equals(request.getExpectedRefundAmount(), refundableAmount + uncoveredRequiredRefund)
                    || !Objects.equals(request.getPaymentRevision(), funds.revision())
                    || request.getReservationVersion() != null && !Objects.equals(request.getReservationVersion(), version)) {
                throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                        "Số tiền hoàn đã thay đổi. Hãy xem lại đối soát và xác nhận số tiền mới.");
            }
        }
        if (uncoveredRequiredRefund > 0L) {
            paymentRefundService.requestRequiredRefundReplacement(
                    reservationId,
                    requireStaffRefundChannel(request.getRefundChannel()),
                    "Tạo lại nghĩa vụ hoàn checkout sau khi refund trước bị hủy",
                    currentOperator(), Boolean.TRUE.equals(request.getChannelChangeConfirmed())
                            && request.getPaymentRevision() != null && request.getReservationVersion() != null);
            uncoveredRequiredRefund = paymentRefundService
                    .getUncoveredRequiredRefundAmount(reservationId);
            if (uncoveredRequiredRefund > 0L) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        String.format("Chưa tạo đủ nghĩa vụ hoàn còn thiếu %,d VND",
                                uncoveredRequiredRefund));
            }
        }
        if (refundableAmount <= 0L) {
            // Retry an already-created checkout refund idempotently. The net-paid
            // calculation intentionally excludes reserved refunds, so the same
            // request would otherwise look like there is no overpayment left.
            if (paymentRefundService.getOutstandingReservedRefundAmount(reservationId) > 0L) {
                reservation.setRefundableAmount(BigDecimal.ZERO);
                reservationRepository.save(reservation);
                return responseAssembler
                        .withRoomTypeDetailsAndRefundSummary(reservation);
            }
            throw new AppException(ErrorCode.INVALID_REQUEST, "Reservation hiện không có tiền thừa để hoàn");
        }
        // getNetPaidAmount đã loại các refund đang reserve, nên đây
        // chính là phần thừa chưa từng được yêu cầu hoàn.
        long amountToRequest = refundableAmount;
        if (amountToRequest > 0L) {
            paymentRefundService.requestReservationRefund(reservationId, amountToRequest,
                    requireStaffRefundChannel(request.getRefundChannel()),
                    "Hoàn tiền thừa khi đối soát checkout reservation " + reservation.getReservationCode(),
                    currentOperator());
            auditService.record(reservation, ReservationAuditAction.REFUND,
                    "Ghi nhận hoàn tiền đối soát checkout: " + amountToRequest
                            + " VND qua " + request.getRefundChannel());
        }
        reservation.setRefundableAmount(BigDecimal.ZERO);
        reservationRepository.save(reservation);
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse markNoShow(Long reservationId) {
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        ensureNoPendingCancellationRefund(reservation);
        if (reservation.getStatus() != ReservationStatus.CONFIRMED) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ reservation CONFIRMED mới có thể chuyển sang NO_SHOW");
        }
        if (reservation.getActualCheckIn() != null) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Reservation đã có actualCheckIn nên không thể đánh dấu NO_SHOW");
        }
        LocalDateTime eligibleAt = noShowEligibleAt(reservation);
        if (LocalDateTime.now().isBefore(eligibleAt)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ có thể ghi nhận no-show từ " + eligibleAt);
        }
        reservation.setStatus(ReservationStatus.NO_SHOW);
        reservationRepository.saveAndFlush(reservation);
        auditService.recordDeskTransition(reservation, ReservationAuditAction.MARK_NO_SHOW, ReservationStatus.CONFIRMED,
                getNetPaidAmount(reservationId), "Ghi nhận khách không đến");
        log.info("Reservation marked NO_SHOW: id={}", reservationId);
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ReservationResponse> getAllReservations() {
        List<Reservation> reservations =
                reservationRepository.findAllWithDetails();
        List<ReservationResponse> responses = responseAssembler
                .withBatchDetailsAndRefundSummary(reservations);
        LocalDateTime now = LocalDateTime.now();
        for (int index = 0; index < reservations.size(); index++) {
            Reservation reservation = reservations.get(index);
            ReservationResponse response = responses.get(index);
            LocalDateTime eligibleAt = noShowEligibleAt(reservation);
            response.setNoShowEligibleAt(eligibleAt);
            response.setNoShowEligible(
                    reservation.getStatus() == ReservationStatus.CONFIRMED
                            && reservation.getActualCheckIn() == null
                            && !now.isBefore(eligibleAt));
        }
        return responses;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReservationResponse updateReservation(Long reservationId, UpdateReservationRequest request, User currentUser) {
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        ensureCanAccessReservation(currentUser, reservation);
        ensureNoPendingCancellationRefund(reservation);

        if (reservation.getStatus() != ReservationStatus.DRAFT) {
            throw new AppException(ErrorCode.RESERVATION_CANNOT_UPDATE);
        }

        if (request.getGuestCount() != null) {
            if (pricingV2LifecycleService.supports(reservation)
                    && !Objects.equals(
                            request.getGuestCount(),
                            reservation.getGuestCount())) {
                throw new AppException(
                        ErrorCode.PRICING_QUOTE_MISMATCH,
                        "Pricing V2 khóa số khách theo báo giá đã cam kết; "
                                + "không thể đổi số khách bằng API cập nhật đơn");
            }
            int totalCapacity = reservation.getRoomTypes().stream()
                    .mapToInt(roomType -> roomType.getQuantity()
                            * Math.max(0, roomType.getRoomType().getMaxGuests() != null
                                    ? roomType.getRoomType().getMaxGuests() : 0))
                    .sum();
            validateCapacity(request.getGuestCount(), totalCapacity);
            reservation.setGuestCount(request.getGuestCount());
        }
        if (request.getNote() != null) {
            reservation.setNote(request.getNote());
        }

        reservationRepository.save(reservation);
        log.info("Reservation updated: id={}", reservationId);
        return responseAssembler
                .withRoomTypeDetailsAndRefundSummary(reservation);
    }

    @Override
    @Transactional(readOnly = true)
    public FinalPaymentResponse calculateFinalPayment(Long reservationId, User currentUser) {
        Reservation reservation = reservationRepository.findByIdWithDetails(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        ensureCanAccessReservation(currentUser, reservation);
        ProjectedCheckout projected = projectCheckout(reservation, LocalDateTime.now());
        long totalAmount = projected.totalAmount();
        var funds = paymentRefundService.checkoutFunds(reservationId);
        long paidAmount = funds.paid();
        long remaining = Math.max(0, totalAmount - paidAmount);
        long refundable = Math.max(0, paidAmount - totalAmount) + funds.uncovered();
        long lateCheckoutFee = projected.lateCheckoutFee();
        long checkoutAdditionalFee = projected.checkoutAdditionalFee();
        long addOnServiceAmount = projected.addOnServiceAmount();
        long earlyCheckoutAdjustment = projected.earlyCheckoutAdjustment();
        long roomCharge = projected.actualRoomCharge();

        return FinalPaymentResponse.builder()
                .reservationId(reservationId)
                .pricingVersion(projected.pricingVersion())
                .totalAmount(totalAmount)
                .roomCharge(roomCharge)
                .plannedRoomCharge(projected.plannedRoomCharge())
                .extraGuestCharge(projected.extraGuestCharge())
                .postCommitmentRoomIncrease(
                        projected.postCommitmentRoomIncrease())
                .paidAmount(paidAmount)
                .remainingAmount(remaining)
                .addOnServiceAmount(addOnServiceAmount)
                .lateCheckoutFee(lateCheckoutFee)
                .refundableAmount(refundable)
                .earlyCheckoutAdjustment(earlyCheckoutAdjustment)
                .checkoutAdditionalFee(checkoutAdditionalFee)
                .discountAmount(amountOrZero(reservation.getDiscountAmount()).longValueExact())
                .refundPending(funds.blocked())
                .fullyPaid(remaining <= 0 && !funds.blocked())
                .build();
    }

    @Override
    @Transactional(readOnly = true)
    public CheckoutReconciliationResponse getCheckoutReconciliation(
            Long reservationId,
            User currentUser) {
        Reservation reservation = reservationRepository.findByIdWithDetails(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        ensureCanAccessReservation(currentUser, reservation);
        return buildCheckoutReconciliation(reservation, LocalDateTime.now(), paymentRefundService.checkoutFunds(reservationId));
    }

    @Override
    @Transactional(readOnly = true)
    public CheckoutReconciliationResponse reconciliationForAutoClose(Long reservationId) {
        var reservation = reservationRepository.findByIdWithDetails(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        return buildCheckoutReconciliation(reservation, LocalDateTime.now(),
                paymentRefundService.checkoutFunds(reservationId));
    }

    @Override
    @Transactional(readOnly = true)
    public long getProjectedCheckoutTotal(Long reservationId) {
        Reservation reservation = reservationRepository.findByIdWithDetails(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        return projectCheckout(reservation, LocalDateTime.now()).totalAmount();
    }

    @Override
    @Transactional
    public ReservationInvoiceResponse getInvoice(Long reservationId, User currentUser) {
        // Serialize invoice creation/read with checkout and another print
        // request. The reservation_id unique constraint remains a last line
        // of defense, not the normal concurrency path for an immutable snapshot.
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        ensureCanAccessReservation(currentUser, reservation);
        if (reservation.getStatus() != ReservationStatus.CHECKED_OUT) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ có thể xuất hóa đơn cho reservation đã CHECKED_OUT");
        }

        return invoiceSnapshotService.findExisting(reservationId)
                .orElseGet(() -> invoiceSnapshotService.createSnapshot(reservation));
    }

    private BigDecimal amountOrZero(BigDecimal amount) {
        return amount != null ? amount : BigDecimal.ZERO;
    }

    private void ensureNoPendingSettlementPayment(Long reservationId) {
        if (reservationRepository.hasOpenRoomFolioCollection(reservationId)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Đơn đang thu tiền trên phiếu từng căn. Hãy hoàn tất hoặc đóng phiếu trước khi quyết toán chung.");
        }
        boolean pendingFinalPayment = paymentTransactionRepository
                .existsByReservationIdAndPurposeAndStatus(
                        reservationId, PaymentPurpose.FINAL_PAYMENT, PaymentStatus.PENDING);
        boolean pendingWalkInPayment = paymentTransactionRepository
                .existsByReservationIdAndPurposeAndStatus(
                        reservationId, PaymentPurpose.WALK_IN, PaymentStatus.PENDING);
        if (pendingFinalPayment || pendingWalkInPayment) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Đang có QR thanh toán cuối còn hiệu lực; hãy hủy/hết hạn QR trước khi sửa phí hoặc checkout");
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Helpers
    // ─────────────────────────────────────────────────────────────────────────
    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private void validateInterval(LocalDateTime checkIn, LocalDateTime checkOut) {
        stayWindowValidationService.validate(checkIn, checkOut);
}

    private void validateFutureDates(LocalDateTime checkIn, LocalDateTime checkOut) {
    validateInterval(checkIn, checkOut);
    if (!checkIn.isAfter(LocalDateTime.now())) {
        throw new AppException(ErrorCode.RESERVATION_CHECKIN_PAST);
    }
}

    private void validateCapacity(Integer guestCount, int totalCapacity) {
        if (guestCount != null && guestCount > totalCapacity) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    String.format("Số khách vượt sức chứa: tối đa %d khách cho các phòng đã chọn", totalCapacity));
        }
    }

    private int roomCapacity(RoomType roomType) {
        return roomType.getMaxGuests() != null ? Math.max(1, roomType.getMaxGuests()) : 2;
    }

    private void requireSellableRoomType(RoomType roomType) {
        if (!Boolean.TRUE.equals(roomType.getActive())) {
            throw new AppException(
                    ErrorCode.ROOM_TYPE_INACTIVE,
                    "Hạng phòng " + roomType.getTypeName()
                            + " đang ngừng hoạt động");
        }
    }

    private void validateReservationRequest(Integer guestCount, List<RoomTypeItemRequest> roomTypes) {
        if (guestCount == null || guestCount < 1) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Số khách phải lớn hơn 0");
        }
        if (roomTypes == null || roomTypes.isEmpty()) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Phải chọn ít nhất một loại phòng");
        }
        Set<Long> roomTypeIds = new HashSet<>();
        for (RoomTypeItemRequest item : roomTypes) {
            if (item == null || item.getRoomTypeId() == null || item.getQuantity() == null || item.getQuantity() < 1) {
                throw new AppException(ErrorCode.INVALID_REQUEST, "Loại phòng và số lượng phải hợp lệ");
            }
            if (!roomTypeIds.add(item.getRoomTypeId())) {
                throw new AppException(ErrorCode.INVALID_REQUEST, "Mỗi loại phòng chỉ được chọn một lần");
            }
        }
    }

    private void validateCustomerProfile(CustomerProfileRequest customer, String missingNameMessage) {
        customerProfileService.validateCustomerProfile(customer, missingNameMessage);
    }

    private void validateWalkInInputDetails(CreateWalkInCheckedInRequest request) {
        if (request == null) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Thiếu dữ liệu tạo walk-in");
        }
        if (request.getCustomerProfileId() == null) {
            CustomerProfileRequest customer = request.getCustomer();
            validateCustomerProfile(customer,
                    "Họ tên khách đại diện không được để trống");
            if (customer.getFullName().trim().length() < 2) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        "Họ tên khách đại diện phải có ít nhất 2 ký tự");
            }
            if (!hasText(customer.getPhone()) || !isValidVietnamesePhone(customer.getPhone())) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        "Số điện thoại khách đại diện phải bắt đầu bằng 0 hoặc +84 và có 9-10 chữ số phía sau");
            }
            if (!hasText(customer.getIdCardNumber())
                    || customer.getIdCardNumber().trim().length() < 4) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        "Số giấy tờ khách đại diện phải có ít nhất 4 ký tự");
            }
        }

        if (request.getRooms() == null) return;
        for (int roomIndex = 0; roomIndex < request.getRooms().size(); roomIndex++) {
            AssignRoomRequest assignment = request.getRooms().get(roomIndex);
            if (assignment == null || assignment.getGuests() == null) continue;
            for (int guestIndex = 0; guestIndex < assignment.getGuests().size(); guestIndex++) {
                GuestRequest guest = assignment.getGuests().get(guestIndex);
                String position = "khách " + (guestIndex + 1)
                        + " của phòng thứ " + (roomIndex + 1);
                if (guest == null || !hasText(guest.getFullName())
                        || guest.getFullName().trim().length() < 2) {
                    throw new AppException(ErrorCode.INVALID_REQUEST,
                            "Họ tên " + position + " phải có ít nhất 2 ký tự");
                }
                if (hasText(guest.getPhone()) && !isValidVietnamesePhone(guest.getPhone())) {
                    throw new AppException(ErrorCode.INVALID_REQUEST,
                            "Số điện thoại " + position + " không hợp lệ");
                }
                if (hasText(guest.getEmail()) && !isValidEmail(guest.getEmail())) {
                    throw new AppException(ErrorCode.INVALID_REQUEST,
                            "Email " + position + " không đúng định dạng");
                }
                if (hasText(guest.getIdCardNumber())
                        && guest.getIdCardNumber().trim().length() < 4) {
                    throw new AppException(ErrorCode.INVALID_REQUEST,
                            "Số giấy tờ " + position + " phải có ít nhất 4 ký tự");
                }
            }
        }
    }

    private boolean isValidVietnamesePhone(String value) {
        if (!hasText(value)) return false;
        String normalized = value.trim().replaceAll("[\\s().-]", "");
        return normalized.matches("^(0|\\+84)[0-9]{9,10}$");
    }

    private boolean isValidEmail(String value) {
        return EmailFormatValidator.isValidOptional(value);
    }


    /**
     * Pricing V2 replays the versioned package policy from immutable line
     * snapshots. Its lifecycle projection owns hourly/daily early repricing and
     * the overnight refund-lock boundary. Legacy reservations keep the
     * existing calculation byte-for-byte through the two old helpers.
     */
    private void applyCheckoutPricing(
            Reservation reservation,
            LocalDateTime now,
            boolean finalCheckout) {
        if (pricingV2LifecycleService.supports(reservation)) {
            if (finalCheckout) {
                pricingV2LifecycleService.apply(
                        reservation,
                        now,
                        RateSnapshotStage.CHECKOUT,
                        PricingTransitionReason.ACTUAL_CHECKOUT);
            } else {
                pricingV2LifecycleService.applyAutomatic(
                        reservation,
                        now,
                        RateSnapshotStage.ADJUSTMENT);
            }
            reservationRepository.save(reservation);
            return;
        }
        var projection = legacyDeparturePricing.project(reservation, now);
        reservation.setTotalAmount(projection.total());
        reservation.setEarlyCheckoutAdjustment(projection.early());
        reservation.setLateCheckoutFee(projection.late());
        reservationRepository.save(reservation);
    }

    /**
     * Read-only projection mirroring the current early/late pricing rules.
     * Checkout still persists these values only while holding the reservation
     * lock; opening a preview never changes financial state.
     */
    private ProjectedCheckout projectCheckout(Reservation reservation, LocalDateTime now) {
        BigDecimal projectedTotal = amountOrZero(reservation.getTotalAmount());
        BigDecimal projectedEarly = amountOrZero(reservation.getEarlyCheckoutAdjustment());
        BigDecimal projectedLate = amountOrZero(reservation.getLateCheckoutFee());
        BigDecimal additionalFee = amountOrZero(reservation.getCheckoutAdditionalFee());
        BigDecimal addOnServiceAmount =
                reservationAddOnService.committedTotal(reservation.getId());

        if (pricingV2LifecycleService.supports(reservation)) {
            LocalDateTime requestedCheckout;
            if (reservation.getStatus() == ReservationStatus.CHECKED_IN
                    && reservation.getActualCheckIn() != null) {
                requestedCheckout = now.isAfter(
                        reservation.getActualCheckIn())
                        ? now
                        : reservation.getActualCheckIn().plusNanos(1);
            } else {
                requestedCheckout = now.isAfter(reservation.getCheckIn())
                        ? now
                        : reservation.getCheckOut();
            }
            PricingV2LifecycleService.Projection projection =
                    pricingV2LifecycleService.project(
                            reservation, requestedCheckout);
            return new ProjectedCheckout(
                    projection.projectedTotalAmount().longValue(),
                    projection.earlyCheckoutAdjustment().longValue(),
                    projection.cumulativePricingIncrease().longValue(),
                    additionalFee.longValue(),
                    addOnServiceAmount.longValue(),
                    projection.plannedRoomCharge().longValue(),
                    projection.actualRoomCharge().longValue(),
                    checkoutRoomChargeLines(projection),
                    projection.extraGuestCharge().longValue(),
                    checkoutExtraGuestLines(projection),
                    projection.cumulativePricingIncrease().longValue(),
                    PricingAlgorithmVersion.MOTEL_PACKAGE_V2);
        }

        long guestCharge = LegacyRoomDeparturePricing.guestCharge(reservation).longValueExact();
        if (reservation.getStatus() == ReservationStatus.CHECKED_IN) {
            var mixed = legacyDeparturePricing.project(reservation, now);
            return new ProjectedCheckout(mixed.total().longValueExact(), mixed.early().longValueExact(), mixed.late().longValueExact(),
                    additionalFee.longValueExact(), addOnServiceAmount.longValueExact(), mixed.planned().longValueExact(),
                    mixed.actualBase().longValueExact(), List.of(), guestCharge, List.of(), mixed.late().longValueExact(), PricingAlgorithmVersion.LEGACY_V1);
        }

        long actualRoomCharge = Math.max(
                0L,
                projectedTotal.longValue()
                        + amountOrZero(reservation.getDiscountAmount()).longValueExact()
                        - amountOrZero(reservation.getTaxAmount()).longValueExact()
                        - projectedLate.longValue()
                        - additionalFee.longValue()
                        - addOnServiceAmount.longValue() - guestCharge);
        return new ProjectedCheckout(
                projectedTotal.longValue(),
                projectedEarly.longValue(),
                projectedLate.longValue(),
                additionalFee.longValue(),
                addOnServiceAmount.longValue(),
                actualRoomCharge + projectedEarly.longValue(),
                actualRoomCharge,
                List.of(),
                guestCharge,
                List.of(),
                projectedLate.longValue(),
                PricingAlgorithmVersion.LEGACY_V1);
    }

    private List<CheckoutExtraGuestChargeLineResponse> checkoutExtraGuestLines(
            PricingV2LifecycleService.Projection projection) {
        return projection.lines().stream()
                .filter(line -> line.finalExtraGuestCharge().signum() > 0
                        || line.breakdown().extraGuestCount() > 0)
                .map(line -> {
                    ReservationRateSnapshot snapshot = line.latest();
                    RoomType roomType = line.reservationLine().getRoomType();
                    int roomQuantity = Math.max(1, snapshot.getRoomQuantity());
                    int includedGuestsPerRoom = Math.max(1, snapshot.getIncludedGuests());
                    return CheckoutExtraGuestChargeLineResponse.builder()
                            .reservationRoomTypeId(line.reservationLine().getId())
                            .roomTypeId(roomType.getId())
                            .roomTypeName(roomType.getTypeName())
                            .roomTypeNameEn(roomType.getTypeNameEn())
                            .roomQuantity(roomQuantity)
                            .actualGuestCount(line.lineGuestCount())
                            .includedGuestsPerRoom(includedGuestsPerRoom)
                            .includedGuestCapacity(Math.multiplyExact(
                                    includedGuestsPerRoom, roomQuantity))
                            .maxGuestsPerRoom(Math.max(
                                    includedGuestsPerRoom,
                                    snapshot.getMaxGuestsSnapshot()))
                            .extraGuestCount(line.breakdown().extraGuestCount())
                            .packageCycles(line.breakdown().packageCycles())
                            .extraGuestPricePerCycle(snapshot.getRateProfile()
                                    .getExtraGuestPrice().longValue())
                            .amount(line.finalExtraGuestCharge().longValue())
                            .build();
                })
                .toList();
    }

    private List<CheckoutRoomChargeLineResponse> checkoutRoomChargeLines(
            PricingV2LifecycleService.Projection projection) {
        return projection.lines().stream()
                .map(line -> {
                    ReservationRoomType reservationLine = line.reservationLine();
                    RoomType roomType = reservationLine.getRoomType();
                    int quantity = Math.max(1, reservationLine.getQuantity());
                    List<CheckoutRoomChargeCycleResponse> cycles = line.breakdown().cycles().stream()
                            .map(cycle -> CheckoutRoomChargeCycleResponse.builder()
                                    .sequence(cycle.sequence())
                                    .appliedPackage(cycle.appliedPackage())
                                    .transitionReason(cycle.transitionReason())
                                    .billableStart(cycle.billableStart())
                                    .billableEnd(cycle.plannedSegmentEnd())
                                    .includedCheckout(cycle.packageIncludedCheckout())
                                    .billableMinutes(cycle.billableMinutes())
                                    .chargedExtraUnits(cycle.chargedExtraUnits())
                                    .unitPrice(cycle.roomChargePerRoom().longValue())
                                    .roomQuantity(quantity)
                                    .amount(cycle.roomChargePerRoom()
                                            .multiply(BigDecimal.valueOf(quantity))
                                            .longValue())
                                    .build())
                            .toList();
                    long cycleSubtotal = cycles.stream()
                            .mapToLong(CheckoutRoomChargeCycleResponse::getAmount)
                            .sum();
                    long finalAmount = line.finalRoomCharge().longValue();
                    return CheckoutRoomChargeLineResponse.builder()
                            .reservationRoomTypeId(reservationLine.getId())
                            .roomTypeId(roomType.getId())
                            .roomTypeName(roomType.getTypeName())
                            .roomTypeNameEn(roomType.getTypeNameEn())
                            .roomQuantity(quantity)
                            .actualGuestCount(line.lineGuestCount())
                            .appliedPackage(line.breakdown().appliedPackage())
                            .transitionReason(line.breakdown().transitionReason())
                            .billableMinutes(line.breakdown().actualMinutes())
                            .firstBlockMinutes(line.latest().getFirstBlockMinutes())
                            .firstBlockPrice(line.latest().getFirstBlockPrice().longValue())
                            .extraUnitMinutes(line.latest().getExtraUnitMinutes())
                            .extraUnitPrice(line.latest().getExtraUnitPrice().longValue())
                            .graceMinutes(line.latest().getGraceMinutes())
                            .overnightPrice(line.latest().getOvernightPrice().longValue())
                            .dailyPrice(line.latest().getDailyPrice().longValue())
                            .cycleSubtotal(cycleSubtotal)
                            .pricingAdjustment(finalAmount - cycleSubtotal)
                            .amount(finalAmount)
                            .cycles(cycles)
                            .build();
                })
                .toList();
    }

    private CheckoutReconciliationResponse buildCheckoutReconciliation(
            Reservation reservation,
            LocalDateTime now,
            PaymentRefundService.CheckoutFunds funds) {
        ProjectedCheckout projected = projectCheckout(reservation, now);
        long acceptedAmount = funds.paid();
        long reservedRefundAmount = funds.reserved();
        long uncoveredRefundAmount = funds.uncovered();
        boolean paymentPending = paymentTransactionRepository
                .existsByReservationIdAndPurposeAndStatus(
                        reservation.getId(), PaymentPurpose.FINAL_PAYMENT, PaymentStatus.PENDING)
                || paymentTransactionRepository.existsByReservationIdAndPurposeAndStatus(
                        reservation.getId(), PaymentPurpose.WALK_IN, PaymentStatus.PENDING);
        long outstandingAmount = Math.max(0L, projected.totalAmount() - acceptedAmount);
        long deltaAmount = acceptedAmount - projected.totalAmount();
        var scoped = settlements == null ? null : settlements.current(reservation);
        if (scoped != null) outstandingAmount = scoped.due();
        long discount = amountOrZero(reservation.getDiscountAmount()).longValueExact();
        long protectedAmount = reservation.protectedCheckoutAmount().longValueExact();
        if (scoped != null) {
            // Shared discounts cannot make money allocated to individual rooms refundable as group funds.
            long privateSurplus = scoped.surplus() - scoped.groupSurplus();
            protectedAmount = Math.max(protectedAmount, acceptedAmount - scoped.free() - privateSurplus);
        }
        List<String> blockers = new ArrayList<>();
        if (scoped != null && scoped.unresolvedTransfer()) {
            blockers.add("Chưa xác định được nguồn tiền chuyển chung. Hãy đối soát trước khi chốt đơn.");
        }
        if (scoped != null && scoped.surplus() > 0) blockers.add("Còn dư theo nguồn " + scoped.surplus() + " VND cần xử lý");
        if (reservation.getStatus() != ReservationStatus.CHECKED_IN) {
            blockers.add("Reservation không ở trạng thái CHECKED_IN");
        }
        boolean roomFolioInProgress = reservation.getStatus() == ReservationStatus.CHECKED_IN
                && reservationRepository.hasOpenRoomFolioCollection(reservation.getId());
        if (roomFolioInProgress) blockers.add("Một phiếu từng căn đang thu tiền. Hãy xử lý phiếu trước khi quyết toán đoàn.");
        if (reservationAddOnService.hasCheckoutBlockers(reservation.getId())) {
            blockers.add("Còn dịch vụ đang REQUESTED hoặc CONFIRMED");
        }
        if (paymentPending) blockers.add("Còn payment cuối đang PENDING");
        if (!funds.blocked() && outstandingAmount > 0L) blockers.add("Còn thiếu " + outstandingAmount + " VND");
        if (deltaAmount > 0L) blockers.add("Còn thừa " + deltaAmount + " VND cần hoàn");
        if (reservedRefundAmount > 0L) {
            blockers.add("Còn " + reservedRefundAmount + " VND đang chờ hoàn tiền");
        }
        if (uncoveredRefundAmount > 0L) {
            blockers.add("Còn " + uncoveredRefundAmount + " VND nghĩa vụ hoàn chưa được tạo lại");
        }
        boolean matched = blockers.isEmpty();
        var review = reservedRefundAmount > 0
                ? paymentRefundService.checkoutReview(reservation.getId()) : null;
        return CheckoutReconciliationResponse.builder()
                .outdatedCheckoutRefundId(review == null ? null : review.proposalId())
                .checkoutPayoutNeedsReview(review != null && review.inProgress())
                .reservationId(reservation.getId())
                .reservationCode(reservation.getReservationCode())
                .calculatedAt(now)
                .paymentRevision(funds.revision())
                .reservationVersion(reservation.getVersion())
                .requiredAmount(projected.totalAmount())
                .acceptedAmount(acceptedAmount)
                .reservedRefundAmount(reservedRefundAmount)
                .uncoveredRefundAmount(uncoveredRefundAmount)
                .previousRefundChannels(uncoveredRefundAmount > 0 ? paymentRefundService.previousChannels(reservation.getId()) : null)
                .outstandingAmount(outstandingAmount)
                .privateSurplus(scoped == null ? 0L : scoped.surplus() - scoped.groupSurplus())
                .deltaAmount(deltaAmount)
                .pricingVersion(projected.pricingVersion())
                .plannedRoomCharge(projected.plannedRoomCharge())
                .actualRoomCharge(projected.actualRoomCharge())
                .roomChargeLines(projected.roomChargeLines())
                .extraGuestCharge(projected.extraGuestCharge())
                .extraGuestLines(projected.extraGuestLines())
                .postCommitmentRoomIncrease(
                        projected.postCommitmentRoomIncrease())
                .lateCheckoutFee(projected.lateCheckoutFee())
                .earlyCheckoutAdjustment(projected.earlyCheckoutAdjustment())
                .checkoutAdditionalFee(projected.checkoutAdditionalFee())
                .discountAmount(discount)
                .maxDiscountAmount(Math.max(0L, projected.totalAmount() + discount - protectedAmount))
                .addOnServiceAmount(projected.addOnServiceAmount())
                .paymentPending(paymentPending)
                .pendingWholeStayAmount(funds.pendingWholeStayAmount())
                .qrMismatch(funds.qrMismatch())
                .roomFolioInProgress(roomFolioInProgress)
                .refundPending(funds.blocked())
                .status(matched
                        ? com.hotel.backend.constant.CheckoutReconciliationStatus.MATCHED
                        : com.hotel.backend.constant.CheckoutReconciliationStatus.MISMATCH)
                .blockingReasons(List.copyOf(blockers))
                .build();
    }

    private long getNetPaidAmount(Long reservationId) {
        return paymentRefundService.getNetPaidAmount(reservationId);
    }

    private record ProjectedCheckout(
            long totalAmount,
            long earlyCheckoutAdjustment,
            long lateCheckoutFee,
            long checkoutAdditionalFee,
            long addOnServiceAmount,
            long plannedRoomCharge,
            long actualRoomCharge,
            List<CheckoutRoomChargeLineResponse> roomChargeLines,
            long extraGuestCharge,
            List<CheckoutExtraGuestChargeLineResponse> extraGuestLines,
            long postCommitmentRoomIncrease,
            PricingAlgorithmVersion pricingVersion) {}

    private String currentOperator() {
        var authentication = org.springframework.security.core.context.SecurityContextHolder
                .getContext().getAuthentication();
        return authentication != null && hasText(authentication.getName())
                ? authentication.getName() : "hotel_system";
    }

    private LocalDateTime noShowEligibleAt(Reservation reservation) {
        LocalDateTime graceEnd = reservation.getCheckIn()
                .plusMinutes(Math.max(0L, noShowGraceMinutes));
        return graceEnd.isAfter(reservation.getCheckOut()) ? reservation.getCheckOut() : graceEnd;
    }

    private void ensureCanAccessReservation(User currentUser, Reservation reservation) {
        ensureCanAccessReservation(currentUser, reservation, null);
    }

    private void ensureCanAccessReservation(User currentUser, Reservation reservation, String guestToken) {
        if (currentUser == null && hasText(guestToken) && guestToken.equals(reservation.getGuestToken())) {
            return;
        }
        if (currentUser == null) {
            throw new AppException(ErrorCode.RESERVATION_NOT_OWNER);
        }
        if (List.of(UserType.ADMIN, UserType.STAFF).contains(currentUser.getType())) {
            return;
        }
        if (reservation.getCustomerProfile() == null
                || reservation.getCustomerProfile().getLinkedUser() == null
                || !reservation.getCustomerProfile().getLinkedUser().getId().equals(currentUser.getId())) {
            throw new AppException(ErrorCode.RESERVATION_NOT_OWNER);
        }
    }
    private long getRequiredDepositAmount(Reservation reservation) {
        if (reservation.getRequiredInitialPayment() != null
                && reservation.getRequiredInitialPayment().signum() > 0) {
            return reservation.getRequiredInitialPayment()
                    .setScale(0, RoundingMode.CEILING).longValue();
        }
        return reservation.getTotalAmount()
                .multiply(BigDecimal.valueOf(0.5))
                .setScale(0, RoundingMode.CEILING)
                .longValue();
    }

    private CancellationAmounts resolveCancellationAmounts(
            CancelReservationRequest request,
            long originalAmount,
            String fallbackPolicyNote) {
        if (request == null) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Thiếu quyết định phí hủy");
        }
        long safeOriginalAmount = Math.max(0L, originalAmount);
        boolean refundRequested = Boolean.TRUE.equals(request.getRefundPayment());
        long penaltyAmount = refundRequested
                ? request.getCancellationPenaltyAmount() != null
                ? request.getCancellationPenaltyAmount() : 0L
                : safeOriginalAmount;
        if (penaltyAmount < 0L || penaltyAmount > safeOriginalAmount) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    String.format("Phí phạt phải nằm trong khoảng 0 đến %,d VND", safeOriginalAmount));
        }

        String reasonCode = hasText(request.getPenaltyReasonCode())
                ? request.getPenaltyReasonCode().trim()
                : penaltyAmount == 0L
                ? "NO_PENALTY"
                : refundRequested
                ? null
                : "FULL_FORFEITURE";
        String policyNote = hasText(request.getPenaltyNote())
                ? request.getPenaltyNote().trim()
                : !refundRequested && hasText(fallbackPolicyNote)
                ? fallbackPolicyNote.trim()
                : null;
        if (penaltyAmount > 0L && (!hasText(reasonCode) || !hasText(policyNote))) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Phí phạt lớn hơn 0 bắt buộc có loại chính sách và căn cứ áp dụng");
        }

        return new CancellationAmounts(
                safeOriginalAmount,
                penaltyAmount,
                safeOriginalAmount - penaltyAmount,
                reasonCode,
                policyNote);
    }

    private Map<String, Object> cancellationAuditDetail(
            CancellationAmounts amounts,
            RefundChannel refundChannel) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("currency", "VND");
        detail.put("originalAmount", amounts.originalAmount());
        detail.put("penaltyAmount", amounts.penaltyAmount());
        detail.put("refundAmount", amounts.refundAmount());
        detail.put("policyApplied", amounts.policyApplied());
        detail.put("policyNote", amounts.policyNote());
        detail.put("refundChannel", refundChannel != null ? refundChannel.name() : null);
        return detail;
    }

    private record CancellationAmounts(
            long originalAmount,
            long penaltyAmount,
            long refundAmount,
            String policyApplied,
            String policyNote) {}

    private RefundChannel requireStaffRefundChannel(RefundChannel channel) {
        if (channel == null || !List.of(RefundChannel.MANUAL_BANK_TRANSFER, RefundChannel.CASH_AT_COUNTER)
                .contains(channel)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Vui lòng chọn hoàn tiền mặt tại quầy hoặc QR/chuyển khoản ngân hàng");
        }
        return channel;
    }

    /**
     * Khách online đã khai tài khoản nhận tiền khi gửi yêu cầu hủy, vì vậy bước
     * staff duyệt luôn đi qua QR thủ công. Client cũ được phép bỏ trống field;
     * mọi giá trị khác QR đều bị từ chối để không đổi kênh sang tiền mặt.
     */
    private RefundChannel requireOnlineCancellationRefundChannel(RefundChannel channel) {
        if (channel != null && channel != RefundChannel.MANUAL_BANK_TRANSFER) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Yêu cầu hủy online chỉ được hoàn bằng QR");
        }
        return RefundChannel.MANUAL_BANK_TRANSFER;
    }

    private void ensureNoPendingCancellationRefund(Reservation reservation) {
        if (reservation != null
                && ReservationCancellationReasonCode.isRefundPending(
                reservation.getCancellationReasonCode())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Reservation đang chờ hoàn tiền hoàn tất; không thể thực hiện hành động khác");
        }
    }

    private void releaseReservationHolds(Reservation reservation) {
        reservation.getRoomTypes().forEach(rrt -> {
            RoomHold hold = rrt.getRoomHold();
            if (hold != null && List.of(HoldStatus.ACTIVE, HoldStatus.CONVERTED).contains(hold.getStatus())) {
                hold.setStatus(HoldStatus.RELEASED);
                roomHoldRepository.save(hold);
            }
        });
    }

    private void ensureRoomHasNoOverlappingAssignment(Room room, Reservation reservation) {
        boolean hasOverlap = reservationRoomRepository.existsOverlappingRoomAssignment(
                room.getId(),
                reservation.getId(),
                availabilityStart(reservation),
                availabilityEnd(reservation),
                List.of(AssignStatus.ASSIGNED, AssignStatus.CHECKED_IN));

        if (hasOverlap) {
            throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE,
                    String.format("Phòng '%s' đã được gán cho đặt phòng khác trong khoảng thời gian này",
                            room.getRoomName()));
        }
    }

    private void checkAvailabilityOrThrow(RoomType roomType, int requested,
                                          LocalDateTime checkIn, LocalDateTime checkOut,
                                          Long excludeReservationId) {
        int available = availableRooms(roomType, checkIn, checkOut, excludeReservationId);
        if (available < requested) {
            throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE,
                    String.format("Loại phòng '%s' chỉ còn %d phòng trống", roomType.getTypeName(), available));
        }
    }

    private boolean hasAvailability(RoomType roomType, int requested,
                                    LocalDateTime checkIn, LocalDateTime checkOut,
                                    Long excludeReservationId) {
        return availableRooms(roomType, checkIn, checkOut, excludeReservationId) >= requested;
    }

    private int availableRooms(RoomType roomType,
                               LocalDateTime checkIn,
                               LocalDateTime checkOut,
                               Long excludeReservationId) {
        LocalDateTime now = PaymentUtil.hotelNow();
        boolean immediate = excludeReservationId == null && !checkIn.isAfter(now);
        int total = roomTypeRepository.countAvailableRoomsByType(roomType.getId(), immediate);
        var demand = roomInventoryService.demand(checkIn, Map.of(roomType.getId(), checkOut), excludeReservationId, now)
                .getOrDefault(roomType.getId(), RoomInventoryService.Demand.NONE);
        return Math.max(0, total - demand.total());
    }

    /**
     * Pricing V2 may reserve inventory beyond the customer's displayed
     * checkout (the right to use the purchased package). Legacy reservations keep
     * their original checkout boundary because the new column is null.
     */
    private LocalDateTime availabilityStart(Reservation reservation) {
        LocalDateTime actualCheckIn = reservation.getActualCheckIn();
        return actualCheckIn != null
                && actualCheckIn.isBefore(reservation.getCheckIn())
                ? actualCheckIn
                : reservation.getCheckIn();
    }

    private LocalDateTime availabilityEnd(Reservation reservation) {
        LocalDateTime protectedUntil = reservation.getInventoryProtectedUntil();
        return protectedUntil != null && protectedUntil.isAfter(reservation.getCheckOut())
                ? protectedUntil
                : reservation.getCheckOut();
    }

    private String generateCode() {
        String code;
        do {
            code = "RES-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        } while (reservationRepository.existsByReservationCode(code));
        return code;
    }

    private String generateGuestToken() {
        String token;
        do {
            token = UUID.randomUUID().toString();
        } while (reservationRepository.existsByGuestToken(token));
        return token;
    }

    // Inner record tạm để truyền data giữa các bước
    private record RoomTypeWithPrice(
            RoomType roomType,
            int quantity,
            BigDecimal price,
            BigDecimal subtotal,
            Integer lineGuestCount,
            BigDecimal minimumCommittedRoomCharge,
            com.hotel.backend.constant.StayPackage maxPackageReached) {}
}
