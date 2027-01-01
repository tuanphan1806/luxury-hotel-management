package com.hotel.backend.integration;

import org.springframework.security.access.AccessDeniedException;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.constant.*;
import com.hotel.backend.dto.request.*;
import com.hotel.backend.dto.response.FinalPaymentResponse;
import com.hotel.backend.dto.response.ReservationResponse;
import com.hotel.backend.dto.response.WalkInReservationResponse;
import com.hotel.backend.entity.*;
import com.hotel.backend.repository.*;
import com.hotel.backend.scheduled.RoomHoldExpiryScheduler;
import com.hotel.backend.service.PaymentRefundService;
import com.hotel.backend.service.PaymentService;
import com.hotel.backend.dto.response.DepositRecovery;
import com.hotel.backend.service.RefundRecipientService;
import com.hotel.backend.service.ReservationService;
import com.hotel.backend.service.CheckoutProjectionPort;
import com.hotel.backend.service.RoomInventoryService;
import com.hotel.backend.service.CashierShiftService;
import com.hotel.backend.service.ReservationAuditCorrectionService;
import com.hotel.backend.service.ReservationAuditService;
import com.hotel.backend.controller.AdminAuditController;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import java.util.concurrent.*;
import static com.hotel.backend.service.ReservationAuditCorrectionService.Operation.*;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import com.hotel.backend.util.PaymentUtil;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.hotel.backend.integration.ReservationPhoneFixture.uniquePhone;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the reservation business branches that are easy to miss when testing
 * only the HTTP happy path. Each test rolls back its own data so scenarios can
 * be run independently and in any order.
 */
@SpringBootTest(properties = {
        "hotel.pricing.engine-v2-enabled=true",
        "hotel.pricing.engine-v2-room-type-codes=*"
})
@ActiveProfiles("test")
@Transactional
class ReservationScenarioIntegrationTest {

    @Autowired ReservationService reservationService;
    @Autowired CheckoutProjectionPort projection;
    @Autowired RoomInventoryService roomInventory;
    @Autowired ReservationRepository reservationRepository;
    @Autowired ReservationRoomTypeRepository reservationRoomTypeRepository;
    @Autowired ReservationRoomRepository reservationRoomRepository;
    @Autowired RoomTypeRepository roomTypeRepository;
    @Autowired RoomRateProfileRepository roomRateProfileRepository;
    @Autowired StayPolicyVersionRepository stayPolicyVersionRepository;
    @Autowired RoomRepository roomRepository;
    @Autowired RoomHoldRepository roomHoldRepository;
    @Autowired PaymentTransactionRepository paymentTransactionRepository;
    @Autowired PaymentRefundRepository paymentRefundRepository;
    @Autowired PaymentProviderEventRepository paymentProviderEventRepository;
    @Autowired MediaAssetRepository mediaAssetRepository;
    @Autowired GuestRepository guestRepository;
    @Autowired UserRepository userRepository;
    @Autowired CustomerProfileRepository customerProfileRepository;
    @Autowired ReservationInvoiceRepository reservationInvoiceRepository;
    @Autowired RoomHoldExpiryScheduler roomHoldExpiryScheduler;
    @Autowired PaymentRefundService paymentRefundService;
    @Autowired PaymentService paymentService;
    @Autowired RefundRecipientService refundRecipientService;
    @Autowired com.hotel.backend.service.ReservationCancellationService recovery;
    @Autowired com.hotel.backend.service.BookingNoticeService bookingNotices;
    @Autowired com.hotel.backend.service.RefundRecipientAccessService recipientAccess;
    @Autowired ReservationAuditLogRepository recipientAudit;
    @Autowired AuditNotificationOutboxRepository outbox;
    @Autowired EntityManager entityManager;
    @Autowired CashierShiftService cashierShiftService;
    @Autowired ReservationAuditCorrectionService corrections;
    @Autowired ReservationAuditService audit;
    @Autowired AdminAuditController auditController;
    @Autowired TransactionTemplate transaction;

    private ReservationAuditLog latestEvent(long id, ReservationAuditAction action) {
        return recipientAudit.findByReservationIdOrderByOccurredAtUtcDescIdDesc(id).stream()
                .filter(row -> row.getAction() == action).findFirst().orElseThrow();
    }

    private void markLateArrival(Reservation booking) {
        var now = LocalDateTime.now();
        booking.setCheckIn(now.minusHours(7));
        booking.setCheckOut(now.plusHours(4));
        booking.setInventoryProtectedUntil(now.plusHours(4));
        booking.setDisplayPackageSummary(StayPackage.OVERNIGHT);
        reservationService.markNoShow(booking.getId());
    }

    private int occupied(RoomType type) {
        var now = LocalDateTime.now();
        return roomInventory.demand(now, Map.of(type.getId(), now.plusHours(4)), null, now)
                .getOrDefault(type.getId(), RoomInventoryService.Demand.NONE).total();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void auditCorrectionPreservesDepositAndRoomCountAfterReload(boolean noShow) {
        var type = roomType(2);
        room(type);
        room(type);
        var booking = confirmedReservation(customer(), type, 2, 2);
        long id = booking.getId();
        if (noShow) markLateArrival(booking);
        var source = latestEvent(id, noShow ? ReservationAuditAction.MARK_NO_SHOW : ReservationAuditAction.CONFIRM);
        long paid = depositAmount(booking);
        var preview = corrections.preview(source.getId());
        assertNull(preview.blocker());
        assertEquals(noShow ? UNDO_NO_SHOW : UNDO_CONFIRMATION, preview.operation());
        assertEquals(2, preview.rooms());
        assertEquals(paid, preview.netPaid());
        assertEquals(noShow ? 0 : 2, occupied(type));
        var originalHold = holdOf(id).getId();
        var originalPayments = paymentTransactionRepository.findByReservationId(id).size();
        var result = corrections.correct(source.getId(), preview.version(), "Nhân viên chọn nhầm đơn");
        reloadPersistenceContext();
        assertEquals(result.result(), corrections.preview(source.getId()).result());
        assertEquals(result.result(), corrections.correct(source.getId(), preview.version(), "Bấm lần nữa").result());
        assertEquals(noShow ? ReservationStatus.CONFIRMED : ReservationStatus.DRAFT,
                reservationRepository.findById(id).orElseThrow().getStatus());
        assertEquals(2, occupied(type));
        assertEquals(paid, paymentRefundService.getNetPaidAmount(id));
        assertEquals(originalHold, holdOf(id).getId());
        assertEquals(HoldStatus.CONVERTED, holdOf(id).getStatus());
        assertEquals(originalPayments, paymentTransactionRepository.findByReservationId(id).size());
        assertTrue(paymentRefundRepository.findByReservationId(id).isEmpty());
        if (!noShow) {
            reservationService.confirmReservation(id);
            assertEquals(2, occupied(type));
            assertEquals(paid, paymentRefundService.getNetPaidAmount(id));
            assertNotEquals(source.getId(), latestEvent(id, ReservationAuditAction.CONFIRM).getId());
            assertNotNull(corrections.preview(source.getId()).result());
        }
    }

    @Test
    void auditNoShowChecksTheLastRoomAgainWhenSaving() {
        var type = roomType(2);
        room(type);
        var booking = confirmedReservation(customer(), type, 1, 1);
        markLateArrival(booking);
        var source = latestEvent(booking.getId(), ReservationAuditAction.MARK_NO_SHOW);
        var preview = corrections.preview(source.getId());
        assertNull(preview.blocker());
        var other = confirmedReservation(customer(), type, 1, 1);
        var error = assertThrows(AppException.class, () -> corrections.correct(source.getId(), preview.version(), "Khách đã đến"));
        assertTrue(error.getMessage().contains("hiện còn 0"));
        reloadPersistenceContext();
        assertEquals(ReservationStatus.NO_SHOW, reservationRepository.findById(booking.getId()).orElseThrow().getStatus());
        assertEquals(ReservationStatus.CONFIRMED, reservationRepository.findById(other.getId()).orElseThrow().getStatus());
        assertEquals(1, occupied(type));
        assertNull(corrections.preview(source.getId()).result());
    }

    @Test
    void auditConfirmationRejectsLaterMoneyAndUnrelatedConfirmationRows() {
        var type = roomType(2);
        room(type);
        var booking = confirmedReservation(customer(), type, 1, 1);
        var source = latestEvent(booking.getId(), ReservationAuditAction.CONFIRM);
        var preview = corrections.preview(source.getId());
        successfulPayment(booking, 10_000, PaymentPurpose.DEPOSIT);
        assertTrue(corrections.preview(source.getId()).blocker().contains("thanh toán"));
        assertThrows(AppException.class, () -> corrections.correct(source.getId(), preview.version(), "Nhầm"));
        var unrelated = audit.record(booking, ReservationAuditAction.CONFIRM, "Đơn mới thay cho đơn cũ");
        assertEquals(VIEW_ONLY, corrections.preview(unrelated.getId()).operation());
        assertThrows(AppException.class, () -> corrections.correct(unrelated.getId(), preview.version(), "Nhầm"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void auditCancellationOpensTheExactCaseAndRestoresItsOriginalStatus(boolean rejected) {
        var type = roomType(2);
        room(type);
        var booking = confirmedReservation(customer(), type, 1, 1);
        long id = booking.getId();
        if (rejected) {
            booking.setStatus(ReservationStatus.DRAFT);
            var request = new RejectReservationRequest();
            request.setReason("Quầy chọn nhầm đơn");
            request.setRefundChannel(RefundChannel.MANUAL_BANK_TRANSFER);
            reservationService.rejectConfirmation(id, request);
        } else reservationService.cancelByStaff(id, cancellation("Quầy chọn nhầm đơn", true));
        long caseId = recovery.details(id).cancellationId();
        var source = recipientAudit.findByDedupKey("STAFF_CANCELLATION:" + caseId).orElseThrow();
        var beforeRestore = corrections.preview(source.getId());
        assertEquals(OPEN_CANCELLATION, beforeRestore.operation());
        assertEquals(caseId, beforeRestore.cancellationId());
        assertEquals(depositAmount(booking), beforeRestore.totalAccepted());
        assertEquals(0L, beforeRestore.netPaid());
        assertEquals(0, occupied(type));
        var request = recovery.request(id, caseId, "Khách vẫn muốn ở", "Điện thoại", true, "Staff");
        recovery.decide(id, request.getId(), "approve", "Kiểm tra chưa chi", "Admin");
        reloadPersistenceContext();
        var result = corrections.preview(source.getId());
        assertNotNull(result.result());
        assertEquals(rejected ? ReservationStatus.DRAFT : ReservationStatus.CONFIRMED, result.status());
        assertEquals(1, occupied(type));
        assertEquals(depositAmount(booking), result.netPaid());
        assertEquals(beforeRestore.totalAccepted(), result.totalAccepted());
        assertEquals(HoldStatus.CONVERTED, holdOf(id).getStatus());
        assertTrue(paymentRefundRepository.findByReservationId(id).get(0).isVoidedByRestoration());
        reservationService.cancelByStaff(id, cancellation("Lần hủy khác", true));
        assertEquals(VIEW_ONLY, corrections.preview(source.getId()).operation());
        assertEquals(result.result(), corrections.preview(source.getId()).result());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"STAFF", "CUSTOMER"})
    void auditCorrectionIsAdminOnly(String role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(role, null,
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_" + role))));
        try {
            assertThrows(AccessDeniedException.class, () -> auditController.preview(1));
            assertThrows(AccessDeniedException.class, () -> auditController.correct(1, new AdminAuditController.CorrectionRequest(0L, "Nhầm")));
        } finally { SecurityContextHolder.clearContext(); }
    }

    private record Race(long bookingId, long sourceId, long version, Long caseId, long paid,
                        RoomType type, List<User> admins) {}

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"confirm", "noShow", "cancel"})
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void auditTwoAdminsProduceOneCorrection(String kind) throws Exception {
        var race = transaction.execute(tx -> {
            var type = roomType(2);
            room(type);
            var booking = confirmedReservation(customer(), type, 1, 1);
            long id = booking.getId();
            var source = latestEvent(id, ReservationAuditAction.CONFIRM);
            Long caseId = null;
            if (kind.equals("noShow")) {
                markLateArrival(booking);
                source = latestEvent(id, ReservationAuditAction.MARK_NO_SHOW);
            } else if (kind.equals("cancel")) {
                reservationService.cancelByStaff(id, cancellation("Nhầm đơn", true));
                caseId = recovery.details(id).cancellationId();
                source = recipientAudit.findByDedupKey("STAFF_CANCELLATION:" + caseId).orElseThrow();
            }
            return new Race(id, source.getId(), corrections.preview(source.getId()).version(), caseId, depositAmount(booking),
                    type, List.of(userRepository.save(admin()), userRepository.save(admin())));
        });
        var ready = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var jobs = race.admins().stream().map(actor -> pool.submit(() -> {
                SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor, null,
                        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN"))));
                try {
                    ready.await(10, TimeUnit.SECONDS);
                    if (race.caseId() != null) {
                        var request = recovery.request(race.bookingId(), race.caseId(), "Khách đồng ý",
                                "Tại quầy", true, actor.getUsername());
                        ready.await(10, TimeUnit.SECONDS);
                        recovery.decide(race.bookingId(), request.getId(), "approve", "Đã kiểm tra " + actor.getId(), actor.getUsername());
                    } else {
                        auditController.correct(race.sourceId(), new AdminAuditController.CorrectionRequest(race.version(), "Nhầm " + actor.getId()));
                    }
                    return corrections.preview(race.sourceId()).result().auditId();
                } finally { SecurityContextHolder.clearContext(); }
            })).toList();
            assertEquals(jobs.get(0).get(20, TimeUnit.SECONDS), jobs.get(1).get(20, TimeUnit.SECONDS));
            transaction.executeWithoutResult(tx -> {
                var rows = recipientAudit.findByReservationIdOrderByOccurredAtUtcDescIdDesc(race.bookingId()).stream()
                        .filter(row -> row.getAction() == ReservationAuditAction.RESERVATION_CORRECTED).toList();
                assertEquals(1, rows.size());
                assertTrue(race.admins().stream().anyMatch(admin -> admin.getId().equals(rows.get(0).getActorUserId())));
                assertEquals(race.sourceId(), rows.get(0).getDetailJson().path("sourceAuditId").longValue());
                if (race.caseId() != null) {
                    assertEquals(1L, entityManager.createQuery("select count(r) from ReservationRestoration r where r.cancellationId=:id",
                            Long.class).setParameter("id", race.caseId()).getSingleResult());
                    assertEquals(1L, outbox.findByReservationIdOrderByIdDesc(race.bookingId()).stream()
                            .filter(notice -> "BOOKING_RESTORED".equals(notice.getNotificationType())).count());
                }
                assertEquals(race.paid(), paymentRefundService.getNetPaidAmount(race.bookingId()));
                assertEquals(1, occupied(race.type()));
                assertEquals(kind.equals("confirm") ? ReservationStatus.DRAFT : ReservationStatus.CONFIRMED,
                        reservationRepository.findById(race.bookingId()).orElseThrow().getStatus());
            });
        } finally { pool.shutdownNow(); }
    }

    @Test
    void onlineReservationRejectsPastCheckIn() {
        RoomType roomType = roomType(2);
        User customer = customer();

        CreateReservationRequest request = onlineRequest(
                roomType, 1, 1,
                LocalDateTime.now().minusMinutes(1),
                LocalDateTime.now().plusHours(2));

        assertThrows(RuntimeException.class,
                () -> reservationService.createReservation(customer, request));
    }

    @Test
    void capacityRejectsGuestCountAboveSelectedRoomCapacity() {
        RoomType roomType = roomType(2);
        room(roomType);
        User customer = customer();

        CreateReservationRequest request = onlineRequest(
                roomType, 1, 3,
                LocalDateTime.now().plusHours(1),
                LocalDateTime.now().plusHours(3));

        assertThrows(RuntimeException.class,
                () -> reservationService.createReservation(customer, request));
    }

    @Test
    void reservationDoesNotHoldUntilQrAndFirstQrBlocksSecondQr() {
        RoomType roomType = roomType(2);
        room(roomType);
        LocalDateTime checkIn = LocalDateTime.now().plusHours(1);
        LocalDateTime checkOut = checkIn.plusHours(2);

        ReservationResponse first = reservationService.createReservation(
                customer(), onlineRequest(roomType, 1, 1, checkIn, checkOut));
        ReservationResponse second = reservationService.createReservation(
                customer(), onlineRequest(roomType, 1, 1,
                        checkIn.plusMinutes(30), checkOut.plusMinutes(30)));
        assertEquals(ReservationStatus.PAYMENT_PENDING, first.getStatus());
        assertNull(holdOfOrNull(first.getId()),
                "Nhập xong thông tin nhưng chưa mở QR thì không được giữ phòng");
        assertNull(holdOfOrNull(second.getId()));

        reservationService.activatePaymentHolds(first.getId(), PaymentUtil.hotelNow().plusMinutes(5));
        assertEquals(HoldStatus.ACTIVE, holdOf(first.getId()).getStatus());
        assertThrows(RuntimeException.class, () -> reservationService.activatePaymentHolds(
                second.getId(), PaymentUtil.hotelNow().plusMinutes(5)));
    }

    @Test
    void depositRecoveryDistinguishesOwnerOfLastRoomFromUnpaidBookingWithoutHold() {
        var type = roomType(2);
        room(type);
        var start = LocalDateTime.now().plusDays(1);
        var owner = customer();
        var other = customer();
        var first = reservationService.createReservation(owner, onlineRequest(type, 1, 1, start, start.plusHours(2)));
        var second = reservationService.createReservation(other, onlineRequest(type, 1, 1, start, start.plusHours(2)));
        assertEquals(DepositRecovery.State.RETRY, reservationService.depositRecovery(second.getId(), other, null).state());
        var request = new PaymentRequest();
        request.setBookingId(first.getId());
        request.setProvider(PaymentProvider.SEPAY);
        request.setPurpose(PaymentPurpose.DEPOSIT);
        var qr = paymentService.createPayment(request, new org.springframework.mock.web.MockHttpServletRequest(), owner, null);
        reloadPersistenceContext();
        assertEquals(new DepositRecovery(DepositRecovery.State.RESUME, qr.getTransactionId()),
                reservationService.depositRecovery(first.getId(), owner, null));
        assertEquals(DepositRecovery.State.NO_STOCK, reservationService.depositRecovery(second.getId(), other, null).state());
        assertNull(holdOfOrNull(second.getId()));
        assertTrue(paymentTransactionRepository.findByReservationId(second.getId()).isEmpty());
        assertThrows(com.hotel.backend.exception.AppException.class,
                () -> reservationService.depositRecovery(first.getId(), other, null));
    }

    @Test
    void qrHoldUsesFiveMinutesAndAbandonReleasesImmediately() {
        RoomType roomType = roomType(2);
        room(roomType);
        User customer = customer();
        ReservationResponse created = createOnline(customer, roomType, 1, 1);
        assertNull(holdOfOrNull(created.getId()));

        PaymentRequest request = new PaymentRequest();
        request.setBookingId(created.getId());
        request.setProvider(PaymentProvider.SEPAY);
        request.setPurpose(PaymentPurpose.DEPOSIT);
        var hotelZone = java.time.ZoneId.of("Asia/Ho_Chi_Minh");
        var beforeQr = LocalDateTime.now(hotelZone);
        var payment = paymentService.createPayment(
                request, new org.springframework.mock.web.MockHttpServletRequest(), customer, null);
        reloadPersistenceContext();

        RoomHold activeHold = holdOf(created.getId());
        var saved = paymentTransactionRepository.findById(payment.getTransactionId()).orElseThrow();
        assertEquals(activeHold.getExpiresAt(), saved.getExpiresAt());
        assertEquals(activeHold.getExpiresAt().atZone(hotelZone).toInstant(), saved.getExpiresAtUtc());
        assertTrue(saved.hasLiveExpiry());
        assertEquals(HoldStatus.ACTIVE, activeHold.getStatus());
        assertFalse(activeHold.getExpiresAt().isBefore(beforeQr.plusMinutes(4).plusSeconds(50)));
        assertFalse(activeHold.getExpiresAt().isAfter(beforeQr.plusMinutes(5).plusSeconds(10)));

        paymentService.abandonPendingPayment(payment.getTransactionId(), customer, null);
        reloadPersistenceContext();

        assertEquals(HoldStatus.RELEASED, holdOf(created.getId()).getStatus());
        assertEquals(PaymentStatus.CANCELLED,
                paymentTransactionRepository.findById(payment.getTransactionId()).orElseThrow().getStatus());
        assertEquals(ReservationStatus.CANCELLED,
                reservationRepository.findById(created.getId()).orElseThrow().getStatus());
    }

    /**
     * Khách được chọn cọc 50% hoặc trả trước 100%; backend phải snapshot đúng
     * số tiền cần thu để QR và callback không tự tính lại theo dữ liệu frontend.
     */
    @Test
    void onlinePaymentPlanSnapshotsFiftyPercentOrFullTotal() {
        RoomType roomType = roomType(2);
        room(roomType);
        LocalDateTime checkIn = LocalDateTime.now().plusHours(1);
        LocalDateTime checkOut = checkIn.plusHours(2);

        CreateReservationRequest depositRequest = onlineRequest(
                roomType, 1, 1, checkIn, checkOut);
        ReservationResponse deposit = reservationService.createReservation(customer(), depositRequest);
        assertEquals(PaymentPlan.DEPOSIT_50, deposit.getPaymentPlan());
        assertEquals(deposit.getTotalAmount().multiply(BigDecimal.valueOf(0.5))
                        .setScale(0, RoundingMode.CEILING),
                deposit.getRequiredInitialPayment().setScale(0, RoundingMode.CEILING));

        CreateReservationRequest fullRequest = onlineRequest(
                roomType, 1, 1, checkIn.plusMinutes(5), checkOut.plusMinutes(5));
        fullRequest.setPaymentPlan(PaymentPlan.PREPAY_100);
        ReservationResponse full = reservationService.createReservation(customer(), fullRequest);
        assertEquals(PaymentPlan.PREPAY_100, full.getPaymentPlan());
        assertEquals(full.getTotalAmount().setScale(0, RoundingMode.CEILING),
                full.getRequiredInitialPayment().setScale(0, RoundingMode.CEILING));
    }

    @Test
    void confirmRequiresACompletedDeposit() {
        RoomType roomType = roomType(2);
        room(roomType);
        ReservationResponse created = createOnline(customer(), roomType, 1, 1);

        assertEquals(ReservationStatus.PAYMENT_PENDING, created.getStatus());
        assertThrows(RuntimeException.class,
                () -> reservationService.confirmReservation(created.getId()));
    }

    @Test
    void successfulDepositConvertsHoldAndAllowsConfirmation() {
        RoomType roomType = roomType(2);
        room(roomType);
        User customer = customer();
        ReservationResponse created = createOnline(customer, roomType, 1, 1);
        Reservation reservation = reservationRepository.findById(created.getId()).orElseThrow();
        successfulPayment(reservation, depositAmount(reservation), PaymentPurpose.DEPOSIT);

        reloadPersistenceContext();
        reservationService.convertHoldsAfterPayment(reservation.getId());
        reloadPersistenceContext();
        ReservationResponse confirmed = reservationService.confirmReservation(reservation.getId());
        reloadPersistenceContext();

        assertEquals(ReservationStatus.CONFIRMED, confirmed.getStatus());
        assertEquals(1, reservationService.getMyReservations(customer).size());
        assertEquals(HoldStatus.CONVERTED, holdOf(reservation.getId()).getStatus());
    }

    @Test
    void draftUpdateRejectsGuestCountAboveBookedCapacity() {
        RoomType roomType = roomType(2);
        room(roomType);
        User customer = customer();
        ReservationResponse created = createOnline(customer, roomType, 1, 1);
        Reservation reservation = reservationRepository.findById(created.getId()).orElseThrow();
        successfulPayment(reservation, depositAmount(reservation), PaymentPurpose.DEPOSIT);
        reloadPersistenceContext();
        reservationService.convertHoldsAfterPayment(reservation.getId());
        reloadPersistenceContext();

        UpdateReservationRequest update = UpdateReservationRequest.builder()
                .guestCount(3)
                .note("Không được vượt capacity")
                .build();

        assertThrows(RuntimeException.class,
                () -> reservationService.updateReservation(reservation.getId(), update, customer));
    }

    @Test
    void cancellationRequestCanBeRejectedThenApprovedWithRefund() {
        RoomType roomType = roomType(2);
        room(roomType);
        User customer = customer();
        Reservation reservation = confirmedReservation(customer, roomType, 1, 1);
        long paid = depositAmount(reservation);

        ReservationResponse pending = reservationService.cancelReservation(
                reservation.getId(), cancellation("Khách đổi lịch", false), customer, null);
        assertEquals(ReservationStatus.CANCELLATION_PENDING, pending.getStatus());

        assertEquals(ReservationStatus.CONFIRMED,
                reservationService.rejectCancellation(reservation.getId()).getStatus());

        reservationService.cancelReservation(
                reservation.getId(), cancellation("Khách không thể đến", false), customer, null);
        ReservationResponse refundPending = reservationService.approveCancellation(
                reservation.getId(), cancellation("Chấp nhận hoàn tiền", true));
        reloadPersistenceContext();

        assertEquals(ReservationStatus.CANCELLED, refundPending.getStatus());
        assertFalse(Boolean.TRUE.equals(refundPending.getCancellationRefundPending()));
        PaymentRefund refund = paymentRefundRepository.findByReservationId(reservation.getId())
                .stream().findFirst().orElseThrow();
        assertEquals(RefundChannel.MANUAL_BANK_TRANSFER, refund.getChannel());
        assertEquals(RefundStatus.REQUESTED, refund.getStatus());
        assertEquals(paid, refund.getAmount());
        assertNotNull(refund.getRecipient());
        assertTrue(outbox.findByReservationIdOrderByIdDesc(reservation.getId()).stream()
                .noneMatch(n -> n.getNotificationType().equals("REFUND_ACCOUNT")));
        assertEquals(HoldStatus.RELEASED, holdOf(reservation.getId()).getStatus());

        User admin = userRepository.save(admin());
        var fallback = new ManualRefundFallbackOpenRequest();
        fallback.setReason("Quản trị viên đã kiểm tra giao dịch nhưng khách sạn chưa nhận được sự kiện ngân hàng");
        String refundId = refund.getId();
        assertThrows(AppException.class, () -> paymentRefundService.openManualFallback(refundId, fallback, admin));
        var permitted = verifiedBankBegin(refundId,admin);
        assertNotNull(permitted.getRefundQrCodeUrl());
        var opened = paymentRefundService.openManualFallback(refundId, fallback, admin);
        entityManager.flush();
        var details = paymentRefundService.getManualDetails(refundId);
        assertEquals(details.getRefundVersion(), opened.getRefundVersion());
        assertEquals(opened.getRefundVersion(),
                paymentRefundService.openManualFallback(refundId, fallback, admin).getRefundVersion());
        MediaAsset proof = refundReceipt(admin);
        paymentRefundService.attachManualTransferProof(refundId, proof.getId(), admin);
        reloadPersistenceContext();
        assertEquals(ReservationStatus.CANCELLED,
                reservationRepository.findById(reservation.getId()).orElseThrow().getStatus());

        ManualRefundCompleteRequest completion = new ManualRefundCompleteRequest();
        completion.setRecipientId(details.getRecipientId());
        completion.setRecipientVersion(details.getRecipientVersion());
        completion.setRefundVersion(paymentRefundService.getManualDetails(refundId).getRefundVersion());
        completion.setTransferredAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")));
        completion.setProofAssetId(proof.getId());
        completion.setFallbackReason(fallback.getReason());
        paymentRefundService.completeManualTransfer(refundId, completion, admin);
        reloadPersistenceContext();

        assertEquals(ReservationStatus.CANCELLED,
                reservationRepository.findById(reservation.getId()).orElseThrow().getStatus());
        assertEquals(HoldStatus.RELEASED, holdOf(reservation.getId()).getStatus());
    }

    @Test
    void legacyMatchedDebitStillSupportsDeskConfirmationWithAReceipt() {
        RoomType roomType = roomType(2);
        room(roomType);
        User customer = customer();
        Reservation reservation = confirmedReservation(customer, roomType, 1, 1);

        ReservationResponse pending = reservationService.cancelByStaff(
                reservation.getId(), cancellation("Staff hủy và hoàn QR", true));
        reloadPersistenceContext();

        assertEquals(ReservationStatus.CANCELLED, pending.getStatus());
        assertFalse(Boolean.TRUE.equals(pending.getCancellationRefundPending()));
        assertEquals(HoldStatus.RELEASED, holdOf(reservation.getId()).getStatus());

        PaymentRefund awaitingCustomer = paymentRefundRepository.findByReservationId(reservation.getId()).stream()
                .filter(row -> row.getStatus() == RefundStatus.AWAITING_CUSTOMER_INFO)
                .findFirst().orElseThrow();
        var queuedBeforeRecipient = paymentRefundService.getOperationalQueue().stream()
                .filter(row -> row.getRefundId().equals(awaitingCustomer.getId()))
                .findFirst().orElseThrow();
        assertTrue(queuedBeforeRecipient.isRecipientRequired());
        assertFalse(queuedBeforeRecipient.isCanCompleteManually());
        assertThrows(RuntimeException.class,
                () -> paymentRefundService.getManualDetails(awaitingCustomer.getId()),
                "Staff must not access QR or unmasked payout details before the customer submits a recipient");

        RefundRecipientRequest recipient = new RefundRecipientRequest();
        recipient.setBankCode("CTG");
        recipient.setBankName("VietinBank");
        recipient.setAccountNumber("012345678901");
        recipient.setAccountHolderName("CUSTOMER TEST");
        refundRecipientService.submit(reservation.getId(), recipient, customer, null);
        reloadPersistenceContext();

        PaymentRefund refund = paymentRefundRepository.findByReservationId(reservation.getId()).stream()
                .filter(row -> row.getStatus() == RefundStatus.REQUESTED)
                .findFirst().orElseThrow();

        assertEquals(ReservationStatus.CANCELLED,
                reservationRepository.findById(reservation.getId()).orElseThrow().getStatus());

        User staff = userRepository.save(staff());
        verifiedBankBegin(refund.getId(),staff);
        PaymentProviderEvent outgoing = outgoingFor(refund);
        String refundId = refund.getId();
        var request = new BankRefundConfirmationRequest();
        var details = paymentRefundService.getManualDetails(refundId);
        request.setRecipientId(details.getRecipientId());
        request.setRecipientVersion(details.getRecipientVersion());
        var proof = refundReceipt(staff);
        assertThrows(AppException.class, () -> paymentRefundService.attachManualTransferProof(refundId, proof.getId(), staff));
        assertThrows(AppException.class, () -> paymentRefundService.completeBankConfirmedRefund(refundId, request, staff));

        // Recreate the state persisted by versions that required a desk receipt after a match.
        refund.setCompletionProviderEvent(outgoing);
        refund.setStatus(RefundStatus.PROCESSING);
        paymentRefundRepository.saveAndFlush(refund);
        reloadPersistenceContext();
        var bankDetails = paymentRefundService.getManualDetails(refundId);
        assertNotNull(bankDetails.getBankConfirmedAtUtc());
        assertEquals(outgoing.getBankReferenceCode(), bankDetails.getBankReferenceCode());
        assertNull(bankDetails.getRefundQrCodeUrl());
        assertFalse(bankDetails.isFallbackAvailable());
        assertEquals(ReservationStatus.CANCELLED, reservationRepository.findById(reservation.getId()).orElseThrow().getStatus());
        assertEquals(HoldStatus.RELEASED, holdOf(reservation.getId()).getStatus());
        assertTrue(reservationService.getReservation(reservation.getId(), customer, null).getRefunds().get(0).isAwaitingStaffConfirmation());

        request.setTransferredAt(LocalDateTime.now().minusMinutes(1));
        assertThrows(AppException.class, () -> paymentRefundService.completeBankConfirmedRefund(refundId, request, staff));
        paymentRefundService.attachManualTransferProof(refundId, proof.getId(), staff);
        request.setRefundVersion(paymentRefundService.getManualDetails(refundId).getRefundVersion());
        assertNull(reservationService.getReservation(reservation.getId(), customer, null).getRefunds().get(0).getProofImageUrl());
        request.setProofAssetId(proof.getId() + 1);
        assertThrows(AppException.class, () -> paymentRefundService.completeBankConfirmedRefund(refundId, request, staff));
        request.setProofAssetId(proof.getId());
        request.setTransferredAt(null);
        assertThrows(AppException.class, () -> paymentRefundService.completeBankConfirmedRefund(refundId, request, staff));
        request.setTransferredAt(LocalDateTime.now().plusDays(1));
        assertThrows(AppException.class, () -> paymentRefundService.completeBankConfirmedRefund(refundId, request, staff));
        request.setTransferredAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")));
        var finished = paymentRefundService.completeBankConfirmedRefund(refundId, request, staff);
        assertEquals(finished.getCompletedAtUtc(), paymentRefundService.completeBankConfirmedRefund(refundId, request, staff).getCompletedAtUtc());
        reloadPersistenceContext();

        PaymentRefund completed = paymentRefundRepository.findById(refund.getId()).orElseThrow();
        assertEquals(RefundStatus.SUCCEEDED, completed.getStatus());
        assertEquals(RefundCompletionMethod.SEPAY_WEBHOOK, completed.getCompletionMethod());
        assertEquals(outgoing.getId(), completed.getCompletionProviderEvent().getId());
        assertEquals(proof.getId(), completed.getProofAsset().getId());
        assertEquals(staff.getUsername(), completed.getManualTransferredBy());
        assertEquals(ReservationStatus.CANCELLED,
                reservationRepository.findById(reservation.getId()).orElseThrow().getStatus());
        assertEquals(HoldStatus.RELEASED, holdOf(reservation.getId()).getStatus());
    }

    @Test
    void restoreKeepsDepositAndOldMailCannotWriteToNextCancellation() {
        var type = roomType(2);
        room(type);
        var owner = customer();
        var booking = confirmedReservation(owner, type, 1, 1);
        long id = booking.getId();
        long paid = depositAmount(booking);
        reservationService.cancelByStaff(id, cancellation("Hủy nhầm", true));
        reloadPersistenceContext();
        var first = paymentRefundRepository.findByReservationId(id).get(0);
        assertEquals(paid, recovery.details(id).totalPaid());
        assertNull(recovery.details(id).blocker());
        var notice = outbox.findByReservationIdOrderByIdDesc(id).stream()
                .filter(o -> "REFUND_ACCOUNT".equals(o.getNotificationType())).findFirst().orElseThrow();
        assertTrue(bookingNotices.view(notice.getId(), owner, null).canEdit());
        var account = cancellation("Kiểm thử", true).getRefundRecipient();
        bookingNotices.submit(notice.getId(), owner, null, account);
        account.setAccountNumber("123456787654");
        bookingNotices.submit(notice.getId(), owner, null, account);
        reloadPersistenceContext();
        assertTrue(bookingNotices.view(notice.getId(), owner, null).recipient().getAccountNumberMasked().endsWith("7654"));
        assertEquals(HoldStatus.RELEASED, holdOf(id).getStatus());
        documentDeposit(paymentRefundRepository.findById(first.getId()).orElseThrow());
        var priorVersion = paymentRefundService.getManualDetails(first.getId()).getRefundVersion();
        assertNull(recovery.details(id).blocker());
        var req = recovery.request(id, first.getCancellationId(), "Hủy nhầm", "Điện thoại", true, "reception");
        assertEquals(ReservationStatus.CANCELLED, reservationRepository.findById(id).orElseThrow().getStatus());
        assertEquals(ReservationRestoration.Status.APPROVED, recovery.decide(id, req.getId(), "approve",
                "Đã đối chiếu sổ quỹ và sao kê", "admin").getStatus());
        recovery.decide(id, req.getId(), "approve", "Đã đối chiếu", "admin");
        reloadPersistenceContext();
        assertEquals(ReservationStatus.CONFIRMED, reservationRepository.findById(id).orElseThrow().getStatus());
        assertEquals(HoldStatus.CONVERTED, holdOf(id).getStatus());
        assertEquals(paid, paymentRefundService.getNetPaidAmount(id));
        var history = entityManager.createQuery("select a from ReservationAuditLog a where a.reservationId = :id",
                ReservationAuditLog.class).setParameter("id", id).getResultList();
        for (var label : List.of("Yêu cầu khôi phục", "Đã khôi phục đặt phòng", "Dừng khoản hoàn", "Đã xếp hàng email")) {
            assertTrue(history.stream().anyMatch(a -> a.getDetails().contains(label)
                    && a.getActorName() != null && a.getOccurredAtUtc() != null), label);
        }
        assertEquals("admin", recovery.details(id).restoration().getDecidedBy());
        assertTrue(paymentRefundRepository.findById(first.getId()).orElseThrow().isVoidedByRestoration());
        assertFalse(bookingNotices.view(notice.getId(), owner, null).canEdit());
        assertEquals(1, outbox.findByReservationIdOrderByIdDesc(id).stream()
                .filter(o -> "BOOKING_RESTORED".equals(o.getNotificationType())).count());
        reservationService.cancelByStaff(id, cancellation("Lần hủy mới", true));
        reloadPersistenceContext();
        var second = paymentRefundRepository.findByReservationId(id).stream()
                .filter(r -> !r.getId().equals(first.getId())).findFirst().orElseThrow();
        assertNotEquals(first.getCancellationId(), second.getCancellationId());
        assertNotEquals(first.getRefundCode(), second.getRefundCode());
        assertNull(second.getPayoutEvidence());
        assertTrue(paymentRefundRepository.findById(first.getId()).orElseThrow().getPayoutEvidence().revoked());
        assertThrows(AppException.class, () -> paymentRefundService.beginBankPayout(first.getId(), priorVersion, bankOperator(), BANK_SCREEN));
        assertEquals(paid, second.getAmount());
        assertThrows(AppException.class, () -> paymentRefundService.retry(first.getId()));
        assertThrows(AppException.class, () -> bookingNotices.submit(notice.getId(), owner, null, account));
        assertThrows(AppException.class, () -> bookingNotices.view(notice.getId(), customer(), null));
    }

    @Test
    void restoreKeepsSeparateExcessRefundAndItsAccountLinkOpen() {
        var type = roomType(2);
        room(type);
        var owner = customer();
        var booking = confirmedReservation(owner, type, 1, 1);
        long id = booking.getId();
        long paid = depositAmount(booking);
        var payment = paymentTransactionRepository.findByReservationId(id).get(0);
        payment.setAcceptedAmount(paid);
        payment.setReceivedAmount(paid + 14000);
        payment.setRefundRequiredAmount(14000L);
        var excess = paymentRefundService.requestCapturedPaymentRefund(payment, 14000, RefundSourceType.CHECKOUT_OVERPAYMENT,
                "overpayment:" + payment.getId(), null, "Chuyển thừa tiền", "SYSTEM");
        reservationService.cancelByStaff(id, cancellation("Hủy nhầm", true));
        var excessNotice = outbox.findByReservationIdOrderByIdDesc(id).stream()
                .filter(n -> excess.getRefundId().equals(n.getRefundId())).findFirst().orElseThrow();
        var req = recovery.request(id, excessNotice.getCancellationId(), "Hủy nhầm", "Điện thoại", true, "reception");
        recovery.decide(id, req.getId(), "approve", "Đã kiểm tra sổ quỹ", "admin");
        reloadPersistenceContext();
        assertEquals(ReservationStatus.CONFIRMED, reservationRepository.findById(id).orElseThrow().getStatus());
        assertEquals(paid, paymentRefundService.getNetPaidAmount(id));
        assertTrue(bookingNotices.isRelevant(excessNotice));
        assertTrue(bookingNotices.view(excessNotice.getId(), owner, null).canEdit());
        bookingNotices.submit(excessNotice.getId(), owner, null, cancellation("Kiểm thử", true).getRefundRecipient());
        assertEquals(RefundStatus.REQUESTED, paymentRefundRepository.findById(excess.getRefundId()).orElseThrow().getStatus());
    }

    @Test
    void lateUnderpaymentCreatesOneScopedNoticeOnSystemCancelledBooking() {
        var type = roomType(2);
        room(type);
        var owner = customer();
        long id = createOnline(owner, type, 1, 1).getId();
        reservationService.cancelForPaymentFailure(id, "UNDERPAYMENT", "Thiếu tiền cọc");
        var booking = reservationRepository.findById(id).orElseThrow();
        var payment = successfulPayment(booking, 10000, PaymentPurpose.DEPOSIT);
        payment.setAcceptedAmount(0L);
        payment.setReceivedAmount(10000L);
        payment.setRefundRequiredAmount(10000L);
        String source = "unaccepted:" + payment.getId();
        for (int i = 0; i < 2; i++)
            paymentRefundService.requestCapturedPaymentRefund(payment, 10000, RefundSourceType.UNACCEPTED_PAYMENT,
                    source, null, "Khoản đến sau khi hủy", "SYSTEM");
        reloadPersistenceContext();
        var accountNotices = outbox.findByReservationIdOrderByIdDesc(id).stream()
                .filter(row -> "REFUND_ACCOUNT".equals(row.getNotificationType())).toList();
        assertEquals(1, accountNotices.size());
        assertTrue(bookingNotices.view(accountNotices.get(0).getId(), owner, null).canEdit());
        assertNotNull(recovery.details(id).blocker());
    }

    @Test
    void restorationApprovalRechecksStockAfterAnotherGuestTakesTheLastRoom() {
        var type = roomType(2);
        room(type);
        room(roomType(3)); // Another category has stock during the entire stay.
        var cancelled = confirmedReservation(customer(), type, 1, 1);
        long id = cancelled.getId();
        reservationService.cancelByStaff(id, cancellation("Hủy nhầm", true));
        var req = recovery.request(id, recovery.details(id).cancellationId(), "Khách đồng ý", "Điện thoại", true, "staff");
        var replacement = reservationService.createReservation(customer(), onlineRequest(type, 1, 1,
                cancelled.getCheckIn().plusHours(1), cancelled.getCheckOut().plusHours(1)));
        reservationService.activatePaymentHolds(replacement.getId(), PaymentUtil.hotelNow().plusMinutes(10));
        reloadPersistenceContext();
        assertThrows(AppException.class, () -> recovery.decide(id, req.getId(), "approve", "Đã kiểm tra sao kê", "admin"));
        assertEquals(HoldStatus.RELEASED, holdOf(id).getStatus());
        assertEquals(RefundStatus.AWAITING_CUSTOMER_INFO, paymentRefundRepository.findByReservationId(id).get(0).getStatus());
    }

    @Test
    void startingPayoutAfterRecoveryRequestBlocksApprovalAndDebitMayStillSettle() {
        var type = roomType(2);
        room(type);
        var owner = customer();
        var booking = confirmedReservation(owner, type, 1, 1);
        long id = booking.getId();
        reservationService.cancelByStaff(id, cancellation("Hủy nhầm", true));
        var refund = paymentRefundRepository.findByReservationId(id).get(0);
        var req = recovery.request(id, refund.getCancellationId(), "Khách đồng ý", "Tại quầy", true, "staff");
        refundRecipientService.submitForRefund(refund.getId(), cancellation("test", true).getRefundRecipient(), owner, null);
        reloadPersistenceContext();
        documentDeposit(paymentRefundRepository.findById(refund.getId()).orElseThrow());
        var details = paymentRefundService.getManualDetails(refund.getId());
        assertTrue(details.isPayoutStartRequired());
        assertNull(details.getRefundQrCodeUrl());
        var started = paymentRefundService.beginBankPayout(refund.getId(), details.getRefundVersion(), bankOperator(), BANK_SCREEN);
        assertNotNull(started.getRefundQrCodeUrl());
        assertThrows(AppException.class, () -> recovery.decide(id, req.getId(), "approve", "Đã kiểm tra", "admin"));
        var debit = outgoingFor(refund);
        assertEquals(RefundStatus.SUCCEEDED, paymentRefundService.recordSePayOutgoing(refund.getId(), debit, refund.getAmount(),started.getTransferContent()).getStatus());
        var paidCase = recovery.details(id);
        assertEquals("Đơn đã có tiền hoàn cho khách nên không thể khôi phục.", paidCase.blocker());
        assertEquals("Đã xác nhận hoàn tiền.", paidCase.payoutStatuses().get(refund.getId()));
        assertEquals(ReservationStatus.CANCELLED, reservationRepository.findById(id).orElseThrow().getStatus());
        assertEquals(ReservationRestoration.Status.REJECTED, recovery.decide(id, req.getId(), "reject", "Đã chi tiền", "admin").getStatus());
        var newBooking = createOnline(owner, type, 1, 1);
        reloadPersistenceContext();
        assertNotEquals(booking.getReservationCode(), newBooking.getReservationCode());
        assertNull(recovery.details(id).replacementId());
        assertEquals(ReservationStatus.CANCELLED, reservationRepository.findById(id).orElseThrow().getStatus());
        assertEquals(ReservationStatus.PAYMENT_PENDING, reservationRepository.findById(newBooking.getId()).orElseThrow().getStatus());
        assertTrue(paymentRefundRepository.findByReservationId(newBooking.getId()).isEmpty());
        assertEquals(0, paymentRefundService.getNetPaidAmount(newBooking.getId()));
        assertEquals(RefundStatus.SUCCEEDED, paymentRefundRepository.findById(refund.getId()).orElseThrow().getStatus());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"STAFF_CANCELLED", "STAFF_REJECTED", "CANCELLATION_APPROVED"})
    void finalizeLegacyKeepsOneRefundAndReleasesOnce(String kind) {
        var type = roomType(2);
        room(type);
        var booking = confirmedReservation(customer(), type, 1, 1);
        long id = booking.getId();
        long amount = depositAmount(booking);
        paymentRefundService.requestCancellationRefund(id, amount, RefundChannel.MANUAL_BANK_TRANSFER, "Lịch sử", "staff");
        booking.setCancellationReasonCode(ReservationCancellationReasonCode.pending(kind));
        booking.setCancellationReason("Lý do ban đầu");
        booking.setRefundableAmount(BigDecimal.valueOf(amount));
        reloadPersistenceContext();
        assertTrue(recovery.details(id).legacyPending());
        recovery.finishLegacy(id, "Đã kiểm tra sổ cũ", "staff");
        recovery.finishLegacy(id, "Đã kiểm tra sổ cũ", "staff");
        reloadPersistenceContext();
        assertEquals(1, paymentRefundRepository.findByReservationId(id).size());
        assertEquals(RefundStatus.AWAITING_CUSTOMER_INFO, paymentRefundRepository.findByReservationId(id).get(0).getStatus());
        assertEquals(HoldStatus.RELEASED, holdOf(id).getStatus());
        assertNotNull(recovery.details(id).blocker());
    }

    @Test
    void cancellingUnpaidDraftAndRestoringItDoesNotInventADepositOrAHold() {
        var type = roomType(2);
        room(type);
        long id = createOnline(customer(), type, 1, 1).getId();
        var booking = reservationRepository.findById(id).orElseThrow();
        booking.setStatus(ReservationStatus.DRAFT);
        reservationService.cancelByStaff(id, cancellation("Hủy nhầm đơn chưa thu tiền", false));
        assertEquals(ReservationStatus.CANCELLED, booking.getStatus());
        assertTrue(paymentRefundRepository.findByReservationId(id).isEmpty());
        var info = recovery.details(id);
        var req = recovery.request(id, info.cancellationId(), "Khách vẫn giữ phòng", "Tại quầy", true, "staff");
        recovery.decide(id, req.getId(), "approve", "Đã kiểm tra sổ", "admin");
        assertEquals(ReservationStatus.DRAFT, booking.getStatus());
        assertEquals(0, paymentRefundService.getNetPaidAmount(id));
        assertTrue(roomHoldRepository.findByReservationIdForUpdate(id).isEmpty());
    }

    @Test
    void rejectingPaidDraftRefundsExactlyItsAcceptedDeposit() {
        var type = roomType(2);
        room(type);
        var b = confirmedReservation(customer(), type, 1, 1);
        b.setStatus(ReservationStatus.DRAFT);
        var reject = new com.hotel.backend.dto.request.RejectReservationRequest();
        reject.setReason("Không thể nhận đặt phòng");
        reject.setRefundChannel(RefundChannel.MANUAL_BANK_TRANSFER);
        reservationService.rejectConfirmation(b.getId(), reject);
        assertEquals(ReservationStatus.CANCELLED, b.getStatus());
        assertEquals(ReservationCancellationReasonCode.STAFF_REJECTED, b.getCancellationReasonCode());
        assertEquals(depositAmount(b), paymentRefundRepository.findByReservationId(b.getId()).get(0).getAmount());
        assertEquals(HoldStatus.RELEASED, holdOf(b.getId()).getStatus());
    }

    @Test
    void restorationCannotApproveAfterOriginalStayEnded() {
        var type = roomType(2);
        room(type);
        var booking = confirmedReservation(customer(), type, 1, 1);
        long id = booking.getId();
        reservationService.cancelByStaff(id, cancellation("Nhầm đặt phòng", true));
        var request = recovery.request(id, recovery.details(id).cancellationId(), "Khách xác nhận", "Tại quầy", true, "staff");
        booking.setCheckIn(LocalDateTime.now().minusDays(3));
        booking.setCheckOut(LocalDateTime.now().minusDays(2));
        assertThrows(AppException.class, () -> recovery.decide(id, request.getId(), "approve", "Kiểm tra lại thời gian", "admin"));
        assertEquals(ReservationStatus.CANCELLED, booking.getStatus());
    }

    @Test
    void noConsentOrPartialDisbursementKeepsBookingCancelled() {
        var type = roomType(2);
        room(type);
        var booking = confirmedReservation(customer(), type, 1, 1);
        reservationService.cancelByStaff(booking.getId(), cancellation("Nhầm đặt phòng", true));
        var r = paymentRefundRepository.findByReservationId(booking.getId()).get(0);
        assertThrows(AppException.class, () -> recovery.request(booking.getId(), r.getCancellationId(), "Hủy nhầm", "Gọi điện", false, "staff"));
        assertNull(recovery.details(booking.getId()).restoration());
        r.setActualRefundAmount(r.getAmount() / 2);
        assertNotNull(recovery.details(booking.getId()).blocker());
        assertEquals(ReservationStatus.CANCELLED, booking.getStatus());
        assertEquals(HoldStatus.RELEASED, holdOf(booking.getId()).getStatus());
    }

    @Test
    void unavailableMailboxDoesNotRollBackCancellationOrRestoration() {
        var type = roomType(2);
        room(type);
        var booking = confirmedReservation(customer(), type, 1, 1);
        booking.getCustomerProfile().setLinkedUser(null);
        booking.getCustomerProfile().setEmail(null);
        reservationService.cancelByStaff(booking.getId(), cancellation("Hủy nhầm", true));
        var r = paymentRefundRepository.findByReservationId(booking.getId()).get(0);
        assertEquals(ReservationStatus.CANCELLED, booking.getStatus());
        var req = recovery.request(booking.getId(), r.getCancellationId(), "Khách đồng ý", "Tại quầy", true, "staff");
        recovery.decide(booking.getId(), req.getId(), "approve", "Đã kiểm tra sao kê", "admin");
        reloadPersistenceContext();
        assertEquals(ReservationStatus.CONFIRMED, reservationRepository.findById(booking.getId()).orElseThrow().getStatus());
        var messages = outbox.findByReservationIdOrderByIdDesc(booking.getId()).stream()
                .filter(n -> n.getCancellationId() != null).toList();
        assertEquals(2, messages.size());
        assertTrue(messages.stream().allMatch(n -> n.getStatus() == AuditNotificationStatus.PERMANENT_FAILURE));
    }

    @Test
    void expiredRestorationCannotReserveOrVoidAndCanBeRequestedAgain() {
        var type = roomType(2);
        room(type);
        var booking = confirmedReservation(customer(), type, 1, 1);
        long id = booking.getId();
        reservationService.cancelByStaff(id, cancellation("Hủy nhầm", true));
        var refund = paymentRefundRepository.findByReservationId(id).get(0);
        var req = recovery.request(id, refund.getCancellationId(), "Khách đồng ý", "Điện thoại", true, "staff");
        req.setExpiresAt(Instant.now().minusSeconds(1));
        var expired = recovery.decide(id, req.getId(), "approve", "Đã kiểm tra", "admin");
        assertEquals(ReservationRestoration.Status.EXPIRED, expired.getStatus());
        recovery.expireDueRequest(id);
        assertEquals(ReservationStatus.CANCELLED, booking.getStatus());
        assertEquals(RefundStatus.AWAITING_CUSTOMER_INFO, refund.getStatus());
        assertEquals(HoldStatus.RELEASED, holdOf(id).getStatus());
        assertNotEquals(req.getId(), recovery.request(id, refund.getCancellationId(), "Khách xác nhận lại", "Điện thoại", true, "staff").getId());
    }

    @Test
    void failedPayoutNeedsAffirmativeVerificationBeforeRestoration() {
        var type = roomType(2);
        room(type);
        var booking = confirmedReservation(customer(), type, 1, 1);
        long id = booking.getId();
        reservationService.cancelByStaff(id, cancellation("Hủy nhầm", true));
        var refund = paymentRefundRepository.findByReservationId(id).get(0);
        refund.setStatus(RefundStatus.FAILED);
        assertNotNull(recovery.details(id).blocker());
        recovery.verifyNoPayout(id, refund.getId(), "Đã đối chiếu sao kê cuối ngày", "admin");
        var req = recovery.request(id, refund.getCancellationId(), "Khách đồng ý", "Điện thoại", true, "staff");
        assertEquals(ReservationRestoration.Status.APPROVED, recovery.decide(id, req.getId(), "approve", "Đã kiểm tra chứng từ", "admin").getStatus());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void cancellationNoticeResendSharesOneDeadlineForOldAndNewEmail(boolean useOldRow) {
        var type = roomType(2);
        room(type);
        var booking = confirmedReservation(customer(), type, 1, 1);
        long id = booking.getId();
        var cancel = cancellation("Kiểm tra gửi lại thông báo hủy", true);
        cancel.setRefundChannel(RefundChannel.CASH_AT_COUNTER);
        reservationService.cancelByStaff(id, cancel);

        var original = outbox.findByReservationIdOrderByIdDesc(id).stream()
                .filter(n -> n.getNotificationType().equals("BOOKING_CANCELLED")).findFirst().orElseThrow();
        original.setStatus(AuditNotificationStatus.SENT);
        original.setCreatedAtUtc(Instant.now().minusSeconds(6 * 86400));
        original.setSentAtUtc(original.getCreatedAtUtc().plusSeconds(1));
        bookingNotices.resend(id, original.getId(), UUID.randomUUID().toString());
        var newest = outbox.findByReservationIdOrderByIdDesc(id).get(0);
        newest.setStatus(AuditNotificationStatus.SENT);
        newest.setSentAtUtc(newest.getCreatedAtUtc().plusSeconds(8));

        var detail = recovery.details(id);
        var deadline = newest.getCreatedAtUtc().plusSeconds(15 * 60);
        assertEquals(2, detail.notices().size());
        assertTrue(deadline.isAfter(detail.noticesCheckedAt()));
        for (var notice : detail.notices()) {
            assertEquals(deadline, notice.resendAvailableAt());
            assertFalse(notice.canResend());
            assertFalse(notice.awaitingDeliveryResult());
            assertEquals(ErrorCode.AUTH_RATE_LIMITED, assertThrows(AppException.class,
                    () -> bookingNotices.resend(id, notice.id(), UUID.randomUUID().toString())).getErrorCode());
        }
        assertTrue(bookingNotices.deliveries(id, deadline.minusNanos(1)).stream().noneMatch(n -> n.canResend()));
        assertTrue(bookingNotices.deliveries(id, deadline).stream().allMatch(n -> n.canResend()));

        newest.setStatus(AuditNotificationStatus.PROCESSING);
        assertTrue(bookingNotices.deliveries(id, deadline).stream()
                .allMatch(n -> n.awaitingDeliveryResult() && n.resendAvailableAt() == null && !n.canResend()));
        newest.setStatus(AuditNotificationStatus.SENT);
        newest.setCreatedAtUtc(Instant.now().minusSeconds(3600));
        assertTrue(recovery.details(id).notices().stream().allMatch(n -> n.canResend()));

        var chosen = useOldRow ? original : newest;
        var other = useOldRow ? newest : original;
        var key = UUID.randomUUID().toString();
        bookingNotices.resend(id, chosen.getId(), key);
        bookingNotices.resend(id, chosen.getId(), key);
        assertEquals(ErrorCode.AUTH_RATE_LIMITED, assertThrows(AppException.class,
                () -> bookingNotices.resend(id, other.getId(), UUID.randomUUID().toString())).getErrorCode());
        var refreshed = recovery.details(id);
        assertEquals(3, refreshed.notices().size());
        var nextDeadline = refreshed.notices().get(0).resendAvailableAt();
        assertTrue(nextDeadline.isAfter(refreshed.noticesCheckedAt()));
        assertTrue(refreshed.notices().stream().allMatch(n -> !n.canResend() && nextDeadline.equals(n.resendAvailableAt())));
    }

    @Test
    void remindersDeduplicateAndStopAfterAccountWasSupplied() {
        var type = roomType(2);
        room(type);
        var owner = customer();
        var booking = confirmedReservation(owner, type, 1, 1);
        reservationService.cancelByStaff(booking.getId(), cancellation("Kiểm thử nhắc email", true));
        var refund = paymentRefundRepository.findByReservationId(booking.getId()).get(0);
        refund.setRequestedAtUtc(Instant.now().minus(java.time.Duration.ofDays(4)));
        bookingNotices.remind(refund.getId());
        bookingNotices.remind(refund.getId());
        refund.setRequestedAtUtc(Instant.now().minus(java.time.Duration.ofDays(8)));
        bookingNotices.remind(refund.getId());
        var all = outbox.findByReservationIdOrderByIdDesc(booking.getId());
        assertEquals(2, all.stream().filter(n -> n.getNotificationType().equals("REFUND_REMINDER")).count());
        var initial = all.stream().filter(n -> n.getNotificationType().equals("REFUND_ACCOUNT")).findFirst().orElseThrow();
        assertThrows(AppException.class, () -> bookingNotices.resend(booking.getId(), initial.getId(), UUID.randomUUID().toString()));
        bookingNotices.submit(initial.getId(), owner, null, cancellation("test",true).getRefundRecipient());
        bookingNotices.remind(refund.getId());
        assertTrue(all.stream().filter(n -> n.getRefundId() != null).noneMatch(bookingNotices::isRelevant));
    }

    @Test
    void contactPauseKeepsTheAmountAndOnlyRemovesItsOwnQueueEntryAndReminders() {
        var type = roomType(2);
        room(type);
        var owner = customer();
        var booking = confirmedReservation(owner, type, 1, 1);
        long id = booking.getId();
        long deposit = depositAmount(booking);
        var payment = paymentTransactionRepository.findByReservationId(id).get(0);
        payment.setAcceptedAmount(deposit);
        payment.setReceivedAmount(deposit + 14000);
        payment.setRefundRequiredAmount(14000L);
        var other = paymentRefundService.requestCapturedPaymentRefund(payment, 14000, RefundSourceType.CHECKOUT_OVERPAYMENT,
                "overpayment:" + payment.getId(), null, "Chuyển thừa", "SYSTEM");
        reservationService.cancelByStaff(id, cancellation("Kiểm thử tạm đóng", true));
        var refund = paymentRefundRepository.findByReservationId(id).stream()
                .filter(r -> !other.getRefundId().equals(r.getId())).findFirst().orElseThrow();
        String refundId = refund.getId();
        refund.setRequestedAtUtc(Instant.now().minus(java.time.Duration.ofDays(4)));
        bookingNotices.remind(refundId);
        reloadPersistenceContext();
        var original = outbox.findByReservationIdOrderByIdDesc(id).stream()
                .filter(n -> refundId.equals(n.getRefundId()) && "REFUND_ACCOUNT".equals(n.getNotificationType())).findFirst().orElseThrow();
        var reminder = outbox.findByReservationIdOrderByIdDesc(id).stream()
                .filter(n -> refundId.equals(n.getRefundId()) && "REFUND_REMINDER".equals(n.getNotificationType())).findFirst().orElseThrow();
        long version = recovery.details(id).contactActions().get(refundId).version();
        recovery.changeRecipientContact(id, refundId, version, true, "Chưa liên lạc được");
        reloadPersistenceContext();
        var saved = reservationService.getReservation(id, owner, null);
        assertEquals(ReservationStatus.CANCELLED, saved.getStatus());
        assertEquals(HoldStatus.RELEASED, holdOf(id).getStatus());
        assertEquals(deposit + 14000, saved.getRefunds().stream().mapToLong(r -> r.getAmount() - r.getDisbursedAmount()).sum());
        assertTrue(saved.getRefunds().stream().anyMatch(r -> refundId.equals(r.getRefundId()) && r.isRecipientContactPaused()));
        assertFalse(recovery.details(id).contactActions().get(other.getRefundId()).paused());
        var queue = paymentRefundService.getOperationalQueue();
        assertTrue(queue.stream().noneMatch(r -> refundId.equals(r.getRefundId())));
        assertTrue(queue.stream().anyMatch(r -> other.getRefundId().equals(r.getRefundId())));
        assertFalse(paymentRefundRepository.reminderCandidates(Instant.EPOCH, Instant.now()).contains(refundId));
        assertFalse(bookingNotices.isRelevant(reminder));
        assertEquals(AuditNotificationStatus.SUPERSEDED, outbox.findById(reminder.getId()).orElseThrow().getStatus());
        bookingNotices.remind(refundId);
        assertTrue(bookingNotices.view(original.getId(), owner, null).canEdit());
        bookingNotices.submit(original.getId(), owner, null, cancellation("Thông tin khách gửi", true).getRefundRecipient());
        reloadPersistenceContext();
        var reopened = paymentRefundRepository.findById(refundId).orElseThrow();
        assertFalse(reopened.isRecipientContactPaused());
        assertEquals(RefundStatus.REQUESTED, reopened.getStatus());
        assertEquals(deposit, reopened.getAmount());
        assertNull(paymentRefundRepository.findById(other.getRefundId()).orElseThrow().getRecipient());
        assertEquals(2, paymentRefundRepository.findByReservationId(id).size());
        assertTrue(paymentRefundService.getOperationalQueue().stream().anyMatch(r -> refundId.equals(r.getRefundId())));
        assertTrue(recipientAudit.findByReservationIdOrderByOccurredAtUtcDescIdDesc(id).stream()
                .anyMatch(row -> row.getDetails().contains("Tự mở lại khoản hoàn")));
        assertNotNull(verifiedBankBegin(refundId, bankOperator()).getRefundQrCodeUrl());
    }

    @Test
    void contactPauseStopsResendsUntilReopenedAndKeepsTheSameRefund() {
        var type = roomType(2);
        room(type);
        var owner = customer();
        long id = confirmedReservation(owner, type, 1, 1).getId();
        reservationService.cancelByStaff(id, cancellation("Khách chưa gửi tài khoản", true));
        reloadPersistenceContext();
        String refundId = paymentRefundRepository.findByReservationId(id).get(0).getId();
        var original = outbox.findByReservationIdOrderByIdDesc(id).stream()
                .filter(row -> "REFUND_ACCOUNT".equals(row.getNotificationType())).findFirst().orElseThrow();
        original.setCreatedAtUtc(Instant.now().minus(java.time.Duration.ofDays(2)));
        long noticeId = original.getId();
        long version = recovery.details(id).contactActions().get(refundId).version();
        assertThrows(AppException.class, () -> recovery.changeRecipientContact(id, refundId, version, true, "  "));
        recovery.changeRecipientContact(id, refundId, version, true, "Chưa liên hệ được khách");
        reloadPersistenceContext();
        assertFalse(bookingNotices.deliveries(id, Instant.now()).stream().filter(row -> row.id() == noticeId)
                .findFirst().orElseThrow().canResend());
        assertThrows(AppException.class, () -> bookingNotices.resend(id, noticeId, UUID.randomUUID().toString()));

        long pausedVersion = recovery.details(id).contactActions().get(refundId).version();
        recovery.changeRecipientContact(id, refundId, pausedVersion, false, null);
        reloadPersistenceContext();
        assertTrue(bookingNotices.deliveries(id, Instant.now()).stream().filter(row -> row.id() == noticeId)
                .findFirst().orElseThrow().canResend());
        String key = UUID.randomUUID().toString();
        bookingNotices.resend(id, noticeId, key);
        bookingNotices.resend(id, noticeId, key);
        reloadPersistenceContext();
        var notices = outbox.findByReservationIdAndRefundIdOrderByIdDesc(id, refundId);
        assertEquals(2, notices.size());
        assertTrue(bookingNotices.view(notices.get(0).getId(), owner, null).canEdit());
        assertEquals(1, paymentRefundRepository.findByReservationId(id).size());
        assertEquals(0, paymentRefundRepository.findById(refundId).orElseThrow().disbursedAmount());
    }

    @Test
    void contactPauseCannotHideABankDebitOrStartAnotherPayout() {
        pausedCancellationDebit(true);
    }

    @Test
    void mismatchedDebitRestoresThePausedCancellationToReview() {
        pausedCancellationDebit(false);
    }

    private void pausedCancellationDebit(boolean matchesAmount) {
        var type = roomType(2);
        room(type);
        var owner = customer();
        long id = confirmedReservation(owner, type, 1, 1).getId();
        reservationService.cancelByStaff(id, cancellation("Kiểm thử báo tiền ra", true));
        reloadPersistenceContext();
        var refund = paymentRefundRepository.findByReservationId(id).get(0);
        String refundId = refund.getId();
        recovery.changeRecipientContact(id, refundId, refund.getVersion(), true, "Chờ khách");
        reloadPersistenceContext();
        var debit = outgoingFor(refund);
        assertTrue(refund.cancellationAllocation());
        if (matchesAmount) {
            assertNull(paymentRefundService.recordSePayOutgoing(refundId, debit, debit.getAmount()));
            assertNull(paymentRefundService.recordSePayOutgoing(refundId, debit, debit.getAmount()));
        } else {
            debit.setAmount(refund.getAmount()-1);
            paymentProviderEventRepository.saveAndFlush(debit);
            paymentRefundService.holdRecipientCorrectionForMismatchedDebit(refundId);
        }
        reloadPersistenceContext();
        var actual = paymentRefundRepository.findById(refundId).orElseThrow();
        assertFalse(actual.isRecipientContactPaused());
        assertTrue(actual.isPayoutReconciliationRequired());
        assertEquals(0, actual.disbursedAmount());
        assertEquals("NOT_REQUIRED", reservationService.getReservation(id, owner, null).getRefundDestinationStatus().name());
        var recipientView = refundRecipientService.getMaskedForRefund(refundId, owner, null);
        assertTrue(recipientView.isLocked());
        assertFalse(recipientView.isRequired());
        assertTrue(recovery.details(id).contactActions().isEmpty());
        assertTrue(paymentRefundService.getOperationalQueue().stream().anyMatch(r -> refundId.equals(r.getRefundId())
                && r.isPayoutReconciliationRequired()));
        assertThrows(AppException.class, () -> recovery.changeRecipientContact(id, refundId, actual.getVersion(), false, null));
        assertThrows(AppException.class, () -> refundRecipientService.submitForRefund(refundId,
                cancellation("Test", true).getRefundRecipient(), owner, null));
        assertThrows(AppException.class, () -> paymentRefundService.beginBankPayout(refundId, actual.getVersion(), bankOperator()));
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void contactPauseAndReopenByTwoAdminsAreEachRecordedOnce() throws Exception {
        record Case(long booking, String refund, List<User> admins) {}
        var sample = transaction.execute(tx -> {
            var type = roomType(2);
            room(type);
            long booking = confirmedReservation(customer(), type, 1, 1).getId();
            reservationService.cancelByStaff(booking, cancellation("Hủy phòng", true));
            return new Case(booking, paymentRefundRepository.findByReservationId(booking).get(0).getId(),
                    List.of(userRepository.save(admin()), userRepository.save(admin())));
        });
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (boolean paused : List.of(true, false)) {
                var start = new CyclicBarrier(2);
                long version = recovery.details(sample.booking()).contactActions().get(sample.refund()).version();
                var jobs = sample.admins().stream().map(admin -> pool.submit(() -> {
                    SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(admin, null, admin.getAuthorities()));
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        recovery.changeRecipientContact(sample.booking(), sample.refund(), version, paused, "Chờ khách phản hồi");
                        return true;
                    } finally { SecurityContextHolder.clearContext(); }
                })).toList();
                for (var job : jobs) assertTrue(job.get(20, TimeUnit.SECONDS));
                var state = recovery.details(sample.booking()).contactActions().get(sample.refund());
                assertEquals(paused, state.paused());
                assertTrue(state.version() > version);
                assertThrows(AppException.class, () -> recovery.changeRecipientContact(sample.booking(), sample.refund(), version, !paused, "Tab cũ"));
                var changes = recipientAudit.findByReservationIdOrderByOccurredAtUtcDescIdDesc(sample.booking()).stream()
                        .filter(row -> row.getNewValueJson() != null && row.getNewValueJson().has("recipientContactPaused")
                                && row.getNewValueJson().get("recipientContactPaused").asBoolean() == paused).toList();
                assertEquals(1, changes.size());
                assertTrue(sample.admins().stream().anyMatch(admin -> admin.getId().equals(changes.get(0).getActorUserId())));
                assertFalse(changes.get(0).getDetailJson().path("reason").asText().isBlank());
            }
        } finally { pool.shutdownNow(); }
        var actual = paymentRefundRepository.findById(sample.refund()).orElseThrow();
        assertEquals(RefundStatus.AWAITING_CUSTOMER_INFO, actual.getStatus());
        assertEquals(0, actual.disbursedAmount());
        assertEquals(1, paymentRefundRepository.findByReservationId(sample.booking()).size());
    }

    @Test
    void guestNoticeExpiresCanBeReissuedAndOnlyWritesItsOwnRefund() {
        var type = roomType(2);
        room(type);
        var historic = confirmedReservation(customer(), type, 1, 1);
        var profile = historic.getCustomerProfile();
        profile.setLinkedUser(null);
        profile.setEmail("guest-notice@example.test");
        String guestCapability = UUID.randomUUID().toString();
        historic.setGuestToken(guestCapability);
        reservationService.cancelByStaff(historic.getId(), cancellation("Kiểm tra thư", true));
        var row = outbox.findByReservationIdOrderByIdDesc(historic.getId()).stream()
                .filter(n -> n.getNotificationType().equals("REFUND_ACCOUNT")).findFirst().orElseThrow();
        String text = emailCodec.decode(row.getEncryptedMessage()).plainText();
        var link = java.util.regex.Pattern.compile("#token=([A-Za-z0-9_-]+)").matcher(text);
        assertTrue(link.find());
        String token = link.group(1);
        assertFalse(text.contains(guestCapability));
        assertTrue(bookingNotices.view(row.getId(), null, token).canEdit());
        row.setLinkExpiresAt(Instant.now().minusSeconds(1));
        assertThrows(AppException.class, () -> bookingNotices.view(row.getId(), null, token));
        row.setCreatedAtUtc(Instant.now().minus(java.time.Duration.ofDays(60)));
        var key = UUID.randomUUID().toString();
        bookingNotices.resend(historic.getId(), row.getId(), key);
        bookingNotices.resend(historic.getId(), row.getId(), key);
        var newRow = outbox.findByReservationIdOrderByIdDesc(historic.getId()).get(0);
        assertNotEquals(row.getLinkDigest(),newRow.getLinkDigest());
        assertEquals(row.getRefundId(),newRow.getRefundId());
        String newText = emailCodec.decode(newRow.getEncryptedMessage()).plainText();
        var newLink = java.util.regex.Pattern.compile("#token=([A-Za-z0-9_-]+)").matcher(newText);
        assertTrue(newLink.find());
        bookingNotices.submit(newRow.getId(), null, newLink.group(1), cancellation("test",true).getRefundRecipient());
        newRow.setCreatedAtUtc(Instant.now().minus(java.time.Duration.ofDays(31)));
        bookingNotices.resend(historic.getId(), newRow.getId(), UUID.randomUUID().toString());
        var access = outbox.findByReservationIdOrderByIdDesc(historic.getId()).get(0);
        assertEquals("REFUND_ACCOUNT_ACCESS", access.getNotificationType());
        assertTrue(bookingNotices.isRelevant(access));
        assertEquals(2,outbox.findByReservationIdOrderByIdDesc(historic.getId()).stream()
                .filter(n -> n.getNotificationType().equals("REFUND_ACCOUNT")).count());
        String refundId = access.getRefundId();
        reloadPersistenceContext();
        var details = paymentRefundService.getManualDetails(refundId);
        bookingNotices.requestCorrection(historic.getId(), refundId, details.getRefundVersion(), true, null);
        var correction = outbox.findByReservationIdOrderByIdDesc(historic.getId()).get(0);
        assertEquals("REFUND_ACCOUNT_CORRECTION", correction.getNotificationType());
        var correctionToken = java.util.regex.Pattern.compile("#token=([A-Za-z0-9_-]+)")
                .matcher(emailCodec.decode(correction.getEncryptedMessage()).plainText());
        assertTrue(correctionToken.find());
        assertThrows(AppException.class, () -> bookingNotices.view(correction.getId(), null, newLink.group(1)));
        var corrected = cancellation("Tài khoản đúng", true).getRefundRecipient();
        corrected.setAccountNumber("123456780654");
        bookingNotices.submit(correction.getId(), null, correctionToken.group(1), corrected);
        reloadPersistenceContext();
        assertTrue(bookingNotices.view(correction.getId(), null, correctionToken.group(1))
                .recipient().getAccountNumberMasked().endsWith("0654"));
    }

    @Autowired com.hotel.backend.service.EmailOutboxCodec emailCodec;

    @Test
    void bankPayoutFollowsTheAccountAndNeverAReassignedLogin() {
        var type = roomType(2);
        room(type);
        var owner = customer();
        var booking = confirmedReservation(owner, type, 1, 1);
        long id = booking.getId();
        reservationService.cancelByStaff(id, cancellation("Hủy phòng", true));
        var refund = paymentRefundRepository.findByReservationId(id).get(0);
        String refundId = refund.getId();
        var account = cancellation("Tài khoản thử", true).getRefundRecipient();
        refundRecipientService.submitForRefund(refundId, account, owner, null);
        reloadPersistenceContext();
        var original = paymentRefundService.getManualDetails(refundId);
        assertTrue(original.isVerificationRequired());
        var started = verifiedBankBegin(refundId, bankOperator());
        assertNotNull(started.getRefundQrCodeUrl());
        reloadPersistenceContext();
        var savedStart = paymentRefundService.getManualDetails(refundId).getPayoutStartedAt();
        assertNotNull(savedStart);
        var actor = userRepository.findById(bankOperator().getId()).orElseThrow();
        var oldName = actor.getUsername();
        actor.setUsername("renamed-" + suffix());
        userRepository.saveAndFlush(actor);
        var replacement = staff();
        replacement.setUsername(oldName);
        userRepository.saveAndFlush(replacement);
        reloadPersistenceContext();
        assertNull(paymentRefundService.getManualDetails(refundId).getRefundQrCodeUrl());
        try {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(replacement, null, replacement.getAuthorities()));
            assertNull(paymentRefundService.getManualDetails(refundId).getRefundQrCodeUrl());
            assertThrows(AppException.class, () -> paymentRefundService.beginBankPayout(
                    refundId, started.getRefundVersion(), replacement, BANK_SCREEN));
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(actor, null, actor.getAuthorities()));
            var resumed = paymentRefundService.beginBankPayout(refundId, started.getRefundVersion(), actor, BANK_SCREEN);
            assertEquals(savedStart, resumed.getPayoutStartedAt());
            assertEquals(started.getRefundVersion(), resumed.getRefundVersion());
            assertEquals(started.getRefundQrCodeUrl(), paymentRefundService.getManualDetails(refundId, BANK_SCREEN).getRefundQrCodeUrl());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void wrongAccountLocksPayoutSendsOneLinkAndUsesTheCustomersNewVersion() {
        var type = roomType(2);
        room(type);
        var owner = customer();
        var booking = confirmedReservation(owner, type, 1, 1);
        long id = booking.getId();
        reservationService.cancelByStaff(id, cancellation("Hủy phòng", true));
        var refund = paymentRefundRepository.findByReservationId(id).get(0);
        String refundId = refund.getId();
        var account = cancellation("Tài khoản thử", true).getRefundRecipient();
        String oldNumber = account.getAccountNumber();
        refundRecipientService.submitForRefund(refundId, account, owner, null);
        reloadPersistenceContext();
        var original = paymentRefundService.getManualDetails(refundId);
        assertTrue(original.isVerificationRequired());
        var started = verifiedBankBegin(refundId, bankOperator());
        assertNotNull(started.getRefundQrCodeUrl());
        var caseFile = recovery.details(id);
        assertTrue(caseFile.payoutStatuses().get(refundId).contains("Đang chờ ngân hàng xác nhận."));
        assertNotNull(caseFile.blocker());
        assertThrows(AppException.class, () -> bookingNotices.requestCorrection(id, refundId, started.getRefundVersion(), false, null));
        var result = bookingNotices.requestCorrection(id, refundId, started.getRefundVersion(), true, "Đã kiểm tra ngân hàng.");
        bookingNotices.requestCorrection(id, refundId, started.getRefundVersion(), true, "Đã kiểm tra ngân hàng.");
        var rows = outbox.findByReservationIdOrderByIdDesc(id).stream()
                .filter(n -> "REFUND_ACCOUNT_CORRECTION".equals(n.getNotificationType())).toList();
        assertEquals(1, rows.size());
        assertFalse(result.mailNeedsAttention());
        assertNotNull(rows.get(0).getEncryptedMessage());
        long notice = rows.get(0).getId();
        assertEquals(notice, result.correctionEmail().noticeId());
        assertFalse(result.correctionEmail().canResendNow());
        assertTrue(emailCodec.decode(rows.get(0).getEncryptedMessage()).plainText().contains("/booking/notice?id=" + notice));
        assertTrue(bookingNotices.view(notice, owner, null).correctionRequested());
        assertTrue(bookingNotices.view(notice, owner, null).canEdit());
        assertThrows(AppException.class, () -> bookingNotices.view(notice, customer(), null));
        var waiting = paymentRefundService.getManualDetails(refundId);
        assertTrue(waiting.isWaitingForRecipientCorrection());
        assertEquals(notice, waiting.getCorrectionEmail().noticeId());
        assertNull(waiting.getRefundQrCodeUrl());
        assertFalse(waiting.isPayoutStartRequired());
        assertThrows(AppException.class, () -> paymentRefundService.beginBankPayout(refundId, waiting.getRefundVersion(), bankOperator()));
        var fallback = new ManualRefundFallbackOpenRequest();
        fallback.setReason("Kiểm thử");
        assertThrows(AppException.class, () -> paymentRefundService.openManualFallback(refundId, fallback, admin()));
        assertThrows(AppException.class, () -> bookingNotices.submit(notice, owner, null, account));
        account.setAccountNumber("123456780321");
        assertThrows(AppException.class, () -> refundRecipientService.submitForRefund(refundId, account, staff(), null));
        bookingNotices.submit(notice, owner, null, account);
        reloadPersistenceContext();
        assertFalse(bookingNotices.isRelevant(rows.get(0)));
        assertTrue(bookingNotices.view(notice, owner, null).recipient().getAccountNumberMasked().endsWith("0321"));
        var reviewRequired = paymentRefundService.getManualDetails(refundId);
        assertTrue(reviewRequired.isVerificationRequired());
        assertEquals(original.getAccountHolderName(), reviewRequired.getCancellationReceipt().payer());
        assertNull(reviewRequired.getRefundQrCodeUrl());
        documentDeposit(paymentRefundRepository.findById(refundId).orElseThrow());
        var updated = paymentRefundService.getManualDetails(refundId);
        assertNull(updated.getCorrectionEmail());
        assertThrows(AppException.class, () -> bookingNotices.requestCorrection(id, refundId, started.getRefundVersion(), true, ""));
        assertFalse(updated.isWaitingForRecipientCorrection());
        assertTrue(updated.isPayoutStartRequired());
        assertTrue(paymentRefundService.beginBankPayout(refundId, updated.getRefundVersion(), bankOperator(), BANK_SCREEN).getRefundQrCodeUrl()
                .contains("acc=123456780321"));

        var context = org.springframework.security.core.context.SecurityContextHolder.getContext();
        var originalAuth = context.getAuthentication();
        var operator = userRepository.save(admin());
        try {
            context.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                    operator, null, operator.getAuthorities()));
            var change = recipientAudit.findByReservationIdOrderByOccurredAtUtcDescIdDesc(id).stream()
                    .filter(log -> "REFUND_RECIPIENT".equals(log.getTargetType()) && log.getOldValueJson() != null).findFirst().orElseThrow();
            String oldId = change.getOldValueJson().path("recipientId").asText();
            String newId = change.getNewValueJson().path("recipientId").asText();
            assertEquals(original.getRecipientId(), oldId);
            assertEquals(updated.getRecipientId(), newId);
            assertFalse(change.getOldValueJson().toString().contains(oldNumber));
            assertFalse(change.getNewValueJson().toString().contains(account.getAccountNumber()));
            assertEquals(oldNumber, recipientAccess.historical(id, oldId).accountNumber());
            assertEquals(account.getAccountNumber(), recipientAccess.historical(id, newId).accountNumber());
            assertEquals(account.getAccountNumber(), recipientAccess.current(id, refundId).accountNumber());
            assertTrue(recipientAccess.history(id).stream().anyMatch(v -> v.recipientId().equals(oldId)));
            assertThrows(AppException.class, () -> recipientAccess.historical(id + 100000, oldId));
            assertThrows(AppException.class, () -> recipientAccess.current(id + 100000, refundId));
            assertEquals(3, recipientAudit.findByReservationIdOrderByOccurredAtUtcDescIdDesc(id).stream()
                    .filter(log -> log.getDetails().startsWith("Đã xem tài khoản") && operator.getId().equals(log.getActorUserId())).count());
        } finally {
            context.setAuthentication(originalAuth);
        }
        var afterNewQr = paymentRefundService.getManualDetails(refundId);
        bookingNotices.requestCorrection(id, refundId, afterNewQr.getRefundVersion(), true, "Không còn lệnh chờ.");
        var secondNotices = outbox.findByReservationIdOrderByIdDesc(id).stream()
                .filter(n -> "REFUND_ACCOUNT_CORRECTION".equals(n.getNotificationType())).toList();
        assertEquals(2, secondNotices.size());
        assertTrue(bookingNotices.isRelevant(secondNotices.get(0)));
        assertFalse(bookingNotices.isRelevant(secondNotices.get(1)));
        assertEquals(1, paymentRefundRepository.findByReservationId(id).size());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void outgoingDebitDuringCorrectionStopsCustomerEditsAndPreventsASecondPayout(boolean matchingAmount) {
        var type = roomType(2);
        room(type);
        var owner = customer();
        var booking = confirmedReservation(owner, type, 1, 1);
        long id = booking.getId();
        reservationService.cancelByStaff(id, cancellation("Hủy phòng", true));
        var refund = paymentRefundRepository.findByReservationId(id).get(0);
        var account = cancellation("Tài khoản thử", true).getRefundRecipient();
        refundRecipientService.submitForRefund(refund.getId(), account, owner, null);
        reloadPersistenceContext();
        var details = paymentRefundService.getManualDetails(refund.getId());
        bookingNotices.requestCorrection(id, refund.getId(), details.getRefundVersion(), true, null);
        var debit = outgoingFor(refund);
        var notice = outbox.findByReservationIdOrderByIdDesc(id).stream()
                .filter(n -> "REFUND_ACCOUNT_CORRECTION".equals(n.getNotificationType())).findFirst().orElseThrow();
        account.setAccountNumber("123456780321");
        assertFalse(bookingNotices.view(notice.getId(), owner, null).canEdit());
        assertThrows(AppException.class, () -> bookingNotices.submit(notice.getId(), owner, null, account));
        if (matchingAmount) {
            assertNull(paymentRefundService.recordSePayOutgoing(refund.getId(), debit, refund.getAmount()));
        } else {
            debit.setAmount(refund.getAmount() - 1L);
            paymentRefundService.holdRecipientCorrectionForMismatchedDebit(refund.getId());
        }
        reloadPersistenceContext();
        var review = paymentRefundService.getManualDetails(refund.getId());
        assertTrue(review.isRecipientCorrectionUnderReview());
        assertFalse(review.isWaitingForRecipientCorrection());
        assertNull(review.getCorrectionEmail());
        assertTrue(review.isBankDebitReported());
        assertFalse(review.isCanRequestRecipientCorrection());
        assertTrue(review.isPayoutReconciliationRequired());
        assertNull(review.getRefundQrCodeUrl());
        assertThrows(AppException.class, () -> paymentRefundService.beginBankPayout(refund.getId(), review.getRefundVersion(), bankOperator()));
        var fallback = new ManualRefundFallbackOpenRequest();
        fallback.setReason("Kiểm tra giao dịch");
        assertThrows(AppException.class, () -> paymentRefundService.openManualFallback(refund.getId(), fallback, admin()));
        assertThrows(AppException.class, () -> bookingNotices.requestCorrection(id, refund.getId(), review.getRefundVersion(), true, "Kiểm tra"));
        assertThrows(AppException.class, () -> refundRecipientService.submitForRefund(refund.getId(), account, owner, null));
        assertNull(paymentRefundService.recordSePayOutgoing(refund.getId(), outgoingFor(refund), refund.getAmount()));
        assertEquals(0L, paymentRefundRepository.findById(refund.getId()).orElseThrow().disbursedAmount());
    }

    @Test
    void qrShowsTheActualEmailOutcomeAndEnforcesTheSameResendTimeAsTheCommand() {
        var type = roomType(2);
        room(type);
        var owner = customer();
        var booking = confirmedReservation(owner, type, 1, 1);
        long bookingId = booking.getId();
        reservationService.cancelByStaff(bookingId, cancellation("Kiểm tra email", true));
        var refund = paymentRefundRepository.findByReservationId(bookingId).get(0);
        String refundId = refund.getId();
        refundRecipientService.submitForRefund(refundId, cancellation("Tài khoản thử", true).getRefundRecipient(), owner, null);
        reloadPersistenceContext();
        var start = paymentRefundService.getManualDetails(refundId);
        var email = bookingNotices.requestCorrection(bookingId, refundId, start.getRefundVersion(), true, null).correctionEmail();
        var row = outbox.findById(email.noticeId()).orElseThrow();
        assertEquals(AuditNotificationStatus.PENDING, email.status());
        assertFalse(email.canResendNow());
        assertTrue(email.resendAvailableAt().isAfter(Instant.now()));
        String key = UUID.randomUUID().toString();
        assertThrows(AppException.class, () -> bookingNotices.resend(bookingId, row.getId(), key));
        var earlier = Instant.now().minusSeconds(3600);
        paymentRefundRepository.findById(refundId).orElseThrow().setRecipientCorrectionRequestedAt(earlier.minusSeconds(1));
        row.setCreatedAtUtc(earlier);
        row.setStatus(AuditNotificationStatus.REVIEW_REQUIRED);
        row.setAcceptanceUncertain(true);
        assertNull(paymentRefundService.getManualDetails(refundId).getCorrectionEmail().resendAvailableAt());
        assertThrows(AppException.class, () -> bookingNotices.resend(bookingId, row.getId(), key));
        row.setStatus(AuditNotificationStatus.SENT);
        row.setAcceptanceUncertain(false);
        row.setDeliveryStatus("HARD_BOUNCE");
        row.setSentAtUtc(earlier);
        var bounced = paymentRefundService.getManualDetails(refundId).getCorrectionEmail();
        assertEquals("HARD_BOUNCE", bounced.deliveryStatus());
        assertTrue(bounced.canResendNow());
        var pastStay = reservationRepository.findById(bookingId).orElseThrow();
        pastStay.setCheckIn(LocalDateTime.now().minusDays(1));
        pastStay.setCheckOut(LocalDateTime.now().minusHours(2));
        var pastCase = recovery.details(bookingId);
        assertTrue(pastCase.blocker().contains("Đã hết thời hạn"));
        assertTrue(pastCase.payoutStatuses().get(refundId).contains("chờ khách sửa tài khoản"));
        bookingNotices.resend(bookingId, row.getId(), key);
        bookingNotices.resend(bookingId, row.getId(), key);
        var newest = paymentRefundService.getManualDetails(refundId).getCorrectionEmail();
        assertNotEquals(email.noticeId(), newest.noticeId());
        assertEquals(AuditNotificationStatus.PENDING, newest.status());
        assertFalse(newest.canResendNow());
        assertEquals(2, outbox.findByReservationIdOrderByIdDesc(bookingId).stream()
                .filter(n -> "REFUND_ACCOUNT_CORRECTION".equals(n.getNotificationType())).count());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false", "true,false", "true,true"})
    void onlyTheCorrectedQrCanCompleteTheExistingRefund(boolean startNewQr, boolean useNewMemo) {
        var type = roomType(2);
        room(type);
        var owner = customer();
        var booking = confirmedReservation(owner, type, 1, 1);
        reservationService.cancelByStaff(booking.getId(), cancellation("Hủy phòng", true));
        var refund = paymentRefundRepository.findByReservationId(booking.getId()).get(0);
        var id = refund.getId();
        var account = cancellation("Tài khoản thử", true).getRefundRecipient();
        refundRecipientService.submitForRefund(id, account, owner, null);
        reloadPersistenceContext();
        var original = verifiedBankBegin(id, bankOperator());
        try {
            var actor = bankOperator();
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(actor, null, actor.getAuthorities()));
            bookingNotices.requestCorrection(booking.getId(), id, original.getRefundVersion(), true, null);
        } finally {
            SecurityContextHolder.clearContext();
        }
        account.setAccountNumber("123456780654");
        refundRecipientService.submitForRefund(id, account, owner, null);
        reloadPersistenceContext();
        var current = paymentRefundService.getManualDetails(id);
        assertTrue(current.isVerificationRequired());
        if (startNewQr) current = verifiedBankBegin(id,bankOperator());
        assertEquals(original.getRefundCode(), current.getRefundCode());
        assertNotEquals(original.getTransferContent(), current.getTransferContent());
        var debit = outgoingFor(refund);
        if (useNewMemo) {
            assertEquals(RefundStatus.SUCCEEDED, paymentRefundService.recordSePayOutgoing(id, debit, refund.getAmount(), current.getTransferContent()).getStatus());
            assertEquals(RefundStatus.SUCCEEDED, paymentRefundService.recordSePayOutgoing(id, debit, refund.getAmount(), current.getTransferContent()).getStatus());
            assertEquals(refund.getAmount().longValue(), paymentRefundRepository.findById(id).orElseThrow().disbursedAmount());
        } else {
            assertNull(paymentRefundService.recordSePayOutgoing(id, debit, refund.getAmount(), original.getTransferContent()));
            debit.setStatus(PaymentProviderEventStatus.REVIEW_REQUIRED);
            var review = paymentRefundService.getManualDetails(id);
            assertTrue(review.isRecipientCorrectionUnderReview());
            assertNull(review.getRefundQrCodeUrl());
            assertNull(paymentRefundService.recordSePayOutgoing(id, outgoingFor(refund), refund.getAmount(), current.getTransferContent()));
            assertEquals(0L, paymentRefundRepository.findById(id).orElseThrow().disbursedAmount());
        }
        assertEquals(1, paymentRefundRepository.findByReservationId(booking.getId()).size());
    }

    private PaymentProviderEvent outgoingFor(PaymentRefund refund) {
        String eventSuffix = suffix();
        return paymentProviderEventRepository.save(
                PaymentProviderEvent.builder()
                        .provider(PaymentProvider.SEPAY)
                        .providerEventId("refund-out-" + eventSuffix)
                        .providerTxnId("bank-out-" + eventSuffix)
                        .bankReferenceCode("BANK-REF-" + eventSuffix)
                        .dedupKey("sepay:event:refund-out-" + eventSuffix)
                        .status(PaymentProviderEventStatus.RECEIVED)
                        .payloadHash("a".repeat(64))
                        .transferType("out")
                        .amount(refund.getAmount())
                        .paymentCode(refund.getRefundCode())
                        .providerOccurredAtUtc(Instant.now())
                        .receivedAtUtc(Instant.now())
                        .processingAttempts(1)
                        .build());
    }

    @Test
    void matchedDebitSettlesRefundAfterRoomHasAlreadyBeenReleased() {
        RoomType type = roomType(2);
        room(type);
        User guest = customer();
        Reservation reservation = confirmedReservation(guest, type, 1, 1);
        reservationService.cancelReservation(reservation.getId(), cancellation("Khách đổi lịch", false), guest, null);
        reservationService.approveCancellation(reservation.getId(), cancellation("Hoàn tiền đặt phòng", true));
        reloadPersistenceContext();
        PaymentRefund refund = paymentRefundRepository.findByReservationId(reservation.getId()).get(0);
        assertEquals(HoldStatus.RELEASED, holdOf(reservation.getId()).getStatus());
        var verified = verifiedBankBegin(refund.getId(),bankOperator());
        var debit = outgoingFor(refund);
        var completed = paymentRefundService.recordSePayOutgoing(refund.getId(), debit, refund.getAmount(),verified.getTransferContent());
        assertEquals(RefundStatus.SUCCEEDED, completed.getStatus());
        assertEquals(refund.getAmount(), completed.getActualRefundAmount());
        assertFalse(completed.isAwaitingStaffConfirmation());
        assertNotNull(completed.getCompletedAtUtc());
        reloadPersistenceContext();
        assertEquals(ReservationStatus.CANCELLED, reservationRepository.findById(reservation.getId()).orElseThrow().getStatus());
        assertEquals(HoldStatus.RELEASED, holdOf(reservation.getId()).getStatus());
        assertEquals(RefundStatus.SUCCEEDED, reservationService.getReservation(reservation.getId(), guest, null).getRefunds().get(0).getStatus());
    }

    @Test
    void aSecondRefundCanReceiveBankDetailsWhileTheFirstIsUnderReview() {
        Reservation reservation = directConfirmedReservation(LocalDateTime.now().plusDays(1));
        User admin = userRepository.save(admin());
        var first = paymentRefundRepository.saveAndFlush(PaymentRefund.builder()
                .reservation(reservation).channel(RefundChannel.MANUAL_BANK_TRANSFER).provider(PaymentProvider.SEPAY)
                .status(RefundStatus.AWAITING_CUSTOMER_INFO).requestId("qa-" + suffix()).amount(10_000L).build());
        var account = new RefundRecipientRequest();
        account.setBankCode("VCB");
        account.setBankName("Vietcombank");
        account.setAccountNumber("000000001234");
        account.setAccountHolderName("KHACH THU");
        var initial = refundRecipientService.submit(reservation.getId(), account, admin, null);
        account.setAccountNumber("000000000987");
        var changed = refundRecipientService.submit(reservation.getId(), account, admin, null);
        reloadPersistenceContext();
        assertNotEquals(initial.getRecipientId(), changed.getRecipientId());
        assertEquals(RefundRecipientStatus.SUPERSEDED, entityManager.find(RefundRecipient.class, initial.getRecipientId()).getStatus());
        assertEquals(first.getId(), entityManager.find(RefundRecipient.class, initial.getRecipientId()).getPaymentRefund().getId());
        assertEquals("000000000987", paymentRefundService.getManualDetails(first.getId()).getAccountNumber());
        account.setAccountNumber("000000001234");
        refundRecipientService.submitForRefund(first.getId(), account, admin, null);
        var reason = new ManualRefundFallbackOpenRequest();
        reason.setReason("Đang kiểm tra chứng từ thử");
        paymentRefundService.openManualFallback(first.getId(), reason, admin);
        assertTrue(refundRecipientService.getMasked(reservation.getId(), admin, null).isLocked());
        var second = paymentRefundRepository.saveAndFlush(PaymentRefund.builder()
                .reservation(reservation).channel(RefundChannel.MANUAL_BANK_TRANSFER).provider(PaymentProvider.SEPAY)
                .status(RefundStatus.AWAITING_CUSTOMER_INFO).requestId("qa-" + suffix()).amount(5_000L).build());
        account.setAccountNumber("000000005678");
        refundRecipientService.submit(reservation.getId(), account, admin, null);
        assertFalse(refundRecipientService.getMasked(reservation.getId(), admin, null).isLocked());
        reloadPersistenceContext();
        assertEquals("000000001234", paymentRefundService.getManualDetails(first.getId()).getAccountNumber());
        assertEquals(RefundRecipientStatus.SUBMITTED, paymentRefundService.getManualDetails(first.getId()).getRecipientStatus());
        assertEquals("000000005678", paymentRefundService.getManualDetails(second.getId()).getAccountNumber());
    }

    private static final String BANK_SCREEN = UUID.randomUUID().toString();
    private static final String PAYER = "Nguyễn Thị Bình";

    private com.hotel.backend.dto.request.VerifyPayoutRequest depositCheck(PaymentRefund r, String name,
            String delegate, String reference, String method, boolean stopped) {
        RefundRecipientRequest account = null;
        if (!r.requiresCashClaim()) {
            var snapshot = paymentRefundService.getManualDetails(r.getId());
            account = new RefundRecipientRequest();
            account.setBankCode(snapshot.getBankCode());
            account.setBankName(snapshot.getBankName());
            account.setAccountNumber(snapshot.getAccountNumber());
            account.setAccountHolderName(snapshot.getAccountHolderName());
        }
        var key = "deposit:" + r.getId();
        return new com.hotel.backend.dto.request.VerifyPayoutRequest(r.getVersion(),r.getPaymentTransaction().getId(),
                r.getAmount(),r.getChannel().name(),key,name,delegate == null ? name : delegate,
                delegate == null ? key : reference != null && reference.startsWith("Thỏa thuận ") ? "HOLDER" : "PROXY",
                method,reference,null,true,false,account,stopped,
                stopped ? "Đã dừng, khách chưa nhận tiền" : null);
    }

    private void documentDeposit(PaymentRefund r) {
        String name = r.requiresCashClaim() ? PAYER : paymentRefundService.getManualDetails(r.getId()).getAccountHolderName();
        var verified = paymentRefundService.verifyPayout(r.getId(),
                depositCheck(r,name,null,null,"DEPOSIT_REGISTER",false), userRepository.save(admin()));
        assertEquals(name, verified.getCancellationReceipt().holder());
        assertNull(verified.getCancellationReceipt().deliveredTo());
    }

    private com.hotel.backend.dto.response.ManualRefundDetailsResponse verifiedBankBegin(String id, User actor) {
        var r = paymentRefundRepository.findById(id).orElseThrow();
        documentDeposit(r);
        return paymentRefundService.beginBankPayout(id, r.getVersion(), actor, BANK_SCREEN);
    }

    @Test
    void cancellationAuthorityDirectAndJointVerificationRemainDistinct() {
        var r = cancelledAdvance(true);
        var admin = userRepository.save(admin());
        String id = r.getId();
        var originalVersion = r.getVersion();
        var identity = depositCheck(r,PAYER,null,null,"ORIGINAL_RECEIPT",false);
        var begin = new CashDeskRequest(originalVersion, BANK_SCREEN, "OFF_SHIFT",false,null,null,identity);
        var response = paymentRefundService.beginCashPayout(id, begin, admin);
        assertNull(response.getCancellationReceipt().deliveredTo());
        assertEquals(PAYER,response.getCancellationReceipt().receiver());
        assertEquals(originalVersion,response.getCancellationReceipt().version());
        assertEquals(admin.getId(),r.getCashClaimUserId());
        assertNull(r.getCashClaimShiftId());
        assertThrows(AppException.class, () -> paymentRefundService.beginCashPayout(id, begin, admin));
        assertNull(r.getActualRefundAmount());
    }

    @Test
    void cancellationAuthorityRequiresIndependentEvidenceForEachRole() {
        var r = cancelledAdvance(true);
        var admin = userRepository.save(admin());
        for (String note : new String[]{"An","Nguyễn Thị Bình","Ảnh chuyển khoản","Tôi đã kiểm tra"})
            assertThrows(AppException.class, () -> paymentRefundService.verifyPayout(r.getId(),
                    depositCheck(r,PAYER,null,null,note,false),admin));
        assertThrows(AppException.class, () -> paymentRefundService.verifyPayout(r.getId(),
                depositCheck(r,PAYER,"Cường","Chị Bình đã đồng ý","BANK_RECORD",false),admin));
        assertNull(r.getPayoutEvidence());
        assertNull(r.getCashClaimUserId());
        assertNull(r.getActualRefundAmount());
        var checked = paymentRefundService.verifyPayout(r.getId(),
                depositCheck(r,PAYER,"An","Thỏa thuận 21/12 mục 2","BANK_RECORD",false),admin);
        assertEquals("An",checked.getCancellationReceipt().holder());
        assertFalse(checked.getCancellationReceipt().proxy());
        assertEquals(PAYER,checked.getCancellationReceipt().payer());
    }

    @Test
    void cancellationAuthoritySameAccountDoesNotProveOwnershipOrMandate() {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var id = r.getId();
        var details = paymentRefundService.getManualDetails(id);
        assertNull(details.getTransferContent());
        assertThrows(AppException.class, () -> paymentRefundService.verifyPayout(id,
                depositCheck(r,PAYER,null,null,"BANK_RECORD",false),admin));
        var delegated = depositCheck(r,PAYER,details.getAccountHolderName(),"Sổ liên hệ 21/12 mục 4","BANK_RECORD",false);
        var started = paymentRefundService.beginBankPayout(id,r.getVersion(),admin,BANK_SCREEN,delegated);
        assertNotNull(started.getRefundQrCodeUrl());
        assertTrue(started.getCancellationReceipt().proxy());
        assertNull(paymentRefundService.getManualDetails(id, UUID.randomUUID().toString()).getRefundQrCodeUrl());
        assertNull(r.getActualRefundAmount());
    }

    private PaymentRefund cancelledAdvance(boolean cash) {
        var type = roomType(2);
        room(type);
        var owner = customer();
        var booking = confirmedReservation(owner, type, 1, 1);
        var cancel = cancellation("Hủy đơn đã đặt cọc", true);
        if (cash) cancel.setRefundChannel(RefundChannel.CASH_AT_COUNTER);
        reservationService.cancelByStaff(booking.getId(), cancel);
        var refund = paymentRefundRepository.findByReservationId(booking.getId()).get(0);
        if (!cash && refund.getRecipient() == null)
            refundRecipientService.submitForRefund(refund.getId(), cancel.getRefundRecipient(), owner, null);
        reloadPersistenceContext();
        return paymentRefundRepository.findById(refund.getId()).orElseThrow();
    }

    @Test
    void cancellationAuthorityBlocksCashEvenWithMoneyAndRole() {
        var r = cancelledAdvance(true);
        var staff = userRepository.save(staff());
        openCashierShift(staff);
        fundRefundDrawer(staff, r.getAmount());
        var drawer = cashierShiftService.current(staff).id();
        var cmd = new CashDeskRequest(r.getVersion(), UUID.randomUUID().toString(), null, false, null, drawer);
        var error = assertThrows(AppException.class, () -> paymentRefundService.beginCashPayout(r.getId(), cmd, staff));
        assertTrue(error.getMessage().contains("xác minh"), error::getMessage);
        assertNull(r.getCashClaimUserId());
        assertNull(r.getActualRefundAmount());
        assertEquals(ReservationStatus.CANCELLED, r.getReservation().getStatus());
    }

    @Test
    void cancellationAuthorityBlocksAdminWithoutProofOfPayee() {
        var r = cancelledAdvance(true);
        var manager = userRepository.save(admin());
        var cmd = new CashDeskRequest(r.getVersion(), UUID.randomUUID().toString(), "OFF_SHIFT", false, null, null);
        var error = assertThrows(AppException.class, () -> paymentRefundService.beginCashPayout(r.getId(), cmd, manager));
        assertTrue(error.getMessage().contains("xác minh"), error::getMessage);
        assertNull(r.getPayoutStartedAt());
    }

    @Test
    void cancellationAuthorityBlocksQrWithOnlyABankAccount() {
        var r = cancelledAdvance(false);
        assertNotNull(r.getRecipient());
        var admin = userRepository.save(admin());
        var error = assertThrows(AppException.class, () -> paymentRefundService.beginBankPayout(
                r.getId(), r.getVersion(), admin, UUID.randomUUID().toString()));
        assertTrue(error.getMessage().contains("xác minh"), error::getMessage);
        assertNull(r.getPayoutStartedAt());
        assertTrue(paymentRefundService.getManualDetails(r.getId()).isVerificationRequired());
    }

    @Test
    void independentDepositsWithTheSameAmountMustNotSharePermission() {
        var type = roomType(2);
        room(type);
        var booking = confirmedReservation(customer(),type,1,1);
        long part = depositAmount(booking);
        // The allocation rule sorts by createdAt. Two calls can share a clock
        // tick, and rows returned by the database have no implied tie order.
        var depositAt = paymentTransactionRepository.findByReservationId(booking.getId()).stream()
                .filter(p -> p.getPurpose() == PaymentPurpose.DEPOSIT).findFirst().orElseThrow().getCreatedAt();
        org.awaitility.Awaitility.await().pollInterval(java.time.Duration.ofMillis(2))
                .atMost(java.time.Duration.ofSeconds(2)).until(() -> PaymentUtil.hotelNow().isAfter(depositAt.plusNanos(1_000_000)));
        var last = successfulPayment(booking,part,PaymentPurpose.FINAL_PAYMENT);
        assertTrue(last.getCreatedAt().isAfter(depositAt));
        var cancel = cancellation("Hai khoản độc lập",true);
        cancel.setRefundChannel(RefundChannel.CASH_AT_COUNTER);
        cancel.setCancellationPenaltyAmount(part / 2);
        cancel.setPenaltyReasonCode("LATE_CANCELLATION");
        cancel.setPenaltyNote("Giữ phí trên nguồn theo thứ tự đang áp dụng");
        reservationService.cancelByStaff(booking.getId(),cancel);
        reloadPersistenceContext();
        var rows = paymentRefundRepository.findByReservationId(booking.getId());
        assertEquals(2,rows.size());
        var a = rows.stream().filter(r -> r.getPaymentTransaction().getId().equals(last.getId())).findFirst().orElseThrow();
        var b = rows.stream().filter(r -> r!=a).findFirst().orElseThrow();
        assertEquals(part*2-part/2,a.getAmount()+b.getAmount());
        assertEquals(part,a.getAmount(),"Newest accepted transaction is allocated first");
        assertEquals(part-part/2,b.getAmount(),"The original deposit covers the remainder");
        assertEquals(List.of(part-part/2,part),rows.stream().map(PaymentRefund::getAmount).sorted().toList());
        var manager = userRepository.save(admin());
        var evidence = depositCheck(a,PAYER,"Cường","Sổ liên hệ 21/12 mục 4","BANK_RECORD",false);
        paymentRefundService.verifyPayout(a.getId(),evidence,manager);
        assertThrows(AppException.class,()-> paymentRefundService.verifyPayout(b.getId(),evidence,manager));
        assertNull(b.getPayoutEvidence());
        assertThrows(AppException.class,()->paymentRefundService.beginCashPayout(b.getId(),
                new CashDeskRequest(b.getVersion(),BANK_SCREEN,"OFF_SHIFT",false,null,null),manager));
        paymentRefundService.verifyPayout(b.getId(),depositCheck(b,"An",null,null,"DEPOSIT_REGISTER",false),manager);
        assertEquals("Cường",a.getPayoutEvidence().receiver());
        assertEquals("An",b.getPayoutEvidence().receiver());
        assertNotEquals(a.getPayoutEvidence().payerKey(),b.getPayoutEvidence().payerKey());
        assertEquals(0L,a.disbursedAmount()+b.disbursedAmount());
        var claimed = paymentRefundService.beginCashPayout(a.getId(),
                new CashDeskRequest(a.getVersion(),BANK_SCREEN,"OFF_SHIFT",false,null,null),manager);
        var confirm = new CashRefundCompleteRequest();
        confirm.setConfirmed(true);
        confirm.setVersion(claimed.getRefundVersion());
        confirm.setScreen(BANK_SCREEN);
        paymentRefundService.completeCashAtCounter(a.getId(),confirm,manager);
        assertEquals(part,a.disbursedAmount());
        assertEquals(0L,b.disbursedAmount());
        assertEquals("An",b.getPayoutEvidence().receiver());
        assertEquals("Cường",paymentRefundService.cashStatus(a.getId(),BANK_SCREEN,manager).getCancellationReceipt().deliveredTo());
        // The booking balance already deducts reserved obligations. The disbursed amount does not.
        long outstanding = paymentRefundService.getOutstandingReservedRefundAmount(booking.getId());
        long balance = paymentRefundService.getNetPaidAmount(booking.getId());
        assertEquals(part-part/2,outstanding);
        assertEquals(part/2,balance);
        assertEquals(part,balance+outstanding);
        assertEquals(part,part*2-a.disbursedAmount()-b.disbursedAmount());
    }

    @Test
    void retainingAllTheDepositLeavesNoAuthorityToIssue() {
        var type = roomType(2);
        room(type);
        var booking = confirmedReservation(customer(),type,1,1);
        var cancel = cancellation("Hủy sát giờ",true);
        cancel.setCancellationPenaltyAmount(depositAmount(booking));
        cancel.setPenaltyReasonCode("LATE_CANCELLATION");
        cancel.setPenaltyNote("Giữ toàn bộ phí theo chính sách");
        reservationService.cancelByStaff(booking.getId(),cancel);
        reloadPersistenceContext();
        assertEquals(ReservationStatus.CANCELLED,reservationRepository.findById(booking.getId()).orElseThrow().getStatus());
        assertTrue(paymentRefundRepository.findByReservationId(booking.getId()).isEmpty());
    }

    @Test
    void revokeDuringClaimRequiresAnExplicitStopAndPreservesTheHold() {
        var r = heldCancellation();
        var manager = userRepository.save(admin());
        var version = r.getVersion();
        var drawer = r.getCashClaimShiftId();
        var owner = r.getCashClaimUserId();
        var cmd = new com.hotel.backend.dto.request.VerifyPayoutRequest(version,r.getPaymentTransaction().getId(),
                r.getAmount(),r.getChannel().name(),null,null,null,null,null,null,null,false,true,null,false,"Cần làm rõ ủy quyền");
        var revoked = paymentRefundService.verifyPayout(r.getId(),cmd,manager);
        assertTrue(revoked.isVerificationRequired());
        assertNull(r.getCashScreenHash());
        assertEquals(drawer,r.getCashClaimShiftId());
        assertThrows(AppException.class,()->paymentRefundService.verifyPayout(r.getId(),
                depositCheck(r,PAYER,null,null,"ORIGINAL_RECEIPT",false),manager));
        assertThrows(AppException.class,()->paymentRefundService.verifyPayout(r.getId(),cmd,manager));
        var valid = paymentRefundService.verifyPayout(r.getId(),
                depositCheck(r,PAYER,null,null,"ORIGINAL_RECEIPT",true),manager);
        assertFalse(valid.isVerificationRequired());
        assertEquals(drawer,r.getCashClaimShiftId());
        assertEquals(owner,r.getCashClaimUserId());
        assertNull(r.getActualRefundAmount());
        assertNull(r.getCashScreenHash());
        assertEquals(PAYER,valid.getCancellationReceipt().receiver());
    }

    @Test
    void agreementOutlivesAnAccountChangeButNeverARevocation() {
        var r = cancelledAdvance(false);
        var manager = userRepository.save(admin());
        var id = r.getId();
        var info = paymentRefundService.getManualDetails(id);
        String holder = info.getAccountHolderName();
        String document = "Thỏa thuận 21/12 mục 4";
        paymentRefundService.verifyPayout(id,depositCheck(r,PAYER,holder,document,"BANK_RECORD",false),manager);
        var target = depositCheck(r,PAYER,holder,document,"BANK_RECORD",false).account();
        target.setAccountNumber("000000007634");
        refundRecipientService.submitForRefund(id,target,manager,null);
        var next = paymentRefundService.getManualDetails(id);
        assertTrue(next.isVerificationRequired());
        assertEquals(holder,next.getCancellationReceipt().holder());
        assertEquals(document,next.getCancellationReceipt().mandate());
        assertThrows(AppException.class,()->paymentRefundService.verifyPayout(id,
                depositCheck(r,PAYER,holder,"Sổ liên hệ 21/12 mục 2","BANK_RECORD",false),manager));
        paymentRefundService.verifyPayout(id,depositCheck(r,PAYER,holder,document,"BANK_RECORD",false),manager);
        target.setAccountNumber("000000007600");
        target.setAccountHolderName(PAYER);
        refundRecipientService.submitForRefund(id,target,manager,null);
        assertThrows(AppException.class,()->paymentRefundService.verifyPayout(id,
                depositCheck(r,PAYER,null,null,"BANK_RECORD",false),manager));
        assertNull(r.getPayoutStartedAt());
        var revoke = new com.hotel.backend.dto.request.VerifyPayoutRequest(r.getVersion(),r.getPaymentTransaction().getId(),
                r.getAmount(),r.getChannel().name(),null,null,null,null,null,null,null,false,true,null,false,"Hủy thỏa thuận cũ");
        var stopped = paymentRefundService.verifyPayout(id,revoke,manager);
        assertNull(stopped.getCancellationReceipt().holder());
        assertNull(stopped.getCancellationReceipt().mandate());
        assertNull(r.getActualRefundAmount());
    }

    @Test
    void activeAgreementDoesNotAllowPayingThePayerInstead() {
        var r = cancelledAdvance(true);
        var manager = userRepository.save(admin());
        var staff = userRepository.save(staff());
        paymentRefundService.verifyPayout(r.getId(),depositCheck(r,PAYER,"An","Thỏa thuận 21/12 mục 2","BANK_RECORD",false),manager);
        for (User actor : List.of(staff,manager)) {
            assertThrows(AppException.class,()->paymentRefundService.verifyPayout(r.getId(),
                    depositCheck(r,PAYER,null,null,"BANK_RECORD",false),actor));
        }
        assertEquals("An",r.getPayoutEvidence().receiver());
    }

    @Test
    void expiredCancellationOnlyAllowsRecordingAPreviousTransferWithEvidence() {
        var r = cancelledAdvance(false);
        var initiator = userRepository.save(admin());
        var admin = userRepository.save(admin());
        var v = depositCheck(r,PAYER,paymentRefundService.getManualDetails(r.getId()).getAccountHolderName(),
                "Sổ ủy quyền 21/12 mục 21","ORIGINAL_RECEIPT",false);
        Instant expires = Instant.now().plusSeconds(2);
        var permission = new com.hotel.backend.dto.request.VerifyPayoutRequest(v.version(),v.paymentId(),v.amount(),v.channel(),
                v.payerKey(),v.payer(),v.receiver(),v.receiverKey(),v.basis(),v.mandate(),expires,true,false,v.account(),false,null);
        var qr = paymentRefundService.beginBankPayout(r.getId(),r.getVersion(),initiator,BANK_SCREEN,permission);
        var whenPaid = LocalDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
        var fallback = new ManualRefundFallbackOpenRequest();
        fallback.setReason("Đã chuyển trong thời hạn và đối chiếu sao kê ngân hàng");
        paymentRefundService.openManualFallback(r.getId(),fallback,admin);
        var proof = refundReceipt(admin);
        paymentRefundService.attachManualTransferProof(r.getId(),proof.getId(),admin);
        assertTrue(Instant.now().isBefore(expires));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(()->Instant.now().isAfter(expires));
        var view = paymentRefundService.getManualDetails(r.getId(),BANK_SCREEN);
        assertTrue(view.isPayoutReconciliationRequired());
        assertNull(view.getRefundQrCodeUrl());
        var completion = new ManualRefundCompleteRequest();
        completion.setRecipientId(qr.getRecipientId());
        completion.setRecipientVersion(qr.getRecipientVersion());
        completion.setRefundVersion(view.getRefundVersion());
        completion.setProofAssetId(proof.getId());
        completion.setFallbackReason(fallback.getReason());
        completion.setTransferredAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")));
        assertThrows(AppException.class,()->paymentRefundService.completeManualTransfer(r.getId(),completion,admin));
        completion.setTransferredAt(whenPaid);
        paymentRefundService.completeManualTransfer(r.getId(),completion,admin);
        var stored = paymentRefundService.getManualDetails(r.getId()).getCancellationReceipt();
        assertEquals(initiator.getId(),stored.operator());
        assertEquals(admin.getUsername(),r.getManualTransferredBy());
        assertEquals(v.receiver(),stored.deliveredTo());
        assertEquals(PAYER,stored.payer());
        assertEquals(r.getAmount(),r.getActualRefundAmount());
    }

    @Test
    void recordedCashBeforeRevocationPreservesIdentitiesAndNeverReissues() {
        var r = heldCancellation();
        var cashier = userRepository.findById(r.getCashClaimUserId()).orElseThrow();
        var manager = userRepository.save(admin());
        Instant delivery = Instant.now();
        // Revocation is exclusive. Model delivery strictly before it even on
        // machines where consecutive Instant.now() values are identical.
        org.awaitility.Awaitility.await().pollInterval(java.time.Duration.ofMillis(2))
                .atMost(java.time.Duration.ofSeconds(2)).until(() -> Instant.now().isAfter(delivery.plusMillis(1)));
        paymentRefundService.verifyPayout(r.getId(),new com.hotel.backend.dto.request.VerifyPayoutRequest(
                r.getVersion(),r.getPaymentTransaction().getId(),r.getAmount(),r.getChannel().name(),null,null,null,null,
                null,null,null,false,true,null,false,"Đã yêu cầu dừng giao"),manager);
        assertTrue(delivery.isBefore(r.getPayoutEvidence().revokedAt()));
        paymentRefundService.reviewCash(r.getId(),new com.hotel.backend.dto.request.CashReviewRequest(r.getVersion(),
                com.hotel.backend.dto.request.CashReviewRequest.Action.REPORT,"Mất phản hồi sau giao",null,false),cashier);
        assertNull(r.getActualRefundAmount());
        paymentRefundService.reviewCash(r.getId(),new com.hotel.backend.dto.request.CashReviewRequest(r.getVersion(),
                com.hotel.backend.dto.request.CashReviewRequest.Action.RECORD,"Kiểm đếm và đối chiếu biên nhận",delivery,true),cashier);
        var snapshot = paymentRefundService.cashStatus(r.getId(),BANK_SCREEN,manager);
        assertEquals(PAYER,snapshot.getCancellationReceipt().payer());
        assertEquals(PAYER,snapshot.getCancellationReceipt().deliveredTo());
        assertFalse(snapshot.isMayHandOver());
        assertEquals(500000L,r.disbursedAmount());
    }

    @Test
    void correctPayeeStillNeedsTheCurrentDrawerAndItsFullBalance() {
        var r = cancelledAdvance(true);
        documentDeposit(r);
        var staff = userRepository.save(staff());
        var denied = assertThrows(AppException.class,()->paymentRefundService.beginCashPayout(r.getId(),
                new CashDeskRequest(r.getVersion(),BANK_SCREEN,null,false,null,0L),staff));
        assertTrue(denied.getMessage().contains("mở ca"),denied::getMessage);
        openCashierShift(staff);
        Long id = cashierShiftService.current(staff).id();
        fundRefundDrawer(staff,r.getAmount()-1);
        var request = new CashDeskRequest(r.getVersion(),BANK_SCREEN,null,false,null,id);
        var shortage = assertThrows(AppException.class,()->paymentRefundService.beginCashPayout(r.getId(),request,staff));
        assertTrue(shortage.getMessage().contains("còn thiếu 1 ₫"),shortage::getMessage);
        assertNull(r.getCashClaimUserId());
        assertNull(r.getPayoutStartedAt());
        fundRefundDrawer(staff,1L);
        assertThrows(AppException.class,()->paymentRefundService.beginCashPayout(r.getId(),
                new CashDeskRequest(r.getVersion(),BANK_SCREEN,"OFF_SHIFT",false,null,null),staff));
        assertThrows(AppException.class,()->paymentRefundService.beginCashPayout(r.getId(),
                new CashDeskRequest(r.getVersion(),BANK_SCREEN,null,false,null,0L),staff));
        assertNull(r.getCashClaimShiftId());
        var held = paymentRefundService.beginCashPayout(r.getId(),request,staff);
        assertEquals(0L,held.getCashAfter());
        assertEquals(PAYER,held.getCancellationReceipt().receiver());
        assertEquals(r.getAmount(),paymentRefundService.cashStatus(r.getId(),BANK_SCREEN,staff).getAvailableCash());
    }

    @Test
    void issuedQrRejectsDestinationEditAndDoesNotAttributeAnUnrelatedDebitToTheNamedPerson() {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var pre = paymentRefundService.getManualDetails(r.getId());
        var v = depositCheck(r,pre.getAccountHolderName(),null,null,"BANK_RECORD",false);
        var issued = paymentRefundService.beginBankPayout(r.getId(),r.getVersion(),admin,BANK_SCREEN,v);
        assertEquals(pre.getAccountNumber(),issued.getAccountNumber());
        assertTrue(issued.getTransferContent().contains("TK"));
        var account = v.account();
        account.setAccountNumber("001212380000");
        assertThrows(AppException.class,()-> refundRecipientService.submitForRefund(r.getId(),account,admin,null));
        assertEquals(pre.getAccountNumber(),paymentRefundService.getManualDetails(r.getId()).getAccountNumber());
        var out = outgoingFor(r);
        assertNull(paymentRefundService.recordSePayOutgoing(r.getId(),out,r.getAmount(),"HOAN "+r.getRefundCode()+" TK0000"));
        var review = paymentRefundService.getManualDetails(r.getId(),BANK_SCREEN);
        assertTrue(review.isPayoutReconciliationRequired());
        assertNull(review.getRefundQrCodeUrl());
        assertNull(review.getCancellationReceipt().deliveredTo());
        assertNull(r.getActualRefundAmount());
        assertThrows(AppException.class,()->paymentRefundService.beginBankPayout(r.getId(),r.getVersion(),admin,BANK_SCREEN));
    }

    @Test
    void bankProofFoundOnlyAfterExpiryCanRecordButCannotReopenAPayout() {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var id = r.getId();
        var holder = paymentRefundService.getManualDetails(id).getAccountHolderName();
        var v = depositCheck(r,PAYER,holder,"Sổ liên hệ 21/12 mục 17","BANK_RECORD",false);
        var expires = Instant.now().plusSeconds(2);
        var authority = new com.hotel.backend.dto.request.VerifyPayoutRequest(v.version(),v.paymentId(),v.amount(),v.channel(),
                v.payerKey(),v.payer(),v.receiver(),v.receiverKey(),v.basis(),v.mandate(),expires,true,false,v.account(),false,null);
        var qr = paymentRefundService.beginBankPayout(id,r.getVersion(),admin,BANK_SCREEN,authority);
        assertNotNull(qr.getRefundQrCodeUrl());
        var bankTime = LocalDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
        assertTrue(Instant.now().isBefore(expires));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(()->Instant.now().isAfter(expires));
        var view = paymentRefundService.getManualDetails(id,BANK_SCREEN);
        assertNull(view.getRefundQrCodeUrl());
        assertEquals(Boolean.TRUE,view.getEarlierTransferOnly());
        assertEquals(holder,view.getCancellationReceipt().receiver());
        assertNull(view.getTransferContent());
        assertTrue(view.isPayoutReconciliationRequired());
        assertThrows(AppException.class,()->paymentRefundService.beginBankPayout(id,r.getVersion(),admin,BANK_SCREEN));
        var open = new ManualRefundFallbackOpenRequest();
        open.setReason("Đã đối chiếu biên lai chuyển thành công trước khi hết hạn và đúng tài khoản");
        open.setRefundVersion(r.getVersion()-1);
        assertThrows(AppException.class,()->paymentRefundService.openManualFallback(id,open,admin));
        open.setRefundVersion(r.getVersion());
        paymentRefundService.openManualFallback(id,open,admin);
        var proof = refundReceipt(admin);
        paymentRefundService.attachManualTransferProof(id,proof.getId(),admin);
        var ready = paymentRefundService.getManualDetails(id,BANK_SCREEN);
        assertNull(ready.getRefundQrCodeUrl());
        assertNull(ready.getTransferContent());
        assertNull(ready.getCancellationReceipt().deliveredTo());
        var completion = new ManualRefundCompleteRequest();
        completion.setRefundVersion(ready.getRefundVersion());
        completion.setRecipientId(qr.getRecipientId());
        completion.setRecipientVersion(qr.getRecipientVersion());
        completion.setProofAssetId(proof.getId());
        completion.setFallbackReason(open.getReason());
        completion.setTransferredAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")));
        assertThrows(AppException.class,()->paymentRefundService.completeManualTransfer(id,completion,admin));
        assertNull(r.getActualRefundAmount());
        completion.setTransferredAt(bankTime);
        paymentRefundService.completeManualTransfer(id,completion,admin);
        var paid = paymentRefundService.getManualDetails(id);
        assertEquals(holder,paid.getCancellationReceipt().deliveredTo());
        assertEquals(r.getAmount(),r.getActualRefundAmount());
        assertEquals(RefundCompletionMethod.MANUAL_FALLBACK,paid.getCancellationReceipt().result());
        assertNull(paid.getRefundQrCodeUrl());
    }

    @Test
    void bankStatementConfirmsOriginalAccountAndExpiredUnpaidInstructionCanBeReverified() {
        // Independent synthetic payer statement, not the hotel's collection account in a webhook.
        record Statement(String transaction, long received, String payer, String bank, String account) {}
        var r = cancelledAdvance(false);
        var payment = r.getPaymentTransaction();
        var statement = new Statement(payment.getTxnRef(), depositAmount(r.getReservation()),
                "CUSTOMER TEST","NCB","012345678901");
        var manager = userRepository.save(admin());
        String id = r.getId();
        var info = paymentRefundService.getManualDetails(id);
        assertEquals(statement.transaction(),info.getCancellationReceipt().reference());
        assertEquals(statement.received(),payment.getAmount());
        assertEquals(statement.bank(),info.getBankCode());
        assertEquals(statement.payer(),info.getAccountHolderName());
        assertEquals(statement.account(),info.getAccountNumber());
        var check = depositCheck(r,statement.payer(),null,null,"BANK_RECORD",false);
        var expires = Instant.now().plusSeconds(2);
        var limited = new com.hotel.backend.dto.request.VerifyPayoutRequest(check.version(),check.paymentId(),
                check.amount(),check.channel(),check.payerKey(),check.payer(),check.receiver(),check.receiverKey(),
                check.basis(),null,expires,true,false,check.account(),false,null);
        var first = paymentRefundService.beginBankPayout(id,r.getVersion(),manager,BANK_SCREEN,limited);
        assertTrue(first.getRefundQrCodeUrl().contains("acc="+statement.account()));
        var fallback = new ManualRefundFallbackOpenRequest();
        fallback.setRefundVersion(first.getRefundVersion());
        fallback.setReason("Đối chiếu lệnh đầu với ngân hàng");
        var opened = paymentRefundService.openManualFallback(id,fallback,manager);
        var back = new com.hotel.backend.dto.request.RefundQrReturnRequest();
        back.setRefundVersion(opened.getRefundVersion());
        back.setTransferState(com.hotel.backend.dto.request.RefundQrReturnRequest.TransferState.SENT_OR_UNKNOWN);
        paymentRefundService.returnToQr(id,back,manager);
        assertNull(paymentRefundService.getManualDetails(id,BANK_SCREEN).getRefundQrCodeUrl());
        assertThrows(AppException.class,()-> recovery.resumeVerifiedPayout(r.getReservation().getId(),id,"Chưa rõ kết quả"));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(()->Instant.now().isAfter(expires));
        recovery.verifyNoPayout(r.getReservation().getId(),id,"Đối chiếu sổ, ngân hàng xác nhận chưa phát lệnh","admin");
        recovery.resumeVerifiedPayout(r.getReservation().getId(),id,"Kết thúc đối soát, khách chưa nhận");
        reloadPersistenceContext();
        var resumed = paymentRefundRepository.findById(id).orElseThrow();
        var waiting = paymentRefundService.getManualDetails(id,BANK_SCREEN);
        assertTrue(waiting.isVerificationRequired());
        assertNull(waiting.getRefundQrCodeUrl());
        assertNull(resumed.getBankPayoutUserId());
        assertThrows(AppException.class,()->paymentRefundService.verifyPayout(id,limited,manager));
        var renewed = paymentRefundService.verifyPayout(id,depositCheck(resumed,statement.payer(),null,null,"BANK_RECORD",false),manager);
        assertEquals(statement.payer(),renewed.getCancellationReceipt().holder());
        assertFalse(renewed.isVerificationRequired());
        assertNull(renewed.getPayoutStartedAt());
        assertNull(resumed.getActualRefundAmount());
        assertNull(paymentRefundService.getManualDetails(id,BANK_SCREEN).getRefundQrCodeUrl());
        assertNotEquals(first.getRefundVersion(),renewed.getRefundVersion());
        assertEquals(1,paymentRefundRepository.findByReservationId(resumed.getReservation().getId()).size());
    }


    private void reportUncertain(PaymentRefund r, User actor) {
        var report = new com.hotel.backend.dto.request.RefundQrReturnRequest();
        report.setRefundVersion(r.getVersion());
        report.setTransferState(com.hotel.backend.dto.request.RefundQrReturnRequest.TransferState.SENT_OR_UNKNOWN);
        paymentRefundService.returnToQr(r.getId(),report,actor);
    }

    @Test
    void uncertainCancellationAcceptsOnlyTheEarlierDocumentedTransfer() {
        var r = cancelledAdvance(false);
        var initiator = userRepository.save(admin());
        var admin = userRepository.save(admin());
        var id = r.getId();
        var check = depositCheck(r,"CUSTOMER TEST",null,null,"BANK_RECORD",false);
        var expiry = Instant.now().plusSeconds(2);
        var limited = new com.hotel.backend.dto.request.VerifyPayoutRequest(check.version(), check.paymentId(),
                check.amount(), check.channel(), check.payerKey(), check.payer(), check.receiver(), check.receiverKey(),
                check.basis(), null, expiry, true, false, check.account(), false, null);
        var issued = paymentRefundService.beginBankPayout(id,r.getVersion(),initiator,BANK_SCREEN,limited);
        awaitAfter(r.getPayoutStartedAt());
        var paidAt = Instant.now();
        var zone = java.time.ZoneId.of("Asia/Ho_Chi_Minh");
        assertTrue(paidAt.isBefore(expiry));
        awaitAfter(paidAt);
        reportUncertain(r,initiator);
        var cutoff = r.getPayoutEvidence().cancellation().uncertainAt();
        assertTrue(paidAt.isBefore(cutoff));
        reloadPersistenceContext();
        var waiting = paymentRefundService.getManualDetails(id,BANK_SCREEN);
        assertTrue(waiting.isPayoutReconciliationRequired());
        assertNull(waiting.getRefundQrCodeUrl());
        assertNull(waiting.getTransferContent());
        assertEquals(Boolean.TRUE,waiting.getEarlierTransferOnly());
        var open = new ManualRefundFallbackOpenRequest();
        open.setReason("Đã kiểm tra sao kê đúng giao dịch cũ, mã và đích nhận");
        open.setRefundVersion(issued.getRefundVersion());
        assertThrows(AppException.class,()->paymentRefundService.openManualFallback(id,open,admin));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(4)).until(()->Instant.now().isAfter(expiry));
        open.setRefundVersion(waiting.getRefundVersion());
        paymentRefundService.openManualFallback(id,open,admin);
        var receipt = refundReceipt(admin);
        paymentRefundService.attachManualTransferProof(id,receipt.getId(),admin);
        var ready = paymentRefundService.getManualDetails(id,BANK_SCREEN);
        assertTrue(ready.isPayoutReconciliationRequired());
        assertNull(ready.getRefundQrCodeUrl());
        assertNull(ready.getTransferContent());
        assertNull(ready.getCancellationReceipt().deliveredTo());
        assertThrows(AppException.class,()->paymentRefundService.beginBankPayout(id,ready.getRefundVersion(),initiator,BANK_SCREEN));
        var completion = new ManualRefundCompleteRequest();
        completion.setRefundVersion(ready.getRefundVersion());
        completion.setRecipientId(issued.getRecipientId());
        completion.setRecipientVersion(issued.getRecipientVersion());
        completion.setProofAssetId(receipt.getId());
        completion.setFallbackReason(open.getReason());
        completion.setTransferredAt(LocalDateTime.now(zone));
        assertThrows(AppException.class,()->paymentRefundService.completeManualTransfer(id,completion,admin));
        completion.setTransferredAt(LocalDateTime.ofInstant(cutoff,zone));
        assertThrows(AppException.class,()->paymentRefundService.completeManualTransfer(id,completion,admin));
        assertEquals(0,postedRefunds(id));
        completion.setTransferredAt(LocalDateTime.ofInstant(paidAt,zone));
        paymentRefundService.completeManualTransfer(id,completion,admin);
        var done = paymentRefundRepository.findById(id).orElseThrow();
        assertEquals(done.getAmount(),done.getActualRefundAmount());
        assertFalse(done.isPayoutReconciliationRequired());
        assertEquals(initiator.getId(),done.getBankPayoutUserId());
        assertEquals(admin.getUsername(),done.getManualTransferredBy());
        assertEquals("CUSTOMER TEST",paymentRefundService.getManualDetails(id).getCancellationReceipt().deliveredTo());
        var late = outgoingFor(done);
        late.setProviderOccurredAtUtc(paidAt);
        assertNotNull(paymentRefundService.recordSePayOutgoing(id,late,done.getAmount(),issued.getTransferContent()));
        assertEquals(RefundCompletionMethod.MANUAL_FALLBACK,done.getCompletionMethod());
        assertEquals(receipt.getId(),done.getProofAsset().getId());
        assertEquals(1,paymentRefundRepository.findByReservationId(done.getReservation().getId()).size());
    }

    @Test
    void agreementAndDelegationHaveConsistentFlagsOnBothChannels() {
        var admin = userRepository.save(admin());
        for (boolean cash : new boolean[]{true,false}) {
            var r = cancelledAdvance(cash);
            var holder = cash ? "An" : "CUSTOMER TEST";
            var approved = paymentRefundService.verifyPayout(r.getId(),
                    depositCheck(r,PAYER,holder,"Thỏa thuận 21/12 mục 4","BANK_RECORD",false),admin);
            assertEquals(holder,approved.getCancellationReceipt().holder());
            assertFalse(approved.getCancellationReceipt().proxy());
            assertFalse(approved.isCollectedByProxy());
            if (!cash) assertFalse(paymentRefundService.getManualDetails(r.getId()).isCollectedByProxy());
            var other = cancelledAdvance(cash);
            var delegated = paymentRefundService.verifyPayout(other.getId(),
                    depositCheck(other,PAYER,holder,"Sổ ủy quyền 21/12 mục 6","BANK_RECORD",false),admin);
            assertEquals(PAYER,delegated.getCancellationReceipt().holder());
            assertTrue(delegated.getCancellationReceipt().proxy());
            assertTrue(delegated.isCollectedByProxy());
            if (!cash) assertTrue(paymentRefundService.getManualDetails(other.getId()).isCollectedByProxy());
        }
    }

    @Test
    void independentQrDepositsSnapshotThePreSubmittedAccountPerSource() {
        var type=roomType(2);
        room(type);
        var customer=customer();
        var booking=confirmedReservation(customer,type,1,1);
        long part=depositAmount(booking);
        var last=successfulPayment(booking,part,PaymentPurpose.FINAL_PAYMENT);
        var request=cancellation("Hai nguồn cùng đích gốc",true);
        var target=request.getRefundRecipient();
        var pending=reservationService.cancelReservation(booking.getId(),request,customer,null);
        assertEquals(ReservationStatus.CANCELLATION_PENDING,pending.getStatus());
        reservationService.approveCancellation(booking.getId(),request);
        reloadPersistenceContext();
        var rows=paymentRefundRepository.findByReservationId(booking.getId());
        assertEquals(2,rows.size());
        var a=rows.stream().filter(r->r.getPaymentTransaction().getId().equals(last.getId())).findFirst().orElseThrow();
        var b=rows.stream().filter(r->r!=a).findFirst().orElseThrow();
        assertEquals(part,a.getAmount());
        assertEquals(part,b.getAmount());
        String common=a.getRecipient().getId();
        assertEquals(common,b.getRecipient().getId());
        var manager=userRepository.save(admin());
        var evidence=depositCheck(a,"CUSTOMER TEST",null,null,"BANK_RECORD",false);
        paymentRefundService.verifyPayout(a.getId(),evidence,manager);
        assertThrows(AppException.class,()->paymentRefundService.verifyPayout(b.getId(),evidence,manager));
        assertNotEquals(common,a.getRecipient().getId());
        assertEquals(common,b.getRecipient().getId());
        assertNull(b.getPayoutEvidence());
        paymentRefundService.verifyPayout(b.getId(),depositCheck(b,PAYER,"CUSTOMER TEST",
                "Sổ ủy quyền 21/12 mục 5","BANK_RECORD",false),manager);
        assertNotEquals(a.getRecipient().getId(),b.getRecipient().getId());
        var before=paymentRefundService.getManualDetails(b.getId());
        target.setAccountNumber("000012349999");
        target.setAccountHolderName("NGUYEN THI BINH");
        refundRecipientService.submitForRefund(a.getId(),target,customer,null);
        reloadPersistenceContext();
        var changed=paymentRefundService.getManualDetails(a.getId());
        var original=paymentRefundService.getManualDetails(b.getId());
        assertTrue(changed.isVerificationRequired());
        assertEquals(target.getAccountNumber(),changed.getAccountNumber());
        assertThrows(AppException.class,()->paymentRefundService.beginBankPayout(a.getId(),changed.getRefundVersion(),manager,BANK_SCREEN));
        assertFalse(original.isVerificationRequired());
        assertEquals(before.getRecipientId(),original.getRecipientId());
        assertEquals(before.getRefundVersion(),original.getRefundVersion());
        assertEquals(before.getAccountNumber(),original.getAccountNumber());
        assertTrue(original.getCancellationReceipt().proxy());
        var issued=paymentRefundService.beginBankPayout(b.getId(),original.getRefundVersion(),manager,BANK_SCREEN);
        assertTrue(issued.getRefundQrCodeUrl().contains("acc="+before.getAccountNumber()));
        var payable=paymentRefundRepository.findById(b.getId()).orElseThrow();
        var event=outgoingFor(payable);
        assertNotNull(paymentRefundService.recordSePayOutgoing(b.getId(),event,part,issued.getTransferContent()));
        assertEquals(part,payable.disbursedAmount());
        assertEquals(0L,paymentRefundRepository.findById(a.getId()).orElseThrow().disbursedAmount());
        assertEquals(2,paymentRefundRepository.findByReservationId(booking.getId()).size());
    }


    private long postedRefunds(String id) {
        entityManager.flush();
        return ((Number) entityManager.createNativeQuery(
                "select count(*) from financial_journal_entries where refund_id = ?1")
                .setParameter(1,id).getSingleResult()).longValue();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false,true})
    void laterDebitBeforeDeskConfirmationKeepsCancellationUnderReview(boolean proofUploaded) {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var id = r.getId();
        var issued = verifiedBankBegin(id,admin);
        reportUncertain(r,admin);
        var stop = r.getPayoutEvidence().cancellation().uncertainAt();
        var open = new ManualRefundFallbackOpenRequest();
        open.setReason("Đang kiểm tra đúng lần chi trên sao kê");
        if (proofUploaded) {
            open.setRefundVersion(r.getVersion());
            paymentRefundService.openManualFallback(id,open,admin);
            paymentRefundService.attachManualTransferProof(id,refundReceipt(admin).getId(),admin);
        }
        var afterStop = stop.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).plusSeconds(1);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(() -> Instant.now().isAfter(afterStop));
        var debit = outgoingFor(r);
        debit.setProviderOccurredAtUtc(afterStop);
        assertTrue(debit.getProviderOccurredAtUtc().isAfter(stop));
        assertNull(paymentRefundService.recordSePayOutgoing(id,debit,r.getAmount(),issued.getTransferContent()));
        assertNull(r.getActualRefundAmount());
        assertNull(r.getCompletionProviderEvent());
        assertEquals(proofUploaded, r.getProofAsset() != null);
        assertEquals(0,postedRefunds(id));
        var details = paymentRefundService.getManualDetails(id,BANK_SCREEN);
        assertTrue(details.isPayoutReconciliationRequired());
        assertNull(details.getRefundQrCodeUrl());
        assertNull(details.getTransferContent());
        assertNull(details.getCancellationReceipt().deliveredTo());
        assertNull(details.getEarlierTransferOnly());
        open.setRefundVersion(r.getVersion());
        assertThrows(AppException.class, () -> paymentRefundService.openManualFallback(id,open,admin));
        assertThrows(AppException.class, () -> paymentRefundService.beginBankPayout(id,r.getVersion(),admin,BANK_SCREEN));
        assertThrows(AppException.class, () -> recovery.verifyNoPayout(r.getReservation().getId(),id,"Không tự xóa giao dịch","admin"));
        // Even another receipt dated before the stop cannot clear this conflict.
        var other = outgoingFor(r);
        other.setProviderOccurredAtUtc(stop.minusNanos(1));
        assertNull(paymentRefundService.recordSePayOutgoing(id,other,r.getAmount(),issued.getTransferContent()));
        assertEquals(0,postedRefunds(id));
    }

    @Test
    void alreadyReceivedDebitCanSettleAfterDeskReportsUnknown() {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var id = r.getId();
        var issued = verifiedBankBegin(id,admin);
        // Same persisted ordering as the provider's receipt transaction followed
        // by the desk report, before the worker can acquire the refund lock.
        var debit = outgoingFor(r);
        debit.setProviderOccurredAtUtc(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        entityManager.flush();
        assertTrue(paymentRefundService.getManualDetails(id).isBankDebitReported());
        awaitAfter(debit.getReceivedAtUtc());
        reportUncertain(r,admin);
        var locked = paymentRefundService.getManualDetails(id,BANK_SCREEN);
        assertTrue(locked.isPayoutReconciliationRequired());
        assertNull(locked.getRefundQrCodeUrl());
        assertNull(locked.getEarlierTransferOnly());
        assertEquals(0,postedRefunds(id));
        assertNotNull(paymentRefundService.recordSePayOutgoing(id,debit,r.getAmount(),issued.getTransferContent()));
        assertEquals(RefundCompletionMethod.SEPAY_WEBHOOK,r.getCompletionMethod());
        assertEquals(50_000L,r.disbursedAmount());
        assertEquals(1,postedRefunds(id));
    }

    @Test
    void earlierDebitArrivingDuringCancellationReviewPostsExactlyOnce() {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var id = r.getId();
        var issued = verifiedBankBegin(id,admin);
        var bankTime = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        // Test a provably earlier bank second separately from indistinguishable timestamps.
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(2))
                .until(()->Instant.now().getEpochSecond()>bankTime.getEpochSecond());
        reportUncertain(r,admin);
        var debit = outgoingFor(r);
        debit.setProviderOccurredAtUtc(bankTime);
        assertFalse(bankTime.isAfter(r.getPayoutEvidence().cancellation().uncertainAt()));
        assertNotNull(paymentRefundService.recordSePayOutgoing(id,debit,r.getAmount(),issued.getTransferContent()));
        assertNotNull(paymentRefundService.recordSePayOutgoing(id,debit,r.getAmount(),issued.getTransferContent()));
        assertFalse(r.isPayoutReconciliationRequired());
        assertEquals(50_000L,r.getPaymentTransaction().getAmount());
        assertEquals(50_000L,r.disbursedAmount());
        assertEquals(RefundCompletionMethod.SEPAY_WEBHOOK,r.getCompletionMethod());
        assertEquals(issued.getAccountHolderName(),paymentRefundService.getManualDetails(id).getCancellationReceipt().deliveredTo());
        assertEquals(1,postedRefunds(id));
    }

    @Test
    void conflictingDebitIsNotAnUncertainReportAndCannotBeOverridden() {
        var r=cancelledAdvance(false);
        var admin=userRepository.save(admin());
        var id=r.getId();
        var issued=verifiedBankBegin(id,admin);
        reportUncertain(r,admin);
        var open=new ManualRefundFallbackOpenRequest();
        open.setReason("Kiểm tra biên lai chưa có xác nhận tự động");
        open.setRefundVersion(r.getVersion());
        paymentRefundService.openManualFallback(id,open,admin);
        var receipt=refundReceipt(admin);
        var originalTime=LocalDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
        paymentRefundService.attachManualTransferProof(id,receipt.getId(),admin);
        var debit=outgoingFor(r);
        assertNull(paymentRefundService.recordSePayOutgoing(id,debit,r.getAmount(),"HOAN "+r.getRefundCode()+" TK0000"));
        var waiting=paymentRefundService.getManualDetails(id,BANK_SCREEN);
        assertNull(waiting.getEarlierTransferOnly());
        assertNull(waiting.getRefundQrCodeUrl());
        assertTrue(waiting.isPayoutReconciliationRequired());
        var completion=new ManualRefundCompleteRequest();
        completion.setRefundVersion(waiting.getRefundVersion());
        completion.setRecipientId(issued.getRecipientId());
        completion.setRecipientVersion(issued.getRecipientVersion());
        completion.setProofAssetId(receipt.getId());
        completion.setFallbackReason(open.getReason());
        completion.setTransferredAt(originalTime);
        assertThrows(AppException.class,()->paymentRefundService.completeManualTransfer(id,completion,admin));
        assertThrows(AppException.class,()->paymentRefundService.checkProofUploadAllowed(id,receipt.getId(),"Thay ảnh",admin));
        assertNull(r.getActualRefundAmount());
        assertNull(waiting.getCancellationReceipt().deliveredTo());
    }


    @Test
    void uncertainReceiptNeverUnlocksTheQrOrHidesAConflictingDebit() {
        var r=cancelledAdvance(false);
        var manager=userRepository.save(admin());
        var id=r.getId();
        var first=verifiedBankBegin(id,manager);
        var paidAt = Instant.now();
        awaitAfter(paidAt);
        reportUncertain(r,manager);
        var waiting=paymentRefundService.getManualDetails(id,BANK_SCREEN);
        assertFalse(waiting.isCanRequestRecipientCorrection());
        assertEquals(Boolean.TRUE,waiting.getEarlierTransferOnly());
        var open=new ManualRefundFallbackOpenRequest();
        open.setReason("Đã xác minh giao dịch cũ qua ngân hàng");
        open.setRefundVersion(waiting.getRefundVersion());
        paymentRefundService.openManualFallback(id,open,manager);
        var proof=refundReceipt(manager);
        var ready=paymentRefundService.attachManualTransferProof(id,proof.getId(),manager);
        var completion=new ManualRefundCompleteRequest();
        completion.setRecipientId(first.getRecipientId());
        completion.setRecipientVersion(first.getRecipientVersion());
        completion.setRefundVersion(ready.getRefundVersion());
        completion.setProofAssetId(proof.getId());
        completion.setFallbackReason(open.getReason());
        completion.setTransferredAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")));
        assertThrows(AppException.class,()->paymentRefundService.completeManualTransfer(id,completion,manager));
        completion.setTransferredAt(LocalDateTime.ofInstant(paidAt,java.time.ZoneId.of("Asia/Ho_Chi_Minh")));
        paymentRefundService.completeManualTransfer(id,completion,manager);
        var unrelated=outgoingFor(r);
        unrelated.setProviderOccurredAtUtc(r.getPayoutStartedAt().minusSeconds(60));
        assertNull(paymentRefundService.recordSePayOutgoing(id,unrelated,r.getAmount(),first.getTransferContent()));
        assertNull(r.getCompletionProviderEvent());
        var secondDebit = r.getManualTransferredAtUtc().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).plusSeconds(1);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(()->Instant.now().isAfter(secondDebit));
        unrelated.setProviderOccurredAtUtc(secondDebit);
        assertNull(paymentRefundService.recordSePayOutgoing(id,unrelated,r.getAmount(),first.getTransferContent()));
        assertNull(r.getCompletionProviderEvent());
        assertEquals(RefundCompletionMethod.MANUAL_FALLBACK,r.getCompletionMethod());
        assertEquals(proof.getId(),r.getProofAsset().getId());
        assertEquals(r.getAmount(),r.disbursedAmount());
    }

    private com.hotel.backend.dto.request.VerifyPayoutRequest withReceiverRole(
            com.hotel.backend.dto.request.VerifyPayoutRequest v, String role) {
        return new com.hotel.backend.dto.request.VerifyPayoutRequest(v.version(),v.paymentId(),v.amount(),v.channel(),
                v.payerKey(),v.payer(),v.receiver(),role,v.basis(),v.mandate(),v.expires(),v.verified(),
                v.revoke(),v.account(),v.verifiedUnpaid(),v.reason());
    }

    @Test
    void anOldTabCannotAutomaticallyAssignARightAfterChangingTheDestination() throws Exception {
        var r = cancelledAdvance(false);
        var manager = userRepository.save(admin());
        var id = r.getId();
        var name = paymentRefundService.getManualDetails(id).getAccountHolderName();
        var doc = "Thỏa thuận 21/12 mục 6";
        paymentRefundService.verifyPayout(id,depositCheck(r,PAYER,name,doc,"BANK_RECORD",false),manager);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        com.fasterxml.jackson.databind.node.ObjectNode legacy = mapper.valueToTree(r.getPayoutEvidence());
        ((com.fasterxml.jackson.databind.node.ObjectNode)legacy.get("cancellation")).remove("transferredRight");
        r.setPayoutEvidence(mapper.treeToValue(legacy,com.hotel.backend.entity.PayoutEvidence.class));
        paymentRefundRepository.saveAndFlush(r);
        var target = depositCheck(r,PAYER,name,doc,"BANK_RECORD",false).account();
        target.setAccountNumber("000000007634");
        refundRecipientService.submitForRefund(id,target,manager,null);
        entityManager.flush(); // persist the recipient revision before capturing the stale form
        var pending = paymentRefundService.getManualDetails(id);
        assertTrue(pending.isVerificationRequired());
        assertTrue(r.getPayoutEvidence().cancellation().destinationChanged());
        // 46206eae could prepare this exact HOLDER request without any role selection.
        var stale = depositCheck(r,PAYER,name,doc,"BANK_RECORD",false);
        assertEquals("HOLDER",stale.receiverKey());
        assertEquals(r.getVersion(),stale.version());
        var denied = assertThrows(AppException.class, () -> paymentRefundService.beginBankPayout(id,r.getVersion(),manager,BANK_SCREEN,stale));
        assertTrue(denied.getMessage().contains("thỏa thuận"),denied::getMessage);
        assertNull(r.getPayoutStartedAt());
        assertEquals(0,postedRefunds(id));
        var allowed = paymentRefundService.beginBankPayout(id,r.getVersion(),manager,BANK_SCREEN,
                withReceiverRole(stale,"CONFIRM_HOLDER"));
        assertEquals(name,allowed.getCancellationReceipt().holder());
        assertEquals(target.getAccountNumber(),allowed.getAccountNumber());
        assertNotNull(allowed.getRefundQrCodeUrl());
        assertEquals(0,postedRefunds(id));
    }

    @Test
    void alreadyStartedLegacyQrCannotBeReassignedOrConfirmedByADebitAlone() throws Exception {
        var r = cancelledAdvance(false);
        var id = r.getId();
        var manager = userRepository.save(admin());
        var doc = "Thỏa thuận 21/12 mục 9";
        var issued = paymentRefundService.beginBankPayout(id,r.getVersion(),manager,BANK_SCREEN,
                depositCheck(r,PAYER,"CUSTOMER TEST",doc,"BANK_RECORD",false));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        com.fasterxml.jackson.databind.node.ObjectNode legacy = mapper.valueToTree(r.getPayoutEvidence());
        ((com.fasterxml.jackson.databind.node.ObjectNode)legacy.get("cancellation")).remove("transferredRight");
        r.setPayoutEvidence(mapper.treeToValue(legacy,com.hotel.backend.entity.PayoutEvidence.class));
        paymentRefundRepository.saveAndFlush(r);
        var pending = paymentRefundService.getManualDetails(id,BANK_SCREEN);
        assertTrue(pending.isPayoutReconciliationRequired());
        assertNull(pending.getRefundQrCodeUrl());
        assertNull(pending.getTransferContent());
        assertNull(pending.getCancellationReceipt().holder());
        assertThrows(AppException.class, () -> paymentRefundService.verifyPayout(id,
                depositCheck(r,PAYER,"CUSTOMER TEST",doc,"BANK_RECORD",true),manager));
        assertNull(paymentRefundService.recordSePayOutgoing(id,outgoingFor(r),r.getAmount(),issued.getTransferContent()));
        assertTrue(r.isPayoutReconciliationRequired());
        assertEquals(0,postedRefunds(id));
        assertNull(paymentRefundService.getManualDetails(id).getCancellationReceipt().deliveredTo());
    }

    @Test
    void legacyCashAgreementRequiresStoppingTheClaimBeforeClarification() throws Exception {
        var r = heldCancellation();
        var id = r.getId();
        var drawer = r.getCashClaimShiftId();
        var owner = r.getCashClaimUserId();
        var staff = userRepository.findById(owner).orElseThrow();
        var admin = userRepository.save(admin());
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        com.fasterxml.jackson.databind.node.ObjectNode legacy = mapper.valueToTree(r.getPayoutEvidence());
        var doc = "Thỏa thuận 21/12 mục 8";
        legacy.put("receiver","Cường").put("receiverKey","proxy-old").put("mandate",doc);
        ((com.fasterxml.jackson.databind.node.ObjectNode)legacy.get("cancellation")).put("holder","Cường").remove("transferredRight");
        r.setPayoutEvidence(mapper.treeToValue(legacy,com.hotel.backend.entity.PayoutEvidence.class));
        paymentRefundRepository.saveAndFlush(r);
        var prior = paymentRefundService.cashStatus(id,BANK_SCREEN,admin);
        assertTrue(prior.isVerificationRequired());
        assertFalse(prior.isMayHandOver());
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> paymentRefundService.verifyPayout(id,
                withReceiverRole(depositCheck(r,PAYER,"Cường",doc,"DEPOSIT_REGISTER",true),"CONFIRM_HOLDER"),staff));
        assertThrows(AppException.class, () -> paymentRefundService.verifyPayout(id,
                withReceiverRole(depositCheck(r,PAYER,"Cường",doc,"DEPOSIT_REGISTER",false),"CONFIRM_HOLDER"),admin));
        assertThrows(AppException.class, () -> paymentRefundService.verifyPayout(id,
                withReceiverRole(depositCheck(r,PAYER,"An",doc,"DEPOSIT_REGISTER",true),"CONFIRM_HOLDER"),admin));
        var verified = paymentRefundService.verifyPayout(id,withReceiverRole(depositCheck(r,PAYER,"Cường",doc,"DEPOSIT_REGISTER",true),"CONFIRM_HOLDER"),admin);
        assertEquals("Cường",verified.getCancellationReceipt().holder());
        assertEquals(owner,r.getCashClaimUserId());
        assertEquals(drawer,r.getCashClaimShiftId());
        assertNull(r.getCashScreenHash());
        assertEquals(0,postedRefunds(id));
        assertEquals(500000L,paymentRefundService.cashStatus(id,BANK_SCREEN,staff).getAvailableCash());
    }

    @Autowired com.hotel.backend.service.SePayService bankService;
    @Autowired com.hotel.backend.service.FinancialJournalService journal;
    @Autowired FinancialJournalEntryRepository entries;

    private static void awaitAfter(Instant instant) {
        org.awaitility.Awaitility.await().pollInterval(java.time.Duration.ofMillis(2))
                .atMost(java.time.Duration.ofSeconds(2)).until(() -> Instant.now().isAfter(instant));
    }

    private PaymentProviderEvent observedConflict(PaymentRefund r, User manager) {
        var issued = verifiedBankBegin(r.getId(),manager);
        reportUncertain(r,manager);
        var cutoff = r.getPayoutEvidence().cancellation().uncertainAt();
        assertNotNull(cutoff);
        awaitAfter(cutoff);
        var debit = outgoingFor(r);
        assertTrue(debit.getProviderOccurredAtUtc().isAfter(cutoff));
        debit.setRefundAttempt(r.getRefundCode()+" TK"+r.getRecipientQrVersion());
        debit.setMerchantAccountId(bankService.configuredMerchantAccountId());
        assertNull(paymentRefundService.recordSePayOutgoing(r.getId(),debit,r.getAmount(),issued.getTransferContent()));
        debit.setStatus(PaymentProviderEventStatus.REVIEW_REQUIRED);
        paymentProviderEventRepository.saveAndFlush(debit);
        journal.postUnmatchedProviderMovement(debit);
        return debit;
    }

    @Test
    void incompleteNoticeNeverDoublesCashOrReleasesAnotherDebit() {
        var r = cancelledAdvance(false);
        var manager = userRepository.save(admin());
        var debit = observedConflict(r, manager);
        var stale = conclusion(r, debit, ReviewBankDebitRequest.Finding.NOT_DEBITED, traceNumber());
        var other = outgoingFor(r);
        other.setStatus(PaymentProviderEventStatus.REVIEW_REQUIRED);
        other.setLastError(com.hotel.backend.constant.SePayEvidence.INVALID_WEBHOOK);
        other.setMerchantAccountId(debit.getMerchantAccountId());
        other.setRefundAttempt(debit.getRefundAttempt());
        other.setProviderTxnId(null);
        other.setProviderEventId("missing-" + suffix());
        other.setCompactPayloadHash("b".repeat(64));
        paymentProviderEventRepository.saveAndFlush(other);
        var view = paymentRefundService.getManualDetails(r.getId()).getDebitReview();
        assertEquals(2, view.debits().size());
        assertEquals(r.getAmount().longValue(), view.unallocated());
        assertTrue(view.debits().stream().anyMatch(d -> d.awaitingEvidence() && !d.supportingNotice()));
        assertThrows(AppException.class, () -> paymentRefundService.reviewDebit(r.getId(), stale, manager));
        var latest = conclusion(r, debit, ReviewBankDebitRequest.Finding.NOT_DEBITED, traceNumber());
        assertThrows(AppException.class, () -> paymentRefundService.reviewDebit(r.getId(), latest, manager));
        assertTrue(paymentProviderEventRepository.blocksPayout(r));
        assertEquals(0, postedRefunds(r.getId()));
    }

    @Test
    void cancellationDebitCannotDisappearFromReviewByIgnoringIt() {
        var r = cancelledAdvance(false);
        var manager = userRepository.save(admin());
        var debit = observedConflict(r,manager);
        var request = new SePayEventIgnoreRequest();
        request.setEventVersion(debit.getVersion());
        request.setReason("Đã kiểm tra thủ công");
        assertThrows(AppException.class, () -> bankService.ignoreReviewEvent(debit.getId(),request,manager));
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED,debit.getStatus());
        assertThrows(AppException.class, () -> bankService.ignoreReviewEvent(debit.getId(),request,userRepository.save(staff())));
        assertEquals(0,postedRefunds(r.getId()));
    }

    @Test
    void previouslyIgnoredDebitWithAnOpenPostingStillBlocksUnpaid() {
        var r = cancelledAdvance(false);
        var debit = observedConflict(r,userRepository.save(admin()));
        debit.setStatus(PaymentProviderEventStatus.IGNORED);
        paymentProviderEventRepository.saveAndFlush(debit);
        assertThrows(AppException.class, () -> recovery.verifyNoPayout(r.getReservation().getId(),r.getId(),
                "Không được bỏ qua khoản treo","admin"));
        assertNull(r.getNoPayoutVerifiedAt());
    }

    @Autowired BusinessDayCloseRepository reviewedDays;
    @Autowired com.hotel.backend.service.BusinessDayLockService dateLock;
    @Autowired FinancialJournalLineRepository reviewedLines;
    @Autowired CashierShiftRepository reviewedDrawers;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper reviewedJson;

    @Test
    void originalBankDayCanCloseOnlyAfterTheObservationIsAllocatedAndStaysClosed() {
        var admin = userRepository.save(admin());
        var r = cancelledAdvance(false);
        var businessDays = new com.hotel.backend.service.BusinessDayCloseService(reviewedDays,dateLock,entries,
                reviewedLines,reviewedDrawers,paymentProviderEventRepository,paymentTransactionRepository,
                paymentRefundRepository,reservationInvoiceRepository,audit,reviewedJson,"2020-01-01");
        var debit = outgoingFor(r);
        var prior = Instant.now().minusSeconds(86400);
        debit.setProviderOccurredAtUtc(prior);
        debit.setStatus(PaymentProviderEventStatus.IGNORED);
        var day = journal.postUnmatchedProviderMovement(debit).getBusinessDate();
        var open = businessDays.preview(day,admin);
        assertFalse(open.closeAllowed());
        assertTrue(open.blockers().contains("PENDING_CANCELLATION_MOVEMENTS:1"));
        assertEquals(0,open.refundCompletedAmount().signum());
        assertEquals(50000L,open.unreconciledFundsBalance().abs().longValueExact());
        var request = new com.hotel.backend.dto.request.CloseBusinessDayRequest("Test original bank date");
        assertThrows(AppException.class,()->businessDays.close(day,request,admin));
        debit.setStatus(PaymentProviderEventStatus.PROCESSED);
        r.setCompletionProviderEvent(debit);
        r.setStatus(RefundStatus.SUCCEEDED);
        r.setActualRefundAmount(r.getAmount());
        r.setCompletedAtUtc(Instant.now());
        var entry = journal.postRefund(r);
        assertEquals(day,entry.getBusinessDate());
        assertTrue(entry.getPostedAtUtc().isAfter(prior));
        var done = businessDays.preview(day,admin);
        assertTrue(done.closeAllowed(),done.blockers().toString());
        assertEquals(50000L,done.refundCompletedAmount().longValueExact());
        assertEquals(0,done.unreconciledFundsBalance().signum());
        var closed = businessDays.close(day,request,admin);
        assertTrue(closed.closed());
        var another = outgoingFor(r);
        another.setProviderOccurredAtUtc(prior);
        var late = journal.postUnmatchedProviderMovement(another);
        assertTrue(late.isLatePosting());
        assertEquals(day,late.getOriginalBusinessDate());
        assertNotEquals(day,late.getBusinessDate());
        var immutable = businessDays.preview(day,admin);
        assertEquals(closed.totalCredit(),immutable.totalCredit());
        assertEquals(closed.journalEntryCount(),immutable.journalEntryCount());
        assertEquals(0,immutable.unreconciledFundsBalance().signum());
    }

    @Test
    void existingDeskReceiptIsLinkedButItsPaymentIsNotPostedTwice() {
        var r = cancelledAdvance(false);
        var id = r.getId();
        var admin = userRepository.save(admin());
        var issued = verifiedBankBegin(id,admin);
        var paidAt = Instant.now();
        awaitAfter(paidAt);
        reportUncertain(r,admin);
        var open = new ManualRefundFallbackOpenRequest();
        open.setReason("Đã có chứng từ của lần chuyển đúng người");
        open.setRefundVersion(r.getVersion());
        paymentRefundService.openManualFallback(id,open,admin);
        var receipt = refundReceipt(admin);
        paymentRefundService.attachManualTransferProof(id,receipt.getId(),admin);
        var done = new ManualRefundCompleteRequest();
        done.setRefundVersion(r.getVersion());
        done.setRecipientId(issued.getRecipientId());
        done.setRecipientVersion(issued.getRecipientVersion());
        done.setProofAssetId(receipt.getId());
        done.setFallbackReason(open.getReason());
        done.setTransferredAt(LocalDateTime.ofInstant(paidAt,java.time.ZoneId.of("Asia/Ho_Chi_Minh")));
        paymentRefundService.completeManualTransfer(id,done,admin);
        assertEquals(1,postedRefunds(id));
        var reported = outgoingFor(r);
        reported.setProviderOccurredAtUtc(paidAt);
        reported.setRefundAttempt(r.getRefundCode()+" TK"+r.getRecipientQrVersion());
        reported.setMerchantAccountId(bankService.configuredMerchantAccountId());
        reported.setStatus(PaymentProviderEventStatus.REVIEW_REQUIRED);
        paymentProviderEventRepository.saveAndFlush(reported);
        journal.postUnmatchedProviderMovement(reported);
        paymentRefundService.reviewDebit(id,conclusion(r,reported,ReviewBankDebitRequest.Finding.BANK_DELAY,traceNumber()),admin);
        assertEquals(1,postedRefunds(id));
        assertEquals(RefundCompletionMethod.MANUAL_FALLBACK,r.getCompletionMethod());
        assertEquals(receipt.getId(),r.getProofAsset().getId());
        assertEquals(reported.getId(),r.getCompletionProviderEvent().getId());
        assertEquals(0,paymentRefundService.getManualDetails(id).getDebitReview().pendingAmount());
        assertNotNull(entries.findBySourceTypeAndSourceIdAndPostingKind(FinancialSourceType.PAYMENT_PROVIDER_EVENT,
                reported.getId(),FinancialPostingKind.REVERSAL).orElseThrow().getReversalOfEntry());
    }

    @Test
    void observedCancellationDebitClearsOnItsOriginalOpenBusinessDay() {
        var r = cancelledAdvance(false);
        var debit = outgoingFor(r);
        debit.setProviderOccurredAtUtc(Instant.now().minusSeconds(86400));
        var original = journal.postUnmatchedProviderMovement(debit);
        r.setCompletionProviderEvent(debit);
        r.setStatus(RefundStatus.SUCCEEDED);
        r.setActualRefundAmount(r.getAmount());
        r.setCompletedAtUtc(Instant.now());
        r.setCompletionMethod(RefundCompletionMethod.SEPAY_WEBHOOK);
        var classified = journal.postRefund(r);
        assertEquals(FinancialPostingKind.REFUND_ALLOCATED,classified.getPostingKind());
        assertEquals(original.getBusinessDate(),classified.getBusinessDate());
        assertTrue(classified.getPostedAtUtc().isAfter(debit.getProviderOccurredAtUtc()));
    }

    private ReviewBankDebitRequest conclusion(PaymentRefund r, PaymentProviderEvent e,
            ReviewBankDebitRequest.Finding result, String ref) {
        var dest = r.getRecipient();
        var status = paymentRefundService.getManualDetails(r.getId()).getDebitReview();
        return new ReviewBankDebitRequest(r.getVersion(),e.getId(),e.getVersion(),r.getRecipientQrVersion(),
                dest.getId(),dest.getVersion(),status.snapshot(),result,ref,switch(result) {
            case BANK_DELAY -> ReviewBankDebitRequest.Confirmation.ORIGINAL_PAYMENT_AND_DESTINATION;
            case NOT_DEBITED -> ReviewBankDebitRequest.Confirmation.REJECTED_NO_LATE_DEBIT;
            case RETURNED -> ReviewBankDebitRequest.Confirmation.RETURN_FINAL_NO_LATE_DEBIT;
            case WRONG_DESTINATION -> ReviewBankDebitRequest.Confirmation.VERIFIED_MISDIRECTED;
            case PENDING -> null;
        });
    }

    private String traceNumber() {
        return traceNumber(suffix());
    }

    private static String traceNumber(String suffix) {
        // A ten-character UUID fragment can be all letters or all digits.
        return "BANK-1-" + suffix.substring(0, 5) + "-" + suffix.substring(5);
    }

    private static List<String> validDebitTraces() {
        return List.of(traceNumber("0123456789"), traceNumber("abcdefabcd"),
                traceNumber("01ab45cd89"), "BANK-012345678");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("validDebitTraces")
    void generatedTracesAndNineConsecutiveDigitsAreAccepted(String reference) {
        var refund = cancelledAdvance(false);
        var manager = userRepository.save(admin());
        var debit = observedConflict(refund, manager);
        var request = conclusion(refund, debit, ReviewBankDebitRequest.Finding.NOT_DEBITED, reference);

        paymentRefundService.reviewDebit(refund.getId(), request, manager);

        assertEquals(RefundStatus.FAILED, refund.getStatus());
        assertEquals(PaymentProviderEventStatus.PROCESSED, debit.getStatus());
        assertEquals(0, postedRefunds(refund.getId()));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"BANK-0123456789", "BANK-abcdefabcd"})
    void invalidRawTraceLeavesDebitPending(String reference) {
        var refund = cancelledAdvance(false);
        var manager = userRepository.save(admin());
        var debit = observedConflict(refund, manager);
        var request = conclusion(refund, debit, ReviewBankDebitRequest.Finding.NOT_DEBITED, reference);

        var error = assertThrows(AppException.class,
                () -> paymentRefundService.reviewDebit(refund.getId(), request, manager));

        assertEquals(ErrorCode.INVALID_REQUEST, error.getErrorCode());
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, debit.getStatus());
        assertTrue(paymentRefundService.getManualDetails(refund.getId()).getDebitReview().history().isEmpty());
        assertEquals(0, postedRefunds(refund.getId()));
    }

    @Test
    void cancellationDebitEvidenceAndRoleAreRequiredEvenWithTheRightAmount() {
        var r = cancelledAdvance(false);
        var manager = userRepository.save(admin());
        var e = observedConflict(r,manager);
        var pay = ReviewBankDebitRequest.Finding.BANK_DELAY;
        var req = conclusion(r,e,pay,traceNumber());
        var bad = conclusion(r,e,pay,"Đã gửi tra soát");
        var staff = userRepository.save(staff());
        assertThrows(AccessDeniedException.class,()->paymentRefundService.reviewDebit(r.getId(),req,staff));
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(r.getId(),bad,manager));
        var pending = conclusion(r,e,ReviewBankDebitRequest.Finding.PENDING,"Chờ ngân hàng tra soát");
        paymentRefundService.reviewDebit(r.getId(),pending,manager);
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(r.getId(),req,manager));
        assertEquals(0,postedRefunds(r.getId()));
        assertThrows(AppException.class,()->paymentRefundService.beginBankPayout(r.getId(),r.getVersion(),manager,BANK_SCREEN));
        var finalCommand = conclusion(r,e,pay,traceNumber());
        var response = paymentRefundService.reviewDebit(r.getId(),finalCommand,manager);
        assertEquals(RefundStatus.SUCCEEDED,r.getStatus());
        assertEquals(50000L,r.disbursedAmount());
        assertEquals(e.getId(),r.getCompletionProviderEvent().getId());
        assertEquals(e.getProviderOccurredAtUtc(),r.getManualTransferredAtUtc());
        assertEquals(r.getPayoutEvidence().receiver(),response.getCancellationReceipt().deliveredTo());
        assertEquals(1,postedRefunds(r.getId()));
        assertEquals(2,paymentRefundService.getManualDetails(r.getId()).getDebitReview().history().size());
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(r.getId(),finalCommand,manager));
    }

    @Test
    void wrongDestinationAndStaleRevisionNeverSettleACancellation() {
        var r = cancelledAdvance(false);
        var manager = userRepository.save(admin());
        var e = observedConflict(r,manager);
        var wrong = conclusion(r,e,ReviewBankDebitRequest.Finding.WRONG_DESTINATION,traceNumber());
        paymentRefundService.reviewDebit(r.getId(),wrong,manager);
        var paid = conclusion(r,e,ReviewBankDebitRequest.Finding.BANK_DELAY,traceNumber());
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(r.getId(),paid,manager));
        assertThrows(AppException.class,()->recovery.resumeVerifiedPayout(r.getReservation().getId(),r.getId(),"Chưa đủ căn cứ"));
        var view = paymentRefundService.getManualDetails(r.getId()).getDebitReview();
        assertTrue(view.wrongDestination());
        assertTrue(view.debits().get(0).wrongDestination());
        assertNull(r.getActualRefundAmount());
        assertEquals(0,postedRefunds(r.getId()));
    }

    @Test
    void independentConfirmationMustBelongToOneSourceAndOneBankDebit() {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var e = observedConflict(r,admin);
        var pay = ReviewBankDebitRequest.Finding.BANK_DELAY;
        var first = conclusion(r,e,pay,traceNumber());
        var incomplete = new ReviewBankDebitRequest(first.version(),first.eventId(),first.eventVersion(),
                first.revision(),first.recipientId(),first.recipientVersion(),first.snapshot(),pay,first.evidence(),null);
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(r.getId(),incomplete,admin));
        var other = cancelledAdvance(false);
        var second = observedConflict(other,admin);
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(other.getId(),first,admin));
        var extra = outgoingFor(r);
        extra.setRefundAttempt(e.getRefundAttempt());
        extra.setMerchantAccountId(e.getMerchantAccountId());
        extra.setStatus(PaymentProviderEventStatus.REVIEW_REQUIRED);
        paymentProviderEventRepository.saveAndFlush(extra);
        journal.postUnmatchedProviderMovement(extra);
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(r.getId(),first,admin));
        paymentRefundService.reviewDebit(r.getId(),conclusion(r,e,pay,first.evidence()),admin);
        var remaining = paymentRefundService.getManualDetails(r.getId()).getDebitReview();
        assertEquals(0,remaining.pendingAmount());
        assertFalse(remaining.debits().get(0).wrongDestination());
        assertEquals(50000L,remaining.unallocated());
        assertEquals(extra.getId(),remaining.debits().get(0).id());
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(r.getId(),conclusion(r,extra,pay,traceNumber()),admin));
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(other.getId(),conclusion(other,second,pay,first.evidence()),admin));
        assertEquals(1,postedRefunds(r.getId()));
        assertEquals(0,postedRefunds(other.getId()));
    }

    @Test
    void aDifferentSignedAttemptCannotBeApprovedAsCurrentEvenAfterAReport() {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var e = observedConflict(r,admin);
        e.setRefundAttempt(r.getRefundCode()+" TK"+(r.getRecipientQrVersion()+1));
        paymentProviderEventRepository.saveAndFlush(e);
        var req = conclusion(r,e,ReviewBankDebitRequest.Finding.BANK_DELAY,traceNumber());
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(r.getId(),req,admin));
        assertFalse(paymentRefundService.getManualDetails(r.getId()).getDebitReview().debits().get(0).eligible());
        assertNull(r.getActualRefundAmount());
    }

    @Test
    void reviewedDebtCannotBeCancelledOrRetriedOutsideItsTicket() {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var e = observedConflict(r,admin);
        paymentRefundService.reviewDebit(r.getId(),conclusion(r,e,ReviewBankDebitRequest.Finding.NOT_DEBITED,traceNumber()),admin);
        var cancel = new com.hotel.backend.dto.request.CancelRefundRequest();
        cancel.setReason("Chưa rõ lệnh cũ");
        var clerk = userRepository.save(staff());
        assertThrows(AppException.class,()->paymentRefundService.cancel(r.getId(),cancel,clerk));
        assertEquals(RefundStatus.FAILED,r.getStatus());
        r.setStatus(RefundStatus.CANCELLED); // Historical locally cancelled copy.
        assertThrows(AppException.class,()->paymentRefundService.retry(r.getId()));
    }

    @Test
    void sameTickCancellationReportKeepsTheReceiptOnlyStateAfterReload() {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var id = r.getId();
        verifiedBankBegin(id,admin);
        var started = r.getPayoutStartedAt();
        assertEquals(0,started.getNano() % 1_000);
        assertEquals(0,r.getPayoutEvidence().verifiedAt().getNano() % 1_000);
        reportUncertain(r,admin);
        // Simulate an immediate report within the same clock tick as the start.
        r.setPayoutEvidence(r.getPayoutEvidence().withUncertainReport(started));
        paymentRefundRepository.saveAndFlush(r);
        assertEquals(Boolean.TRUE,paymentRefundService.getManualDetails(id,BANK_SCREEN).getEarlierTransferOnly());
        reloadPersistenceContext();
        assertEquals(started,paymentRefundRepository.findById(id).orElseThrow().getPayoutStartedAt());
        var waiting = paymentRefundService.getManualDetails(id,BANK_SCREEN);
        assertEquals(Boolean.TRUE,waiting.getEarlierTransferOnly());
        assertTrue(waiting.isPayoutReconciliationRequired());
        assertNull(waiting.getRefundQrCodeUrl());
        assertEquals(0,postedRefunds(id));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void reloadedDebitCannotGainPriorityByRoundingDown(boolean wholeSecond) {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var id = r.getId();
        var issued = verifiedBankBegin(id,admin);
        awaitAfter(r.getPayoutStartedAt().plusMillis(2));
        reportUncertain(r,admin);
        // A JSON cutoff keeps the 100 ns that a database timestamp drops.
        var cutoff = r.getPayoutEvidence().cancellation().uncertainAt()
                .truncatedTo(java.time.temporal.ChronoUnit.MICROS).plusNanos(100);
        r.setPayoutEvidence(r.getPayoutEvidence().withUncertainReport(cutoff));
        var debit = outgoingFor(r);
        debit.setRefundAttempt(r.getRefundCode()+" TK"+r.getRecipientQrVersion());
        debit.setMerchantAccountId(bankService.configuredMerchantAccountId());
        debit.setProviderOccurredAtUtc(wholeSecond ? cutoff.truncatedTo(java.time.temporal.ChronoUnit.SECONDS) : cutoff);
        debit.setReceivedAtUtc(cutoff);
        reloadPersistenceContext();
        r = paymentRefundRepository.findById(id).orElseThrow();
        debit = paymentProviderEventRepository.findById(debit.getId()).orElseThrow();
        assertEquals(cutoff,r.getPayoutEvidence().cancellation().uncertainAt());
        assertTrue(debit.getReceivedAtUtc().isBefore(cutoff));
        assertNull(paymentRefundService.recordSePayOutgoing(id,debit,r.getAmount(),issued.getTransferContent()));
        assertTrue(r.isPayoutReconciliationRequired());
        assertNull(r.getActualRefundAmount());
        assertEquals(0,postedRefunds(id));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {-1, 0, 1})
    void onlyDebitStrictlyBeforeTheUncertainReportCanSettle(int offsetMillis) {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var id = r.getId();
        var issued = verifiedBankBegin(id,admin);
        awaitAfter(r.getPayoutStartedAt().plusMillis(1));
        reportUncertain(r,admin);
        reloadPersistenceContext();
        r = paymentRefundRepository.findById(id).orElseThrow();
        var cutoff = r.getPayoutEvidence().cancellation().uncertainAt();
        var occurred = cutoff.plusMillis(offsetMillis);
        // A timestamp with zero fractional digits is a separate, ambiguous case.
        if (offsetMillis < 0 && occurred.getNano() == 0) occurred = occurred.plusNanos(1_000);
        awaitAfter(occurred);
        var debit = outgoingFor(r);
        debit.setRefundAttempt(r.getRefundCode()+" TK"+r.getRecipientQrVersion());
        debit.setMerchantAccountId(bankService.configuredMerchantAccountId());
        debit.setProviderOccurredAtUtc(occurred);
        paymentProviderEventRepository.saveAndFlush(debit);
        var result = paymentRefundService.recordSePayOutgoing(id,debit,r.getAmount(),issued.getTransferContent());
        if (offsetMillis < 0) {
            assertNotNull(result);
            assertEquals(50_000L,r.getActualRefundAmount());
            assertEquals(1,postedRefunds(id));
        } else {
            assertNull(result);
            assertTrue(r.isPayoutReconciliationRequired());
            assertNull(r.getActualRefundAmount());
            assertEquals(0,postedRefunds(id));
        }
    }

    @Test
    void ambiguousReportedSecondIsNotProofOfAnEarlierTransfer() {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var issued = verifiedBankBegin(r.getId(),admin);
        reportUncertain(r,admin);
        var at = r.getPayoutEvidence().cancellation().uncertainAt();
        var e = outgoingFor(r);
        e.setProviderOccurredAtUtc(at.truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        e.setReceivedAtUtc(at.plusMillis(50));
        assertNull(paymentRefundService.recordSePayOutgoing(r.getId(),e,r.getAmount(),issued.getTransferContent()));
        assertTrue(r.isPayoutReconciliationRequired());
        assertEquals(0,postedRefunds(r.getId()));
    }

    @Test
    void mixedRevisionsCannotSettleTheReopenedTicket() {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var e = observedConflict(r,admin);
        String prior = e.getRefundAttempt();
        paymentRefundService.reviewDebit(r.getId(),conclusion(r,e,ReviewBankDebitRequest.Finding.NOT_DEBITED,traceNumber()),admin);
        recovery.resumeVerifiedPayout(r.getReservation().getId(),r.getId(),"Đã xác minh không chi",r.getVersion(),admin);
        paymentRefundRepository.flush(); // Simulate the separate HTTP request after reopening.
        var issue = paymentRefundService.beginBankPayout(r.getId(),r.getVersion(),admin,BANK_SCREEN);
        var late = outgoingFor(r);
        late.setRefundAttempt("NO_REVISION");
        assertNull(paymentRefundService.recordSePayOutgoing(r.getId(),late,r.getAmount(),prior+" "+issue.getTransferContent()));
        assertNull(r.getActualRefundAmount());
    }

    @Autowired com.hotel.backend.service.BusinessDayCloseService dayClose;

    @Test
    void offsettingUnclassifiedMovementsCannotCloseThePostingDay() {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var event = observedConflict(r,admin);
        var credit = returnEvent(r,event,r.getAmount());
        var original = entries.findBySourceTypeAndSourceIdAndPostingKind(FinancialSourceType.PAYMENT_PROVIDER_EVENT,
                event.getId(),FinancialPostingKind.PROVIDER_CASH_OBSERVED).orElseThrow();
        // Both flagged messages are dated outside their posting day.
        var yesterday = Instant.now().minusSeconds(86400);
        event.setProviderOccurredAtUtc(yesterday);
        credit.setProviderOccurredAtUtc(yesterday.plusSeconds(10));
        paymentProviderEventRepository.flush();
        var report = dayClose.preview(original.getBusinessDate(),admin);
        assertEquals(0,report.unreconciledFundsBalance().signum());
        assertTrue(report.blockers().contains("PENDING_CANCELLATION_MOVEMENTS:2"), report.blockers().toString());
    }

    @Test
    void preciseCreditBeforeTheDebitCannotReopenEvenWithinOneSecond() {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var debit = observedConflict(r,admin);
        var nextSecond = debit.getProviderOccurredAtUtc().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).plusSeconds(1);
        var reported = nextSecond.plusMillis(800);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(()->Instant.now().isAfter(reported));
        debit.setProviderOccurredAtUtc(reported);
        var credit = returnEvent(r,debit,r.getAmount());
        credit.setProviderOccurredAtUtc(nextSecond.plusMillis(125));
        paymentProviderEventRepository.flush();
        var answer = conclusion(r,debit,ReviewBankDebitRequest.Finding.RETURNED,traceNumber());
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(r.getId(),answer,admin));
        var state = paymentRefundService.getManualDetails(r.getId()).getDebitReview();
        assertFalse(state.reopenAllowed());
        assertEquals(r.getAmount().longValue(),state.unallocated());
        assertFalse(state.credits().get(0).eligible());
        assertNull(r.getNoPayoutVerifiedAt());
    }

    @Test
    void debitKnownToPrecedeTheStartCannotBeClassifiedAsTheCurrentAttempt() {
        var r = cancelledAdvance(false);
        var admin = userRepository.save(admin());
        var debit = observedConflict(r,admin);
        var time = Instant.now().minusSeconds(2).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        r.setPayoutStartedAt(time.plusMillis(800));
        debit.setProviderOccurredAtUtc(time.plusMillis(125));
        paymentProviderEventRepository.flush();
        var answer = conclusion(r,debit,ReviewBankDebitRequest.Finding.NOT_DEBITED,traceNumber());
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(r.getId(),answer,admin));
        assertNull(r.getNoPayoutVerifiedAt());
    }

    @Test
    void reviewedSourceDoesNotCloseOrAuthorizeAnotherEqualCancellationDeposit() {
        var type=roomType(2);
        room(type);
        var customer=customer();
        var booking=confirmedReservation(customer,type,1,1);
        long part=depositAmount(booking);
        var last=successfulPayment(booking,part,PaymentPurpose.FINAL_PAYMENT);
        var request=cancellation("Hai nguồn cùng đích gốc",true);
        var target=request.getRefundRecipient();
        var pending=reservationService.cancelReservation(booking.getId(),request,customer,null);
        assertEquals(ReservationStatus.CANCELLATION_PENDING,pending.getStatus());
        reservationService.approveCancellation(booking.getId(),request);
        reloadPersistenceContext();
        var rows=paymentRefundRepository.findByReservationId(booking.getId());
        assertEquals(2,rows.size());
        var a=rows.stream().filter(r->r.getPaymentTransaction().getId().equals(last.getId())).findFirst().orElseThrow();
        var b=rows.stream().filter(r->r!=a).findFirst().orElseThrow();
        assertEquals(part,a.getAmount());
        assertEquals(part,b.getAmount());
        var admin=userRepository.save(admin());
        paymentRefundService.verifyPayout(a.getId(),depositCheck(a,"CUSTOMER TEST",null,null,"BANK_RECORD",false),admin);
        paymentRefundService.verifyPayout(b.getId(),depositCheck(b,PAYER,"CUSTOMER TEST",
                "Sổ ủy quyền 21/12 mục 5","BANK_RECORD",false),admin);
        var start = paymentRefundService.beginBankPayout(b.getId(),b.getVersion(),admin,BANK_SCREEN);
        reportUncertain(b,admin);
        var e = outgoingFor(b);
        e.setMerchantAccountId(bankService.configuredMerchantAccountId());
        e.setRefundAttempt(b.getRefundCode()+" TK"+b.getRecipientQrVersion());
        e.setStatus(PaymentProviderEventStatus.REVIEW_REQUIRED);
        paymentProviderEventRepository.saveAndFlush(e);
        journal.postUnmatchedProviderMovement(e);
        var other = paymentRefundService.getManualDetails(a.getId());
        assertNull(other.getDebitReview());
        assertEquals(part,other.getAmount());
        assertTrue(start.getCancellationReceipt().proxy());
        var pay = conclusion(b,e,ReviewBankDebitRequest.Finding.BANK_DELAY,traceNumber());
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(a.getId(),pay,admin));
        var resolved=paymentRefundService.reviewDebit(b.getId(),pay,admin);
        assertEquals(PAYER,resolved.getCancellationReceipt().holder());
        assertEquals("CUSTOMER TEST",resolved.getCancellationReceipt().deliveredTo());
        assertEquals(1,postedRefunds(b.getId()));
        assertEquals(0,postedRefunds(a.getId()));
        assertEquals(0,a.disbursedAmount());
        assertEquals(part,b.disbursedAmount());
        assertTrue(paymentRefundService.getManualDetails(a.getId()).isPayoutStartRequired());
    }

    @Test
    void negativeBankAnswerDoesNotAuthorizeAnotherAttemptOnItsOwn() {
        var r = cancelledAdvance(false);
        var manager = userRepository.save(admin());
        var e = observedConflict(r,manager);
        var oldTk = r.getRecipientQrVersion();
        var choice = conclusion(r,e,ReviewBankDebitRequest.Finding.NOT_DEBITED,traceNumber());
        paymentRefundService.reviewDebit(r.getId(),choice,manager);
        assertEquals(RefundStatus.FAILED,r.getStatus());
        assertNotNull(r.getNoPayoutVerifiedAt());
        assertNull(r.getActualRefundAmount());
        assertNotNull(entries.findBySourceTypeAndSourceIdAndPostingKind(FinancialSourceType.PAYMENT_PROVIDER_EVENT,
                e.getId(),FinancialPostingKind.REVERSAL).orElseThrow().getReversalOfEntry());
        assertThrows(AppException.class,()->paymentRefundService.beginBankPayout(r.getId(),r.getVersion(),manager,BANK_SCREEN));
        assertThrows(AppException.class,()->recovery.resumeVerifiedPayout(r.getReservation().getId(),r.getId(),
                "Không mở từ tab cũ",choice.version(),manager));
        recovery.resumeVerifiedPayout(r.getReservation().getId(),r.getId(),"Ngân hàng đã xác minh không trích",r.getVersion(),manager);
        assertEquals("REOPEN",paymentRefundService.getManualDetails(r.getId()).getDebitReview().history().get(1).finding());
        assertNotEquals(oldTk,r.getRecipientQrVersion());
        assertNull(r.getPayoutStartedAt());
        assertEquals(RefundStatus.REQUESTED,r.getStatus());
        var late = outgoingFor(r);
        late.setRefundAttempt(r.getRefundCode()+" TK"+oldTk);
        paymentProviderEventRepository.saveAndFlush(late);
        assertThrows(AppException.class,()->paymentRefundService.beginBankPayout(r.getId(),r.getVersion(),manager,BANK_SCREEN));
        assertNull(r.getActualRefundAmount());
    }

    private PaymentProviderEvent returnEvent(PaymentRefund r, PaymentProviderEvent out, long amount) {
        var credit = outgoingFor(r);
        credit.setPaymentCode(null);
        credit.setTransferType("in");
        credit.setAmount(amount);
        credit.setMerchantAccountId(out.getMerchantAccountId());
        credit.setRefundAttempt(out.getRefundAttempt());
        credit.setStatus(PaymentProviderEventStatus.REVIEW_REQUIRED);
        paymentProviderEventRepository.saveAndFlush(credit);
        journal.postUnmatchedProviderMovement(credit);
        return credit;
    }

    @Test
    void returnedFundsRequireTheWholeAmountAndUnusedBankCredits() {
        var r = cancelledAdvance(false);
        var manager = userRepository.save(admin());
        var e = observedConflict(r,manager);
        var action = ReviewBankDebitRequest.Finding.RETURNED;
        var first = returnEvent(r,e,30000);
        var partial = conclusion(r,e,action,traceNumber());
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(r.getId(),partial,manager));
        var rest = returnEvent(r,e,20000);
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(r.getId(),partial,manager));
        rest.setPaymentTransaction(r.getPaymentTransaction());
        paymentProviderEventRepository.saveAndFlush(rest);
        var used = conclusion(r,e,action,traceNumber());
        assertThrows(AppException.class,()->paymentRefundService.reviewDebit(r.getId(),used,manager));
        rest.setPaymentTransaction(null);
        paymentProviderEventRepository.saveAndFlush(rest);
        paymentRefundService.reviewDebit(r.getId(),conclusion(r,e,action,traceNumber()),manager);
        assertEquals(RefundStatus.FAILED,r.getStatus());
        assertEquals(PaymentProviderEventStatus.PROCESSED,first.getStatus());
        assertEquals(PaymentProviderEventStatus.PROCESSED,rest.getStatus());
        assertEquals(0,r.disbursedAmount());
        assertEquals(50000L,r.getPaymentTransaction().getAmount());
        var other = outgoingFor(r);
        paymentProviderEventRepository.saveAndFlush(other);
        assertThrows(AppException.class,()->recovery.resumeVerifiedPayout(r.getReservation().getId(),r.getId(),"Báo nợ mới"));
    }

    private PaymentRefund heldCancellation() {
        var type = IntegrationPricingFixture.persist(roomTypeRepository, roomRateProfileRepository,
                stayPolicyVersionRepository, RoomType.builder().typeName("Cash " + suffix())
                        .description("Cancellation handover").maxGuests(2).build(), 180, 1_000_000, 10_000);
        room(type);
        var booking = confirmedReservation(customer(), type, 1, 1);
        var cancel = cancellation("Khách hủy trước ngày đến", true);
        cancel.setRefundChannel(RefundChannel.CASH_AT_COUNTER);
        reservationService.cancelByStaff(booking.getId(), cancel);
        reloadPersistenceContext();
        var refund = paymentRefundRepository.findByReservationId(booking.getId()).get(0);
        assertEquals(500_000L, refund.getAmount());
        assertEquals(ReservationStatus.CANCELLED, refund.getReservation().getStatus());
        assertTrue(com.hotel.backend.dto.response.PaymentRefundResponse.from(refund).isCancellationRefund());
        var cashier = userRepository.save(staff());
        openCashierShift(cashier);
        fundRefundDrawer(cashier, refund.getAmount());
        var drawer = cashierShiftService.current(cashier).id();
        documentDeposit(refund);
        paymentRefundService.beginCashPayout(refund.getId(), new CashDeskRequest(refund.getVersion(),
                UUID.randomUUID().toString(), null, false, null, drawer), cashier);
        assertEquals(cashier.getId(), refund.getCashClaimUserId());
        assertEquals(drawer, refund.getCashClaimShiftId());
        return refund;
    }

    @Test
    void legacyCancellationWithDrawerOnlyKeepsVerifiedRecoveryWithoutInferringOwner() {
        // V47.1 identified an open drawer by the old login. It did not identify a cashier.
        var refund = heldCancellation();
        refund.setCashClaimUserId(null);
        refund.setCashScreenHash(null);
        refund.setCashSource(null);
        reloadPersistenceContext();
        var old = paymentRefundRepository.findById(refund.getId()).orElseThrow();
        assertNotNull(old.getCashClaimShiftId());
        assertNull(old.getCashClaimUserId());
        var view = paymentRefundService.cashStatus(old.getId(), UUID.randomUUID().toString(), userRepository.save(admin()));
        assertFalse(view.isCashReleaseAllowed());
        assertFalse(view.isMayHandOver());
        assertTrue(com.hotel.backend.dto.response.ReservationRefundResponse.from(old).isNeedsPayoutReview());
        var booking = old.getReservation();
        recovery.verifyNoPayout(booking.getId(), old.getId(), "Quầy và khách xác minh chưa giao, không còn lệnh", "admin");
        assertEquals(RefundStatus.FAILED, old.getStatus());
        assertNotNull(old.getNoPayoutVerifiedAt());
        assertNull(old.getCashClaimShiftId());
        recovery.resumeVerifiedPayout(booking.getId(), old.getId(), "Còn nghĩa vụ theo chứng từ");
        assertEquals(RefundStatus.REQUESTED, old.getStatus());
        assertNull(old.getCashClaimUserId());
        assertNull(old.getPayoutStartedAt());
        assertEquals(0, old.disbursedAmount());
        assertEquals(ReservationStatus.CANCELLED, booking.getStatus());
        assertEquals(1, paymentRefundRepository.findByReservationId(booking.getId()).size());
    }

    @Test
    void heldCancellationCannotBeDroppedByGenericVerification() {
        var refund = heldCancellation();
        var holder = refund.getCashClaimUserId();
        var drawer = refund.getCashClaimShiftId();
        assertThrows(AppException.class, () -> recovery.verifyNoPayout(refund.getReservation().getId(),
                refund.getId(), "Đã đối chiếu chưa giao tại quầy", "admin"));
        assertEquals(holder, refund.getCashClaimUserId());
        assertEquals(drawer, refund.getCashClaimShiftId());
        assertEquals(RefundStatus.REQUESTED, refund.getStatus());
        assertFalse(com.hotel.backend.dto.response.ReservationRefundResponse.from(refund).isNeedsPayoutReview());
    }

    @Test
    void heldCancellationTransfersDirectlyToManagerWithoutDisbursement() {
        var refund = heldCancellation();
        var manager = userRepository.save(admin());
        var id = refund.getReservation().getId();
        var oldScreen = refund.getCashScreenHash();
        var take = new CashDeskRequest(refund.getVersion(), UUID.randomUUID().toString(), "OFF_SHIFT",
                true, "A đã dừng giao, khách và quầy xác nhận chưa nhận", null);
        var response = paymentRefundService.releaseCashPayout(refund.getId(), take, manager);
        assertFalse(response.isCashReleaseAllowed());
        assertEquals(manager.getId(), refund.getCashClaimUserId());
        assertNull(refund.getCashClaimShiftId());
        assertEquals("OFF_SHIFT", refund.getCashSource());
        assertNotEquals(oldScreen, refund.getCashScreenHash());
        assertEquals(0L, refund.disbursedAmount());
        assertEquals(RefundStatus.REQUESTED, refund.getStatus());
        assertEquals(1, paymentRefundRepository.findByReservationId(id).size());
        assertEquals(ReservationStatus.CANCELLED, refund.getReservation().getStatus());
        assertEquals(HoldStatus.RELEASED, holdOf(id).getStatus());
    }

    @Test
    void staffCashCancellationReleasesRoomBeforeCashHandover() {
        RoomType roomType = roomType(2);
        room(roomType);
        User customer = customer();
        Reservation reservation = confirmedReservation(customer, roomType, 1, 1);

        CancelReservationRequest cashCancellation = CancelReservationRequest.builder()
                .cancellationReason("Staff hủy và hoàn tiền mặt")
                .refundPayment(true)
                .refundChannel(RefundChannel.CASH_AT_COUNTER)
                .build();
        ReservationResponse pending = reservationService.cancelByStaff(
                reservation.getId(), cashCancellation);
        reloadPersistenceContext();

        assertEquals(ReservationStatus.CANCELLED, pending.getStatus());
        assertFalse(Boolean.TRUE.equals(pending.getCancellationRefundPending()));
        assertEquals(ReservationStatus.CANCELLED,
                reservationRepository.findById(reservation.getId()).orElseThrow().getStatus(),
                "Closing the cash confirmation modal must leave the reservation unchanged");
        assertEquals(HoldStatus.RELEASED, holdOf(reservation.getId()).getStatus());

        PaymentRefund cashRefund = paymentRefundRepository.findByReservationId(reservation.getId()).stream()
                .filter(row -> row.getChannel() == RefundChannel.CASH_AT_COUNTER)
                .findFirst().orElseThrow();
        assertEquals(RefundStatus.REQUESTED, cashRefund.getStatus());
        assertNull(cashRefund.getProofAsset());
        assertNull(cashRefund.getManualTransferReference());
        assertNull(cashRefund.getProviderRefundTxnId());

        User operator = userRepository.save(staff());
        openCashierShift(operator);
        CashRefundCompleteRequest completion = new CashRefundCompleteRequest();
        completion.setConfirmed(true);
        fundRefundDrawer(operator, cashRefund.getAmount());
        completion.setScreen("nt4-test-unique-page-012345678901234");
        documentDeposit(cashRefund);
        completion.setVersion(paymentRefundService.beginCashPayout(cashRefund.getId(), new com.hotel.backend.dto.request.CashDeskRequest(cashRefund.getVersion(), "nt4-test-unique-page-012345678901234", null, false, null, cashierShiftService.current(operator).id()), operator).getRefundVersion());
        paymentRefundService.completeCashAtCounter(cashRefund.getId(), completion, operator);
        reloadPersistenceContext();

        PaymentRefund completed = paymentRefundRepository.findById(cashRefund.getId()).orElseThrow();
        assertEquals(RefundStatus.SUCCEEDED, completed.getStatus());
        assertEquals(completed.getAmount(), completed.getActualRefundAmount());
        assertNull(completed.getProofAsset());
        var receipt = paymentRefundService.cashStatus(completed.getId(),BANK_SCREEN,operator).getCancellationReceipt();
        assertEquals(PAYER,receipt.deliveredTo());
        assertEquals(operator.getId(),receipt.operator());
        assertNotNull(receipt.transferredAt());
        assertNotEquals(operator.getId(),receipt.verifier());
        assertEquals(completed.getCashClaimShiftId(),receipt.drawer());
        assertNull(completed.getManualTransferReference());
        assertNull(completed.getProviderRefundTxnId());
        assertEquals(ReservationStatus.CANCELLED,
                reservationRepository.findById(reservation.getId()).orElseThrow().getStatus());
        assertEquals(HoldStatus.RELEASED, holdOf(reservation.getId()).getStatus());
    }

    @Test
    void staffCancellationDerivesRefundFromLedgerMinusEnteredPenalty() {
        RoomType roomType = roomType(2);
        room(roomType);
        User customer = customer();
        Reservation reservation = confirmedReservation(customer, roomType, 1, 1);
        long originalAmount = depositAmount(reservation);
        long penaltyAmount = Math.max(1L, originalAmount / 4L);
        long expectedRefund = originalAmount - penaltyAmount;

        CancelReservationRequest request = CancelReservationRequest.builder()
                .cancellationReason("Khách hủy sát ngày nhận phòng")
                .refundPayment(true)
                .refundChannel(RefundChannel.CASH_AT_COUNTER)
                .cancellationPenaltyAmount(penaltyAmount)
                .penaltyReasonCode("LATE_CANCELLATION")
                .penaltyNote("Áp dụng điều khoản hủy sát ngày đã công bố")
                .build();

        ReservationResponse pending = reservationService.cancelByStaff(
                reservation.getId(), request);
        reloadPersistenceContext();

        assertEquals(ReservationStatus.CANCELLED, pending.getStatus());
        assertEquals(BigDecimal.valueOf(penaltyAmount), pending.getCancellationFee());
        assertEquals(BigDecimal.valueOf(expectedRefund), pending.getRefundableAmount());
        PaymentRefund refund = paymentRefundRepository.findByReservationId(reservation.getId())
                .stream().findFirst().orElseThrow();
        assertEquals(expectedRefund, refund.getAmount());
        assertEquals(originalAmount,
                refund.getRefundDetailJson().get("originalAmount").longValue());
        assertEquals(penaltyAmount,
                refund.getRefundDetailJson().get("penaltyAmount").longValue());
        assertEquals(expectedRefund,
                refund.getRefundDetailJson().get("refundAmount").longValue());
        assertEquals("LATE_CANCELLATION",
                refund.getRefundDetailJson().get("policyApplied").textValue());
    }

    @Test
    void cancellationRejectsPenaltyGreaterThanCanonicalPaidLedger() {
        RoomType roomType = roomType(2);
        room(roomType);
        User customer = customer();
        Reservation reservation = confirmedReservation(customer, roomType, 1, 1);
        long paid = depositAmount(reservation);
        CancelReservationRequest request = CancelReservationRequest.builder()
                .cancellationReason("Sai tiền phạt")
                .refundPayment(true)
                .refundChannel(RefundChannel.CASH_AT_COUNTER)
                .cancellationPenaltyAmount(paid + 1L)
                .penaltyReasonCode("MANUAL_POLICY_EXCEPTION")
                .penaltyNote("Không được vượt tiền đã thu")
                .build();

        assertThrows(RuntimeException.class,
                () -> reservationService.cancelByStaff(reservation.getId(), request));
        reloadPersistenceContext();
        assertTrue(paymentRefundRepository.findByReservationId(reservation.getId()).isEmpty());
        assertEquals(ReservationStatus.CONFIRMED,
                reservationRepository.findById(reservation.getId()).orElseThrow().getStatus());
    }

    @Test
    void onlineGuestCancellationRejectsCashAndKeepsQrAsTheOnlyRefundChannel() {
        RoomType roomType = roomType(2);
        room(roomType);
        User customer = customer();
        Reservation reservation = confirmedReservation(customer, roomType, 1, 1);

        CancelReservationRequest guestCancellation = cancellation("Khách đổi kế hoạch", false);
        reservationService.cancelReservation(
                reservation.getId(), guestCancellation, customer, null);

        CancelReservationRequest cashApproval = CancelReservationRequest.builder()
                .cancellationReason("Duyệt hủy và hoàn tiền mặt")
                .refundPayment(true)
                .refundChannel(RefundChannel.CASH_AT_COUNTER)
                .build();
        assertThrows(RuntimeException.class, () -> reservationService.approveCancellation(
                reservation.getId(), cashApproval));
        reloadPersistenceContext();

        assertEquals(ReservationStatus.CANCELLATION_PENDING,
                reservationRepository.findById(reservation.getId()).orElseThrow().getStatus());
        assertTrue(paymentRefundRepository.findByReservationId(reservation.getId()).isEmpty());
        assertEquals(HoldStatus.CONVERTED, holdOf(reservation.getId()).getStatus());
    }

    @Test
    void walkInUsesCurrentTimeHasNoHoldAndStoresGuestsPerRoom() {
        RoomType roomType = roomType(2);
        Room room = room(roomType);
        LocalDateTime beforeCreate = LocalDateTime.now();
        CreateWalkInReservationRequest request = CreateWalkInReservationRequest.builder()
                .customer(CustomerProfileRequest.builder()
                        .fullName("Khách walk-in " + suffix())
                        .phone(uniquePhone())
                        .email(uniqueEmail())
                        .build())
                .checkOut(LocalDateTime.now().plusHours(3))
                .guestCount(1)
                .roomTypes(List.of(RoomTypeItemRequest.builder()
                        .roomTypeId(roomType.getId()).quantity(1).build()))
                .build();

        ReservationResponse created = reservationService.createWalkInReservation(request);
        Reservation persisted = reservationRepository.findById(created.getId()).orElseThrow();

        assertEquals(ReservationStatus.CONFIRMED, persisted.getStatus());
        assertFalse(persisted.getCheckIn().isBefore(beforeCreate));
        assertNull(holdOfOrNull(persisted.getId()));

        reservationService.checkIn(persisted.getId(), List.of(assignment(room.getId(), "Khách chính")));

        assertEquals(ReservationStatus.CHECKED_IN,
                reservationRepository.findById(persisted.getId()).orElseThrow().getStatus());
        assertEquals(1, guestRepository.findAllByReservationId(persisted.getId()).size());
        assertEquals(room.getId(), reservationRoomRepository
                .findAllByReservationId(persisted.getId()).get(0).getRoom().getId());
    }

    @Test
    void atomicWalkInUnpaidCreatesAssignedStayWithoutIntermediateConfirmedState() {
        RoomType roomType = roomType(2);
        Room room = room(roomType);
        User staff = userRepository.save(staff());
        LocalDateTime before = LocalDateTime.now();

        CreateWalkInCheckedInRequest request = CreateWalkInCheckedInRequest.builder()
                .customer(CustomerProfileRequest.builder()
                        .fullName("Atomic unpaid " + suffix())
                        .phone(uniquePhone())
                        .idCardNumber("012345678901")
                        .build())
                .checkOut(LocalDateTime.now().plusHours(3))
                .guestCount(1)
                .rooms(List.of(assignment(room.getId(), "Khách atomic")))
                .paymentOption(WalkInPaymentOption.UNPAID)
                .build();

        WalkInReservationResponse response = reservationService.createWalkInCheckedIn(
                request, staff, "127.0.0.1");
        LocalDateTime afterCreate = LocalDateTime.now();
        reloadPersistenceContext();

        Reservation persisted = reservationRepository
                .findById(response.getReservation().getId()).orElseThrow();
        ReservationRoom assigned = reservationRoomRepository
                .findAllByReservationId(persisted.getId()).stream().findFirst().orElseThrow();
        assertTrue(response.isReservationCreated());
        assertEquals("NOT_REQUESTED", response.getPaymentCreationStatus());
        assertEquals(ReservationStatus.CHECKED_IN, persisted.getStatus());
        // H2/PostgreSQL may persist LocalDateTime with lower precision than the JVM
        // clock, so keep a small boundary tolerance while still proving that
        // the backend owns the walk-in timestamp.
        assertFalse(persisted.getActualCheckIn().isBefore(before.minusSeconds(1)));
        assertFalse(persisted.getActualCheckIn().isAfter(afterCreate.plusSeconds(1)));
        assertEquals(AssignStatus.CHECKED_IN, assigned.getStatus());
        assertEquals(room.getId(), assigned.getRoom().getId());
        assertEquals(RoomStatus.CHECKED_IN,
                roomRepository.findById(room.getId()).orElseThrow().getStatus());
        assertEquals(1, guestRepository.findAllByReservationId(persisted.getId()).size());
        assertTrue(paymentTransactionRepository.findByReservationId(persisted.getId()).isEmpty());
        assertNull(holdOfOrNull(persisted.getId()));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "1,3,500000,50000", "3,3,480000,50000", "3,2,480000,0"
    })
    void agreedRoomPriceKeepsCommittedGuestsThroughCheckoutAndInvoice(
            int hours, int occupants, long base, long extra) {
        var type = roomType(3);
        var assigned = room(type);
        var actor = userRepository.save(staff());
        openCashierShift(actor);
        var override = com.hotel.backend.dto.request.WalkInPriceOverrideRequest.builder()
                .roomTypeId(type.getId()).newUnitPrice(BigDecimal.valueOf(500_000))
                .reasonCode("AGREED").note("Giá phòng thỏa thuận").build();
        var names = occupants == 3 ? new String[]{"An", "Bình", "Chi"} : new String[]{"An", "Bình"};
        var request = CreateWalkInCheckedInRequest.builder()
                .customer(CustomerProfileRequest.builder().fullName("Khách " + suffix())
                        .phone(uniquePhone()).idCardNumber("012345678901").build())
                .checkOut(LocalDateTime.now().plusHours(hours)).guestCount(occupants)
                .rooms(List.of(assignment(assigned.getId(), names))).priceOverrides(List.of(override))
                .paymentOption(WalkInPaymentOption.CASH).paymentAmount(base + extra).build();
        confirmCashQuote(request, actor);
        var stay = reservationService.createWalkInCheckedIn(request, actor, "127.0.0.1").getReservation();
        assertEquals(500_000L + extra, stay.getTotalAmount().longValueExact());
        reloadPersistenceContext();
        for (int read = 0; read < 2; read++) {
            var preview = reservationService.calculateFinalPayment(stay.getId(), actor);
            assertEquals(base, preview.getRoomCharge());
            assertEquals(extra, preview.getExtraGuestCharge());
            assertEquals(base + extra, preview.getTotalAmount());
            assertEquals(0L, preview.getRefundableAmount());
            assertEquals(0L, preview.getRemainingAmount());
        }
        reservationService.checkOut(stay.getId());
        reloadPersistenceContext();
        var invoice = reservationService.getInvoice(stay.getId(), actor);
        assertEquals(extra, invoice.getExtraGuestCharge().longValueExact());
        assertEquals(base + extra, invoice.getTotalAmount().longValueExact());
    }

    private void confirmCashQuote(CreateWalkInCheckedInRequest request, User actor) {
        request.getRooms().get(0).getGuests().get(0).setCashPayer(true);
        var quote = reservationService.quoteWalkIn(request, actor);
        request.setExpectedTotal(quote.total());
        request.setExpectedOperatorId(quote.operatorId());
        request.setExpectedShiftId(quote.shiftId());
    }

    @Test
    void atomicWalkInCashPersistsAcceptedReceiptInSameAggregate() {
        RoomType roomType = roomType(2);
        Room room = room(roomType);
        User staff = userRepository.save(staff());
        openCashierShift(staff);
        long collected = 50_000L;
        CreateWalkInCheckedInRequest request = CreateWalkInCheckedInRequest.builder()
                .customer(CustomerProfileRequest.builder()
                        .fullName("Atomic cash " + suffix())
                        .phone(uniquePhone())
                        .idCardNumber("012345678901")
                        .build())
                .checkOut(LocalDateTime.now().plusHours(3))
                .guestCount(1)
                .rooms(List.of(assignment(room.getId(), "Khách trả tiền mặt")))
                .paymentOption(WalkInPaymentOption.CASH)
                .paymentAmount(collected)
                .build();
        confirmCashQuote(request, staff);

        WalkInReservationResponse response = reservationService.createWalkInCheckedIn(
                request, staff, "127.0.0.1");
        reloadPersistenceContext();

        PaymentTransaction payment = paymentTransactionRepository
                .findByReservationId(response.getReservation().getId()).stream()
                .findFirst().orElseThrow();
        assertEquals(ReservationStatus.CHECKED_IN,
                reservationRepository.findById(response.getReservation().getId()).orElseThrow().getStatus());
        assertEquals("SUCCESS", response.getPaymentCreationStatus());
        assertEquals(PaymentProvider.CASH, payment.getProvider());
        assertEquals(PaymentPurpose.WALK_IN, payment.getPurpose());
        assertEquals(PaymentStatus.SUCCESS, payment.getStatus());
        assertEquals(collected, payment.getExpectedAmount());
        assertTrue(payment.getCashOrigin().key().startsWith("guest-"));
        assertNotNull(payment.getCashOrigin().slotId());
        assertEquals(request.getExpectedShiftId(), payment.getCashOrigin().shiftId());
        assertEquals(staff.getId(), payment.getCashOrigin().operatorId());
        assertEquals(collected, payment.getReceivedAmount());
        assertEquals(collected, payment.getAcceptedAmount());
        assertEquals(0L, payment.getRefundRequiredAmount());
    }

    @Test
    void checkInAllowsFewerActualGuestsThanReservationGuestCount() {
        RoomType roomType = roomType(2);
        Room room = room(roomType);
        Reservation reservation = confirmedReservation(customer(), roomType, 1, 2);

        ReservationResponse checkedIn = reservationService.checkIn(
                reservation.getId(), List.of(assignment(room.getId(), "Một khách thực tế")));

        assertEquals(ReservationStatus.CHECKED_IN, checkedIn.getStatus());
        assertEquals(1, guestRepository.findAllByReservationId(reservation.getId()).size());
    }

    @Test
    void pricingV2CheckInAllowsMoreActualGuestsWithinCommittedCapacity() {
        RoomType roomType = roomType(3);
        Room room = room(roomType);
        Reservation reservation = confirmedReservation(customer(), roomType, 1, 1);

        ReservationResponse checkedIn = reservationService.checkIn(
                reservation.getId(),
                List.of(assignment(room.getId(), "Khách 1", "Khách 2")));

        assertEquals(ReservationStatus.CHECKED_IN, checkedIn.getStatus());
        assertEquals(2, checkedIn.getGuestCount());
        assertEquals(0, BigDecimal.ZERO.compareTo(
                checkedIn.getExtraGuestCharge()));
    }

    @Test
    void legacyCheckInStillRejectsGuestsAboveDeclaredCount() {
        RoomType roomType = roomType(3);
        Room room = room(roomType);
        Reservation reservation = confirmedReservation(
                customer(), roomType, 1, 1);
        reservation.setPricingVersion(PricingAlgorithmVersion.LEGACY_V1);
        reservationRepository.saveAndFlush(reservation);

        assertThrows(RuntimeException.class, () -> reservationService.checkIn(
                reservation.getId(),
                List.of(assignment(room.getId(), "Khách 1", "Khách 2"))));
    }

    @Test
    void checkInRejectsGuestsAbovePhysicalRoomCapacity() {
        RoomType roomType = roomType(2);
        Room room = room(roomType);
        Room secondRoom = room(roomType);
        Reservation reservation = confirmedReservation(customer(), roomType, 2, 4);

        assertThrows(RuntimeException.class, () -> reservationService.checkIn(
                reservation.getId(), List.of(
                        assignment(room.getId(), "Khách 1", "Khách 2", "Khách 3"),
                        assignment(secondRoom.getId(), "Khách 4"))));
    }

    @Test
    void atomicWalkInAllowsFewerActualGuestsThanDeclaredMaximum() {
        RoomType roomType = roomType(2);
        Room room = room(roomType);
        User staff = userRepository.save(staff());
        CreateWalkInCheckedInRequest request = CreateWalkInCheckedInRequest.builder()
                .customer(CustomerProfileRequest.builder()
                        .fullName("Walk-in linh hoạt " + suffix())
                        .phone(uniquePhone())
                        .idCardNumber("012345678901")
                        .build())
                .checkOut(LocalDateTime.now().plusHours(3))
                .guestCount(2)
                .rooms(List.of(assignment(room.getId(), "Một khách thực tế")))
                .paymentOption(WalkInPaymentOption.UNPAID)
                .build();

        WalkInReservationResponse response = reservationService.createWalkInCheckedIn(
                request, staff, "127.0.0.1");

        assertEquals(ReservationStatus.CHECKED_IN, response.getReservation().getStatus());
        assertEquals(1, guestRepository.findAllByReservationId(response.getReservation().getId()).size());
    }

    @Test
    void atomicWalkInRejectsDeclaredGuestsAboveSelectedRoomCapacity() {
        RoomType roomType = roomType(1);
        Room room = room(roomType);
        User staff = userRepository.save(staff());
        CreateWalkInCheckedInRequest request = CreateWalkInCheckedInRequest.builder()
                .customer(CustomerProfileRequest.builder()
                        .fullName("Walk-in quá sức chứa " + suffix())
                        .phone(uniquePhone())
                        .idCardNumber("012345678901")
                        .build())
                .checkOut(LocalDateTime.now().plusHours(3))
                .guestCount(2)
                .rooms(List.of(assignment(room.getId(), "Một khách")))
                .paymentOption(WalkInPaymentOption.UNPAID)
                .build();

        assertThrows(RuntimeException.class,
                () -> reservationService.createWalkInCheckedIn(request, staff, "127.0.0.1"));
    }

    @Test
    void atomicWalkInRejectsActualGuestsAboveDeclaredMaximum() {
        RoomType roomType = roomType(3);
        Room room = room(roomType);
        User staff = userRepository.save(staff());
        CreateWalkInCheckedInRequest request = CreateWalkInCheckedInRequest.builder()
                .customer(CustomerProfileRequest.builder()
                        .fullName("Walk-in vượt số khai báo " + suffix())
                        .phone(uniquePhone())
                        .idCardNumber("012345678901")
                        .build())
                .checkOut(LocalDateTime.now().plusHours(3))
                .guestCount(1)
                .rooms(List.of(assignment(room.getId(), "Khách 1", "Khách 2")))
                .paymentOption(WalkInPaymentOption.UNPAID)
                .build();

        assertThrows(RuntimeException.class,
                () -> reservationService.createWalkInCheckedIn(request, staff, "127.0.0.1"));
    }

    @Test
    void checkoutIsBlockedUntilOutstandingBalanceIsPaid() {
        RoomType roomType = roomType(2);
        Room room = room(roomType);
        Reservation reservation = confirmedReservation(customer(), roomType, 1, 1);
        reservationService.checkIn(reservation.getId(), List.of(assignment(room.getId(), "Khách chính")));

        assertThrows(RuntimeException.class,
                () -> reservationService.checkOut(reservation.getId()));
    }

    @Test
    void anOverdueStayCountsOnceForTodaysArrivals() {
        RoomType type = roomType(2);
        Room physical = room(type);
        Reservation stay = confirmedReservation(customer(), type, 1, 1);
        reservationService.checkIn(stay.getId(), List.of(assignment(physical.getId(), "Khách lưu trú")));
        LocalDateTime twoPm = stay.getCheckIn().toLocalDate().atTime(14, 0);
        stay = reservationRepository.findById(stay.getId()).orElseThrow();
        stay.setCheckIn(twoPm.minusHours(3));
        stay.setCheckOut(twoPm);
        stay.setInventoryProtectedUntil(twoPm);
        reservationRepository.saveAndFlush(stay);

        LocalDateTime arrival = twoPm.plusMinutes(20);
        LocalDateTime departure = arrival.plusHours(1);
        LocalDateTime asOf = twoPm.plusMinutes(7);
        assertEquals(1, booked(type.getId(), null, arrival, departure, asOf));
        assertEquals(0, booked(type.getId(), stay.getId(), arrival, departure, asOf));
        assertEquals(1, booked(type.getId(), null, twoPm.minusMinutes(1), departure, asOf));
        assertEquals(0, booked(type.getId(), null, arrival.plusDays(1), departure.plusDays(1), asOf));
    }

    @Test
    void consecutiveStaysUseOneSlotThroughoutTheRequestedInterval() {
        RoomType type = roomType(2);
        Room roomA = room(type);
        Room roomB = room(type);
        LocalDateTime arrival = LocalDateTime.now().plusDays(6).withHour(9).withMinute(0).withSecond(0).withNano(0);
        Reservation first = confirmedReservation(customer(), type, 1, 1);
        first.setCheckIn(arrival);
        first.setCheckOut(arrival.plusHours(2));
        first.setInventoryProtectedUntil(first.getCheckOut());
        reservationRepository.saveAndFlush(first);
        Reservation second = confirmedReservation(customer(), type, 1, 1);
        second.setCheckIn(first.getCheckOut());
        second.setCheckOut(arrival.plusHours(4));
        second.setInventoryProtectedUntil(second.getCheckOut());
        reservationRepository.saveAndFlush(second);

        assertEquals(1, availableFor(type, arrival, arrival.plusHours(4)));
        assertNotNull(reservationService.createReservation(customer(),
                onlineRequest(type, 1, 1, arrival, arrival.plusHours(4))).getId());

        // Repeat with an active QR hold. One minute of overlap consumes both rooms.
        second.setStatus(ReservationStatus.PAYMENT_PENDING);
        reservationRepository.saveAndFlush(second);
        RoomHold hold = holdOfOrNull(second.getId());
        assertNotNull(hold);
        hold.setStatus(HoldStatus.ACTIVE);
        hold.setExpiresAt(PaymentUtil.hotelNow().plusMinutes(5));
        roomHoldRepository.saveAndFlush(hold);
        assertEquals(1, availableFor(type, arrival, arrival.plusHours(4)));
        second.setCheckIn(first.getCheckOut().minusMinutes(1));
        reservationRepository.saveAndFlush(second);
        assertEquals(0, availableFor(type, arrival, arrival.plusHours(4)));
        hold.setExpiresAt(PaymentUtil.hotelNow().minusSeconds(1));
        roomHoldRepository.saveAndFlush(hold);
        assertEquals(1, availableFor(type, arrival, arrival.plusHours(4)));

        // Existing explicit room assignments may not be moved to fit a new booking.
        second.setStatus(ReservationStatus.CONFIRMED);
        second.setCheckIn(first.getCheckOut());
        reservationRepository.saveAndFlush(second);
        ReservationRoom firstSlot = reservationRoomRepository.findAllByReservationId(first.getId()).get(0);
        ReservationRoom secondSlot = reservationRoomRepository.findAllByReservationId(second.getId()).get(0);
        firstSlot.setRoom(roomA);
        firstSlot.setStatus(AssignStatus.ASSIGNED);
        secondSlot.setRoom(roomB);
        secondSlot.setStatus(AssignStatus.ASSIGNED);
        reservationRoomRepository.saveAllAndFlush(List.of(firstSlot, secondSlot));
        assertEquals(0, availableFor(type, arrival, arrival.plusHours(4)));
        secondSlot.setRoom(roomA);
        reservationRoomRepository.saveAndFlush(secondSlot);
        assertEquals(1, availableFor(type, arrival, arrival.plusHours(4)));
    }

    @Test
    void confirmedGuestCanTakeTheCleanRoomWhenAnotherBookedRoomStillNeedsCleaning() {
        RoomType type = roomType(2);
        Room clean = room(type);
        Room other = room(type);
        Reservation first = confirmedReservation(customer(), type, 1, 1);
        confirmedReservation(customer(), type, 1, 1);
        other = roomRepository.findById(other.getId()).orElseThrow();
        other.setCleaningStatus(CleaningStatus.DIRTY);
        roomRepository.saveAndFlush(other);
        // This guest arrives within the time already reserved for them.
        first = reservationRepository.findById(first.getId()).orElseThrow();
        first.setCheckIn(LocalDateTime.now().minusMinutes(1));
        first.setInventoryProtectedUntil(first.getCheckOut().plusHours(1));
        reservationRepository.saveAndFlush(first);

        ReservationResponse received = reservationService.checkIn(first.getId(),
                List.of(assignment(clean.getId(), "Khách đã đặt trước")));
        assertEquals(ReservationStatus.CHECKED_IN, received.getStatus());
        assertEquals(RoomStatus.CHECKED_IN, roomRepository.findById(clean.getId()).orElseThrow().getStatus());
        assertEquals(CleaningStatus.DIRTY, roomRepository.findById(other.getId()).orElseThrow().getCleaningStatus());
    }

    @Test
    void explicitOverpaymentIsRefundedBeforeCheckoutAndRoomBecomesDirty() {
        RoomType roomType = roomType(2);
        Room room = room(roomType);
        User customer = customer();
        Reservation reservation = confirmedReservation(customer, roomType, 1, 1);
        reservationService.checkIn(reservation.getId(), List.of(assignment(room.getId(), "Khách chính")));

        reservation = reservationRepository.findById(reservation.getId()).orElseThrow();
        // A package entitlement may protect inventory beyond the guest's
        // scheduled checkout (for example, an overnight stay protects the
        // late-arrival right until noon). Once checkout succeeds, the
        // CHECKED_OUT status must release that future inventory immediately.
        LocalDateTime protectedWindowStart = reservation.getCheckOut().plusHours(1);
        LocalDateTime protectedWindowEnd = protectedWindowStart.plusHours(1);
        reservation.setInventoryProtectedUntil(protectedWindowEnd.plusMinutes(30));
        reservationRepository.saveAndFlush(reservation);
        assertEquals(1, booked(roomType.getId(), null, protectedWindowStart, protectedWindowEnd, LocalDateTime.now()));

        long alreadyPaid = paymentTransactionRepository.findByReservationId(reservation.getId())
                .stream().filter(tx -> tx.getStatus() == PaymentStatus.SUCCESS)
                .mapToLong(PaymentTransaction::getAmount).sum();
        long scheduledTotal = reservation.getTotalAmount().longValue();
        if (scheduledTotal > alreadyPaid) {
            successfulPayment(reservation, scheduledTotal - alreadyPaid, PaymentPurpose.FINAL_PAYMENT);
        }
        successfulPayment(reservation, 30_000L, PaymentPurpose.FINAL_PAYMENT);
        reloadPersistenceContext();

        User staff = userRepository.save(staff());
        openCashierShift(staff);
        FinalPaymentResponse settlement = reservationService.calculateFinalPayment(reservation.getId(), staff);
        assertEquals(30_000L, settlement.getRefundableAmount(),
                () -> "The explicit extra payment must become refundable: " + settlement);

        Long reservationId = reservation.getId();
        reservationService.requestCheckoutRefund(reservationId, refundRequest(RefundChannel.CASH_AT_COUNTER));
        reloadPersistenceContext();
        int refundLedgerSize = paymentRefundRepository.findByReservationId(reservationId).size();
        reservationService.requestCheckoutRefund(reservationId, refundRequest(RefundChannel.CASH_AT_COUNTER));
        reloadPersistenceContext();
        assertEquals(refundLedgerSize,
                paymentRefundRepository.findByReservationId(reservationId).size(),
                "Gửi lại yêu cầu hoàn checkout không được tạo ledger thứ hai");
        assertTrue(paymentRefundRepository.findByReservationId(reservationId).stream()
                .anyMatch(refund -> refund.getChannel() == RefundChannel.CASH_AT_COUNTER
                        && refund.getStatus() == RefundStatus.REQUESTED),
                "Cash refund must wait for staff handover confirmation");
        assertThrows(RuntimeException.class, () -> reservationService.checkOut(reservationId),
                "Checkout phải bị chặn khi tiền mặt chưa thực sự giao cho khách");

        PaymentRefund cashRefund = paymentRefundRepository.findByReservationId(reservationId)
                .stream().findFirst().orElseThrow();
        CashRefundCompleteRequest cashComplete = new CashRefundCompleteRequest();
        cashComplete.setConfirmed(true);
        assertThrows(com.hotel.backend.exception.AppException.class,
                () -> paymentRefundService.completeCashAtCounter(cashRefund.getId(), cashComplete, staff));
        fundRefundDrawer(staff, cashRefund.getAmount());
        cashComplete.setScreen("nt4-test-unique-page-012345678901234");
        cashComplete.setVersion(paymentRefundService.beginCashPayout(cashRefund.getId(), new com.hotel.backend.dto.request.CashDeskRequest(cashRefund.getVersion(), "nt4-test-unique-page-012345678901234", null, false, null, cashierShiftService.current(staff).id()), staff).getRefundVersion());
        paymentRefundService.completeCashAtCounter(cashRefund.getId(), cashComplete, staff);
        ReservationResponse checkedOut = reservationService.checkOut(reservationId);

        assertEquals(ReservationStatus.CHECKED_OUT, checkedOut.getStatus());
        Room releasedRoom = roomRepository.findById(room.getId()).orElseThrow();
        assertEquals(RoomStatus.AVAILABLE, releasedRoom.getStatus());
        assertEquals(CleaningStatus.DIRTY, releasedRoom.getCleaningStatus());
        assertEquals(0, booked(roomType.getId(), null, protectedWindowStart, protectedWindowEnd, LocalDateTime.now()),
                "Checkout phải giải phóng phần tồn phòng còn được bảo vệ trong tương lai");
        assertNotNull(guestRepository.findAllByReservationId(reservation.getId()).get(0).getCheckedOutAt());
        assertTrue(reservationInvoiceRepository.findByReservationId(reservation.getId()).isPresent());
    }

    /**
     * Early-checkout repricing and the refund ledger must compose into one
     * checkout-safe workflow. The projected reduction is not a shortcut:
     * money is refunded first, then checkout persists the actual-use price.
     */
    @Test
    void earlyCheckoutReductionIsRefundedBeforeCheckoutPersistsActualUsagePrice() {
        try (MockedStatic<LocalDateTime> ignored = freezeAtDaytime()) {
            verifyEarlyCheckoutReductionIsRefundedBeforeCheckoutPersistsActualUsagePrice();
        }
    }

    @Test
    void wholeStayAdvanceOnEarlyDepartureUsesDepositOnceAndRetainsOneDongUntilSettlement() {
        try (MockedStatic<LocalDateTime> ignored = freezeAtDaytime()) {
            Long id = checkedInStayWithDeposit().id();
            User operator = userRepository.save(staff());
            openCashierShift(operator);
            var quote = projection.getCheckoutReconciliation(id, operator);
            assertTrue(quote.getEarlyCheckoutAdjustment() > 0);
            long deposit = paymentTransactionRepository.findByReservationId(id).get(0).getAmount();
            assertEquals(deposit, quote.getAcceptedAmount());
            long amount = quote.getOutstandingAmount() + 1;
            PaymentRequest command = new PaymentRequest();
            command.setBookingId(id);
            command.setPurpose(PaymentPurpose.FINAL_PAYMENT);
            command.setPaymentRevision(quote.getPaymentRevision());
            command.setExpectedAmount(amount);
            command.setWholeStay(new PaymentRequest.WholeStay("ADVANCE", quote.getOutstandingAmount(),
                    quote.getReservationVersion(), "STAFF:" + operator.getId(), cashierShiftService.current(operator).id()));
            var receipt = paymentService.createCashPayment(command,
                    new org.springframework.mock.web.MockHttpServletRequest(), operator);
            assertEquals(amount, receipt.getAcceptedAmount());
            reloadPersistenceContext();
            var after = projection.getCheckoutReconciliation(id, operator);
            assertEquals(deposit + amount, after.getAcceptedAmount());
            assertEquals(1L, after.getDeltaAmount());
            assertTrue(paymentRefundRepository.findByReservationId(id).isEmpty());
            assertEquals(ReservationStatus.CHECKED_IN, reservationRepository.findById(id).orElseThrow().getStatus());

            reservationService.requestCheckoutRefund(id, refundRequest(RefundChannel.CASH_AT_COUNTER));
            reloadPersistenceContext();
            var refunds = paymentRefundRepository.findByReservationId(id);
            assertEquals(1, refunds.size());
            var row = refunds.get(0);
            assertEquals(1L, row.getAmount());
            assertEquals(receipt.getTransactionId(), row.getPaymentTransaction().getId());
            var complete = new CashRefundCompleteRequest();
            complete.setConfirmed(true);
            complete.setScreen("nt4-test-unique-page-012345678901234");
            complete.setVersion(paymentRefundService.beginCashPayout(row.getId(), new com.hotel.backend.dto.request.CashDeskRequest(row.getVersion(), "nt4-test-unique-page-012345678901234", null, false, null, cashierShiftService.current(operator).id()), operator).getRefundVersion());
            paymentRefundService.completeCashAtCounter(row.getId(), complete, operator);
            assertEquals(ReservationStatus.CHECKED_OUT, reservationService.checkOut(id).getStatus());
            assertEquals(quote.getRequiredAmount(), projection.getInvoice(id, operator).getTotalAmount().longValueExact());
        }
    }

    @Test
    void checkoutRefundRejectsAnAmountDifferentFromTheDisplayedCredit() {
        try (MockedStatic<LocalDateTime> ignored = freezeAtDaytime()) {
            Long id = checkedInStayWithDeposit().id();
            User operator = userRepository.save(staff());
            var quote = projection.getCheckoutReconciliation(id, operator);
            var request = refundRequest(RefundChannel.CASH_AT_COUNTER);
            request.setExpectedRefundAmount(Math.abs(quote.getDeltaAmount()) + 1);
            request.setPaymentRevision(quote.getPaymentRevision());
            assertThrows(AppException.class, () -> reservationService.requestCheckoutRefund(id, request));
            assertTrue(paymentRefundRepository.findByReservationId(id).isEmpty());
        }
    }

    private record DepositStay(Long id, Room room) {}

    private DepositStay checkedInStayWithDeposit() {
        RoomType roomType = IntegrationPricingFixture.persist(
                roomTypeRepository,
                roomRateProfileRepository,
                stayPolicyVersionRepository,
                RoomType.builder()
                        .typeName("Early checkout " + suffix())
                        .description("Deterministic early-checkout refund scenario")
                        .maxGuests(2)
                        .build(),
                120,
                100_000,
                10_000,
                170_000,
                300_000);
        Room room = room(roomType);
        User customer = customer();
        LocalDateTime quoteCheckIn = LocalDateTime.now()
                .plusDays(1)
                .withHour(10)
                .withMinute(0)
                .withSecond(0)
                .withNano(0);
        ReservationResponse created = reservationService.createReservation(
                customer,
                onlineRequest(
                        roomType,
                        1,
                        1,
                        quoteCheckIn,
                        quoteCheckIn.plusHours(3)));
        Reservation reservation = reservationRepository.findById(created.getId())
                .orElseThrow();
        successfulPayment(
                reservation,
                depositAmount(reservation),
                PaymentPurpose.DEPOSIT);
        reloadPersistenceContext();
        reservationService.convertHoldsAfterPayment(reservation.getId());
        reloadPersistenceContext();
        reservationService.confirmReservation(reservation.getId());
        reloadPersistenceContext();
        reservation = reservationRepository.findById(created.getId()).orElseThrow();
        LocalDateTime operationalCheckIn = LocalDateTime.now().plusSeconds(5);
        reservation.setCheckIn(operationalCheckIn);
        reservation.setCheckOut(operationalCheckIn.plusHours(3));
        reservationRepository.save(reservation);
        reloadPersistenceContext();
        reservationService.checkIn(
                reservation.getId(),
                List.of(assignment(room.getId(), "Khách trả sớm")));

        reloadPersistenceContext();
        return new DepositStay(reservation.getId(), room);
    }

    private void verifyEarlyCheckoutReductionIsRefundedBeforeCheckoutPersistsActualUsagePrice() {
        var stay = checkedInStayWithDeposit();
        Long reservationId = stay.id();
        Room room = stay.room();
        Reservation reservation = reservationRepository.findById(reservationId).orElseThrow();
        long alreadyPaid = paymentTransactionRepository.findByReservationId(reservationId)
                .stream()
                .filter(transaction -> transaction.getStatus() == PaymentStatus.SUCCESS)
                .mapToLong(PaymentTransaction::getAmount)
                .sum();
        long committedTotal = reservation.getTotalAmount().longValue();
        if (committedTotal > alreadyPaid) {
            successfulPayment(
                    reservation,
                    committedTotal - alreadyPaid,
                    PaymentPurpose.FINAL_PAYMENT);
        }
        reloadPersistenceContext();

        User staff = userRepository.save(staff());
        openCashierShift(staff);
        FinalPaymentResponse settlement = reservationService.calculateFinalPayment(
                reservationId, staff);
        assertTrue(settlement.getRefundableAmount() > 0L,
                "Trả sớm phải tạo đúng khoản thu thừa cần hoàn");
        long actualUsageTotal = settlement.getTotalAmount();
        long refundAmount = settlement.getRefundableAmount();

        reservationService.requestCheckoutRefund(
                reservationId,
                refundRequest(RefundChannel.CASH_AT_COUNTER));
        reloadPersistenceContext();
        PaymentRefund pending = paymentRefundRepository.findByReservationId(reservationId)
                .stream()
                .filter(refund -> refund.getStatus() == RefundStatus.REQUESTED)
                .findFirst()
                .orElseThrow();
        assertEquals(refundAmount, pending.getAmount());
        assertThrows(RuntimeException.class,
                () -> reservationService.checkOut(reservationId),
                "Không được checkout khi khoản hoàn trả sớm chưa giao cho khách");

        CashRefundCompleteRequest complete = new CashRefundCompleteRequest();
        complete.setConfirmed(true);
        fundRefundDrawer(staff, pending.getAmount());
        complete.setScreen("nt4-test-unique-page-012345678901234");
        complete.setVersion(paymentRefundService.beginCashPayout(pending.getId(), new com.hotel.backend.dto.request.CashDeskRequest(pending.getVersion(), "nt4-test-unique-page-012345678901234", null, false, null, cashierShiftService.current(staff).id()), staff).getRefundVersion());
        paymentRefundService.completeCashAtCounter(pending.getId(), complete, staff);
        ReservationResponse checkedOut = reservationService.checkOut(reservationId);

        assertEquals(ReservationStatus.CHECKED_OUT, checkedOut.getStatus());
        Reservation persisted = reservationRepository.findById(reservationId).orElseThrow();
        assertEquals(BigDecimal.valueOf(actualUsageTotal).setScale(2),
                persisted.getTotalAmount());
        assertEquals(BigDecimal.valueOf(refundAmount).setScale(2),
                persisted.getEarlyCheckoutAdjustment());
        assertEquals(RoomStatus.AVAILABLE,
                roomRepository.findById(room.getId()).orElseThrow().getStatus());
    }

    private MockedStatic<LocalDateTime> freezeAtDaytime() {
        LocalDateTime frozenNow = LocalDateTime.of(2026, 8, 10, 15, 0);
        MockedStatic<LocalDateTime> mocked = Mockito.mockStatic(
                LocalDateTime.class,
                Mockito.CALLS_REAL_METHODS);
        mocked.when(LocalDateTime::now).thenReturn(frozenNow);
        return mocked;
    }

    /**
     * Khoản thu tiền mặt thừa phải chờ khách cung cấp tài khoản, sau đó staff
     * xác nhận mã chuyển khoản thực tế trước khi checkout.
     */
    @Test
    void checkoutCashOverpaymentUsesManualBankTransferWorkflow() {
        RoomType roomType = roomType(2);
        Room room = room(roomType);
        User customer = customer();
        Reservation reservation = confirmedReservation(customer, roomType, 1, 1);
        reservationService.checkIn(reservation.getId(), List.of(assignment(room.getId(), "Khách chính")));

        Long reservationId = reservation.getId();
        FinalPaymentResponse beforeCash = reservationService.calculateFinalPayment(reservationId, staff());
        assertEquals(0L, beforeCash.getRefundableAmount());
        reloadPersistenceContext();
        reservation = reservationRepository.findById(reservationId).orElseThrow();
        long cashOverpayment = Math.max(0L, beforeCash.getRemainingAmount()) + 10_000L;
        PaymentTransaction cashPayment = paymentTransactionRepository.save(PaymentTransaction.builder()
                .reservation(reservation)
                .txnRef("CASH-OVERPAY-" + suffix())
                .provider(PaymentProvider.CASH)
                .purpose(PaymentPurpose.FINAL_PAYMENT)
                .status(PaymentStatus.SUCCESS)
                .amount(cashOverpayment)
                .currency("VND")
                .paidAt(LocalDateTime.now())
                .message("Thanh toán tiền mặt thừa trong kịch bản đối soát")
                .build());
        entityManager.flush();
        String cashPaymentId = cashPayment.getId();
        reloadPersistenceContext();

        FinalPaymentResponse settlement = reservationService.calculateFinalPayment(reservationId, staff());
        assertEquals(10_000L, settlement.getRefundableAmount());
        reservationService.requestCheckoutRefund(reservationId,
                refundRequest(RefundChannel.MANUAL_BANK_TRANSFER));
        reloadPersistenceContext();

        PaymentRefund pending = paymentRefundRepository.findByReservationId(reservationId).stream()
                .filter(refund -> refund.getPaymentTransaction().getId().equals(cashPaymentId))
                .findFirst()
                .orElseThrow();
        assertEquals(RefundChannel.MANUAL_BANK_TRANSFER, pending.getChannel());
        assertEquals(RefundStatus.AWAITING_CUSTOMER_INFO, pending.getStatus());
        assertEquals(10_000L, pending.getAmount());
        assertEquals(PaymentStatus.REFUND_PENDING,
                paymentTransactionRepository.findById(cashPaymentId).orElseThrow().getStatus());

        RefundRecipientRequest recipientRequest = new RefundRecipientRequest();
        // Legacy frontend aliases are normalized to VietQR's official code.
        recipientRequest.setBankCode("CTG");
        recipientRequest.setBankName("VietinBank");
        recipientRequest.setAccountNumber("012345678901");
        recipientRequest.setAccountHolderName("CUSTOMER TEST");
        var recipientResponse = refundRecipientService.submit(
                reservationId, recipientRequest, customer, null);
        assertEquals(RefundRecipientStatus.SUBMITTED, recipientResponse.getStatus());
        reloadPersistenceContext();

        PaymentRefund ready = paymentRefundRepository.findById(pending.getId()).orElseThrow();
        assertEquals(RefundStatus.REQUESTED, ready.getStatus());
        assertNotNull(ready.getRecipient());
        var beforePayout = paymentRefundService.getManualDetails(ready.getId());
        assertTrue(beforePayout.isPayoutStartRequired());
        assertNull(beforePayout.getRefundQrCodeUrl());
        var manualDetails = paymentRefundService.beginBankPayout(ready.getId(), beforePayout.getRefundVersion(), bankOperator());
        assertEquals("012345678901", manualDetails.getAccountNumber());
        assertEquals("CUSTOMER TEST", manualDetails.getAccountHolderName());
        assertEquals("ICB", manualDetails.getBankCode());
        assertNotNull(manualDetails.getRefundQrCodeUrl());
        assertTrue(manualDetails.getRefundQrCodeUrl().startsWith("https://vietqr.app/img?"));
        assertTrue(manualDetails.getRefundQrCodeUrl().contains("bank=ICB"));
        assertTrue(manualDetails.getRefundQrCodeUrl().contains("amount=10000"));
        assertTrue(manualDetails.getRefundQrCodeUrl().contains("des=SEVQR%20HOAN%20"));
        assertTrue(manualDetails.getTransferContent().startsWith("SEVQR HOAN "));

        ManualRefundCompleteRequest completeRequest = new ManualRefundCompleteRequest();
        completeRequest.setRecipientId(manualDetails.getRecipientId());
        completeRequest.setRecipientVersion(manualDetails.getRecipientVersion());
        completeRequest.setTransferredAt(LocalDateTime.now());
        completeRequest.setFallbackReason("Không nhận được webhook SePay sau thời gian chờ");
        User refundStaff = userRepository.save(staff());
        String readyRefundId = ready.getId();

        ready.setManualFallbackAvailableAtUtc(Instant.now().minusSeconds(30));
        paymentRefundRepository.saveAndFlush(ready);
        assertFalse(paymentRefundService.getManualDetails(readyRefundId).isFallbackAvailable());
        User refundAdmin = userRepository.save(admin());
        var proof = refundReceipt(refundStaff);
        assertThrows(AppException.class,
                () -> paymentRefundService.completeManualTransfer(readyRefundId, completeRequest, refundStaff));
        assertThrows(AppException.class,
                () -> paymentRefundService.completeManualTransfer(readyRefundId, completeRequest, refundAdmin));
        ManualRefundFallbackOpenRequest openFallback = new ManualRefundFallbackOpenRequest();
        openFallback.setReason("Admin xác minh ngân hàng không gửi webhook");
        assertThrows(AccessDeniedException.class, () -> paymentRefundService.openManualFallback(readyRefundId, openFallback, refundStaff));
        assertNotNull(paymentRefundService.openManualFallback(readyRefundId, openFallback, refundAdmin).getManualFallbackOpenedAtUtc());
        assertThrows(AppException.class,
                () -> paymentRefundService.completeManualTransfer(readyRefundId, completeRequest, refundStaff));
        assertThrows(AppException.class,
                () -> paymentRefundService.completeManualTransfer(readyRefundId, completeRequest, refundAdmin));
        paymentRefundService.attachManualTransferProof(readyRefundId, proof.getId(), refundStaff);
        completeRequest.setProofAssetId(proof.getId());
        paymentRefundService.completeManualTransfer(readyRefundId, completeRequest, refundStaff);
        reloadPersistenceContext();

        PaymentRefund completed = paymentRefundRepository.findById(ready.getId()).orElseThrow();
        assertEquals(RefundStatus.SUCCEEDED, completed.getStatus());
        assertEquals(RefundChannel.MANUAL_BANK_TRANSFER, completed.getChannel());
        assertNull(completed.getManualTransferReference());
        assertNull(completed.getProviderRefundTxnId());
        assertEquals(proof.getId(), completed.getProofAsset().getId());
        assertEquals(RefundCompletionMethod.MANUAL_FALLBACK, completed.getCompletionMethod());
        assertEquals(RefundRecipientStatus.VERIFIED, completed.getRecipient().getStatus());
        assertNotNull(completed.getRecipient().getVerifiedAt());

        // Response của chính khách chỉ công khai số tiền, trạng thái và URL
        // minh chứng; không đưa số tài khoản hoặc mã giao dịch ngân hàng ra ngoài.
        ReservationResponse customerView = reservationService.getReservation(reservationId, customer, null);
        assertEquals(1, customerView.getRefunds().size());
        assertEquals(proof.receiptPath(), customerView.getRefunds().get(0).getProofImageUrl());
        assertEquals(RefundStatus.SUCCEEDED, customerView.getRefunds().get(0).getStatus());
        PaymentTransaction refundedCash = paymentTransactionRepository.findById(cashPaymentId).orElseThrow();
        assertEquals(PaymentProvider.CASH, refundedCash.getRefundProvider());
        // Chỉ 10.000đ tiền thừa được hoàn: payment vẫn là khoản thu
        // hợp lệ cho reservation, không được đánh dấu đã hoàn toàn bộ.
        assertEquals(PaymentStatus.SUCCESS, refundedCash.getStatus());
        assertEquals(10_000L, refundedCash.getRefundAmount());
        assertNull(refundedCash.getRefundCompletedAt());
        assertEquals(ReservationStatus.CHECKED_OUT,
                reservationService.checkOut(reservationId).getStatus());
    }

    @Test
    void noShowCannotBeMarkedOnArrivalDay() {
        Reservation reservation = directConfirmedReservation(LocalDateTime.now().minusHours(1));

        assertThrows(RuntimeException.class,
                () -> reservationService.markNoShow(reservation.getId()));
    }

    @Test
    void noShowCanBeMarkedAfterArrivalDay() {
        Reservation reservation = directConfirmedReservation(LocalDateTime.now().minusDays(1));

        assertEquals(ReservationStatus.NO_SHOW,
                reservationService.markNoShow(reservation.getId()).getStatus());
    }

    @Test
    void noShowCanBeMarkedOnArrivalDayAfterConfiguredGracePeriod() {
        Reservation reservation = directConfirmedReservation(LocalDateTime.now().minusHours(7));

        assertEquals(ReservationStatus.NO_SHOW,
                reservationService.markNoShow(reservation.getId()).getStatus());
    }

    @Test
    void noShowRejectsCorruptConfirmedReservationThatAlreadyHasActualCheckIn() {
        Reservation reservation = directConfirmedReservation(LocalDateTime.now().minusDays(1));
        reservation.setActualCheckIn(LocalDateTime.now().minusHours(20));
        reservationRepository.saveAndFlush(reservation);

        assertThrows(RuntimeException.class,
                () -> reservationService.markNoShow(reservation.getId()));
        assertEquals(ReservationStatus.CONFIRMED,
                reservationRepository.findById(reservation.getId()).orElseThrow().getStatus());
    }

    @Test
    void anotherCustomerCannotReadReservation() {
        RoomType roomType = roomType(2);
        room(roomType);
        ReservationResponse created = createOnline(customer(), roomType, 1, 1);

        assertThrows(RuntimeException.class,
                () -> reservationService.getReservation(created.getId(), customer(), null));
    }

    @Test
    void invoiceIsUnavailableBeforeCheckout() {
        RoomType roomType = roomType(2);
        room(roomType);
        Reservation reservation = confirmedReservation(customer(), roomType, 1, 1);

        assertThrows(RuntimeException.class,
                () -> reservationService.getInvoice(reservation.getId(), staff()));
    }

    @Test
    void expiredUnpaidHoldCancelsPaymentSession() {
        RoomType roomType = roomType(2);
        room(roomType);
        ReservationResponse created = createOnline(customer(), roomType, 1, 1);
        reservationService.activatePaymentHolds(created.getId(), PaymentUtil.hotelNow().plusMinutes(5));
        RoomHold hold = holdOf(created.getId());
        hold.setExpiresAt(PaymentUtil.hotelNow().minusSeconds(1));
        roomHoldRepository.save(hold);
        entityManager.flush();
        entityManager.clear();

        roomHoldExpiryScheduler.expireHolds();
        entityManager.flush();
        entityManager.clear();

        assertEquals(HoldStatus.EXPIRED, holdOf(created.getId()).getStatus());
        assertEquals(ReservationStatus.CANCELLED,
                reservationRepository.findById(created.getId()).orElseThrow().getStatus());
    }

    /**
     * Regression: once a successful payment callback wins the reservation lock,
     * the expiry scheduler must not overwrite the converted hold or cancel the
     * paid DRAFT reservation, even when the original expiry instant has passed.
     */
    @Test
    void paidAndConvertedReservationIsNotExpiredByScheduler() {
        RoomType roomType = roomType(2);
        room(roomType);
        ReservationResponse created = createOnline(customer(), roomType, 1, 1);
        Reservation reservation = reservationRepository.findById(created.getId()).orElseThrow();
        reservationService.activatePaymentHolds(created.getId(), PaymentUtil.hotelNow().plusMinutes(5));
        RoomHold hold = holdOf(created.getId());
        successfulPayment(reservation, depositAmount(reservation), PaymentPurpose.DEPOSIT);
        reloadPersistenceContext();

        reservationService.convertHoldsAfterPayment(reservation.getId());
        RoomHold converted = holdOf(created.getId());
        converted.setExpiresAt(PaymentUtil.hotelNow().minusSeconds(1));
        roomHoldRepository.save(converted);
        roomHoldExpiryScheduler.expireHolds();
        reloadPersistenceContext();

        assertEquals(ReservationStatus.DRAFT,
                reservationRepository.findById(reservation.getId()).orElseThrow().getStatus());
        assertEquals(HoldStatus.CONVERTED, holdOf(reservation.getId()).getStatus());
    }

    @Test
    void pricingV2InventoryProtectionBlocksAvailabilityAfterDisplayedCheckout() {
        RoomType roomType = roomType(2);
        room(roomType);
        Reservation reservation =
                confirmedReservation(customer(), roomType, 1, 1);
        LocalDateTime displayedCheckout = reservation.getCheckOut();
        LocalDateTime protectedUntil = displayedCheckout.plusHours(2);
        reservation.setPricingVersion(PricingAlgorithmVersion.MOTEL_PACKAGE_V2);
        reservation.setInventoryProtectedUntil(protectedUntil);
        reservationRepository.saveAndFlush(reservation);
        entityManager.clear();

        assertEquals(1, booked(
                roomType.getId(), null,
                displayedCheckout.plusMinutes(30),
                protectedUntil.minusMinutes(30), LocalDateTime.now()));
        assertEquals(0, booked(
                roomType.getId(), null,
                protectedUntil,
                protectedUntil.plusHours(1), LocalDateTime.now()));
    }

    @Test
    void newReservationsAlwaysPersistPricingV2InventoryProtection() {
        RoomType roomType = roomType(2);
        room(roomType);
        Reservation reservation =
                confirmedReservation(customer(), roomType, 1, 1);
        LocalDateTime displayedCheckout = reservation.getCheckOut();

        assertEquals(PricingAlgorithmVersion.MOTEL_PACKAGE_V2,
                reservation.getPricingVersion());
        assertNotNull(reservation.getInventoryProtectedUntil());
        assertFalse(reservation.getInventoryProtectedUntil()
                .isBefore(displayedCheckout));
    }

    @Test
    void qrHoldUsesPricingV2InventoryProtectionWhenCompetingStayStartsLater() {
        RoomType roomType = roomType(2);
        room(roomType);
        LocalDateTime firstCheckIn = LocalDateTime.now().plusDays(1);
        LocalDateTime firstCheckout = firstCheckIn.plusHours(2);
        LocalDateTime protectedUntil = firstCheckout.plusHours(2);

        ReservationResponse first = reservationService.createReservation(
                customer(),
                onlineRequest(roomType, 1, 1, firstCheckIn, firstCheckout));
        Reservation firstReservation =
                reservationRepository.findById(first.getId()).orElseThrow();
        firstReservation.setPricingVersion(
                PricingAlgorithmVersion.MOTEL_PACKAGE_V2);
        firstReservation.setInventoryProtectedUntil(protectedUntil);
        reservationRepository.saveAndFlush(firstReservation);

        ReservationResponse later = reservationService.createReservation(
                customer(),
                onlineRequest(
                        roomType,
                        1,
                        1,
                        firstCheckout.plusMinutes(30),
                        protectedUntil.plusHours(1)));

        reservationService.activatePaymentHolds(
                first.getId(), PaymentUtil.hotelNow().plusMinutes(5));
        assertThrows(
                RuntimeException.class,
                () -> reservationService.activatePaymentHolds(
                        later.getId(), PaymentUtil.hotelNow().plusMinutes(5)));
    }

    private ReservationResponse createOnline(User customer, RoomType roomType, int quantity, int guests) {
        LocalDateTime checkIn = LocalDateTime.now().plusMinutes(30);
        return reservationService.createReservation(
                customer,
                onlineRequest(roomType, quantity, guests, checkIn, checkIn.plusHours(3)));
    }

    private Reservation confirmedReservation(User customer, RoomType roomType, int quantity, int guests) {
        ReservationResponse created = createOnline(customer, roomType, quantity, guests);
        Reservation reservation = reservationRepository.findById(created.getId()).orElseThrow();
        successfulPayment(reservation, depositAmount(reservation), PaymentPurpose.DEPOSIT);
        reloadPersistenceContext();
        reservationService.convertHoldsAfterPayment(reservation.getId());
        reloadPersistenceContext();
        reservationService.confirmReservation(reservation.getId());
        reloadPersistenceContext();
        return reservationRepository.findById(reservation.getId()).orElseThrow();
    }

    private CreateReservationRequest onlineRequest(
            RoomType roomType, int quantity, int guests,
            LocalDateTime checkIn, LocalDateTime checkOut) {
        String suffix = suffix();
        return CreateReservationRequest.builder()
                .customer(CustomerProfileRequest.builder()
                        .fullName("Khách " + suffix)
                        .phone(uniquePhone())
                        .email("guest-" + suffix + "@example.com")
                        .build())
                .checkIn(checkIn)
                .checkOut(checkOut)
                .guestCount(guests)
                .roomTypes(List.of(RoomTypeItemRequest.builder()
                        .roomTypeId(roomType.getId()).quantity(quantity).build()))
                .build();
    }

    private Reservation directConfirmedReservation(LocalDateTime checkIn) {
        CustomerProfile profile = customerProfileRepository.save(CustomerProfile.builder()
                .fullName("Khách no-show " + suffix())
                .phone(uniquePhone())
                .email(uniqueEmail())
                .source(CustomerProfileSource.ONLINE)
                .build());
        return reservationRepository.save(Reservation.builder()
                .reservationCode("RES-TEST-" + suffix())
                .customerProfile(profile)
                .checkIn(checkIn)
                .checkOut(checkIn.plusHours(3))
                .guestCount(1)
                .totalAmount(BigDecimal.valueOf(100_000))
                .status(ReservationStatus.CONFIRMED)
                .build());
    }

    private PaymentTransaction successfulPayment(
            Reservation reservation, long amount, PaymentPurpose purpose) {
        if (purpose == PaymentPurpose.DEPOSIT
                && reservation.getStatus() == ReservationStatus.PAYMENT_PENDING
                && holdOfOrNull(reservation.getId()) == null) {
            reservationService.activatePaymentHolds(
                    reservation.getId(), PaymentUtil.hotelNow().plusMinutes(5));
        }
        return paymentTransactionRepository.save(PaymentTransaction.builder()
                .reservation(reservation)
                .txnRef("TEST-" + suffix())
                .provider(PaymentProvider.SEPAY)
                .purpose(purpose)
                .status(PaymentStatus.SUCCESS)
                .amount(amount)
                .currency("VND")
                .paidAt(LocalDateTime.now())
                .build());
    }

    private long depositAmount(Reservation reservation) {
        return reservation.getTotalAmount()
                .multiply(BigDecimal.valueOf(0.5))
                .setScale(0, RoundingMode.CEILING)
                .longValueExact();
    }

    private RoomType roomType(int maxGuests) {
        return IntegrationPricingFixture.persist(
                roomTypeRepository,
                roomRateProfileRepository,
                stayPolicyVersionRepository,
                RoomType.builder()
                .typeName("Scenario " + suffix())
                .description("Reservation scenario test")
                .maxGuests(maxGuests)
                .build(),
                120,
                100_000,
                10_000);
    }

    private Room room(RoomType roomType) {
        return roomRepository.save(Room.builder()
                .roomName("TEST-" + suffix())
                .roomType(roomType)
                .floor(1)
                .status(RoomStatus.AVAILABLE)
                .cleaningStatus(CleaningStatus.CLEAN)
                .build());
    }

    @Autowired com.hotel.backend.service.UserService profileUsers;
    @Autowired com.hotel.backend.service.CustomerProfileClaimService claims;

    @Test
    void oldSessionCannotRestoreEmailOrRoleChangedWhileEditing() {
        User current = customer();
        User stale = staff();
        stale.setId(current.getId());
        current.invalidateSessions();
        userRepository.saveAndFlush(current);
        var edit = new com.hotel.backend.dto.request.UserUpdateRequest();
        edit.setFullName(current.getFullName());
        edit.setUsername(current.getUsername());
        edit.setPhone(current.getPhone());
        edit.setEmail(stale.getEmail());
        String expectedEmail = current.getEmail();
        var controller = new com.hotel.backend.controller.UserController(profileUsers);
        assertThrows(org.springframework.security.access.AccessDeniedException.class,
                () -> controller.updateUser(current.getId(), edit, stale));
        assertEquals(UserType.CUSTOMER, current.getType());
        assertEquals(expectedEmail, current.getEmail());
    }

    @Test
    void editedEmailRequiresFreshProofBeforeMatchingGuestHistory() {
        User u = customer();
        u.setEmailVerified(true);
        u.setVerificationCode("old-proof");
        u.setPasswordResetTokenHash("old-reset");
        u.setPasswordResetExpiresAt(LocalDateTime.now().plusHours(1));
        String replacement = "new-" + suffix() + "@example.invalid";
        var own = customerProfileRepository.save(CustomerProfile.builder().fullName("Own").linkedUser(u)
                .email(u.getEmail()).phone(u.getPhone()).source(CustomerProfileSource.ONLINE).build());
        var foreign = customerProfileRepository.save(CustomerProfile.builder().fullName("Other")
                .email(replacement).phone(uniquePhone()).source(CustomerProfileSource.ONLINE).build());
        long previous = u.getSecurityVersion();
        var operator = admin();
        operator.setPassword("test");
        userRepository.saveAndFlush(operator);
        var edit = new com.hotel.backend.dto.request.UserUpdateRequest();
        edit.setFullName(u.getFullName());
        edit.setUsername(u.getUsername());
        edit.setPhone(u.getPhone());
        edit.setEmail(u.getEmail().toUpperCase(java.util.Locale.ROOT));
        profileUsers.update(edit, u.getId(), operator);
        assertTrue(u.isEmailVerified());
        assertEquals(previous, u.getSecurityVersion());
        edit.setEmail(replacement);
        profileUsers.update(edit, u.getId(), operator);
        claims.claimForVerifiedUser(u.getId());
        reloadPersistenceContext();
        var after = userRepository.findById(u.getId()).orElseThrow();
        assertFalse(after.isEmailVerified());
        assertEquals(UserStatus.PENDING_VERIFICATION, after.getStatus());
        assertNull(after.getVerificationCode());
        assertNull(after.getPasswordResetTokenHash());
        assertNull(after.getPasswordResetExpiresAt());
        assertTrue(after.getSecurityVersion() > previous);
        assertNull(customerProfileRepository.findById(foreign.getId()).orElseThrow().getLinkedUser());
        assertEquals(replacement, customerProfileRepository.findById(own.getId()).orElseThrow().getEmail());
        after.setVerificationCode(com.hotel.backend.util.SecurityTokenHasher.sha256("fresh"));
        after.setVerificationExpiresAt(LocalDateTime.now().plusHours(1));
        userRepository.saveAndFlush(after);
        profileUsers.verifyEmail("fresh");
        claims.claimForVerifiedUser(after.getId());
        reloadPersistenceContext();
        assertEquals(after.getId(), customerProfileRepository.findById(foreign.getId()).orElseThrow().getLinkedUser().getId());
    }

    private User customer() {
        String suffix = suffix();
        return userRepository.save(User.builder()
                .fullName("Customer " + suffix)
                .username("customer-" + suffix)
                .email("customer-" + suffix + "@example.com")
                .phone(uniquePhone())
                .password("test")
                .type(UserType.CUSTOMER)
                .status(UserStatus.ACTIVE)
                .build());
    }

    private User payoutOperator;

    private User bankOperator() {
        if (payoutOperator == null) payoutOperator = userRepository.save(staff());
        return payoutOperator;
    }

    private User staff() {
        String suffix = suffix();
        return User.builder()
                .fullName("Staff " + suffix)
                .username("staff-" + suffix)
                .email("staff-" + suffix + "@example.com")
                .phone(uniquePhone())
                .type(UserType.STAFF)
                .status(UserStatus.ACTIVE)
                .build();
    }

    private User admin() {
        String suffix = suffix();
        return User.builder()
                .fullName("Admin " + suffix)
                .username("admin-" + suffix)
                .email("admin-" + suffix + "@example.com")
                .phone(uniquePhone())
                .type(UserType.ADMIN)
                .status(UserStatus.ACTIVE)
                .build();
    }

    private void openCashierShift(User staff) {
        OpenCashierShiftRequest request = new OpenCashierShiftRequest();
        request.setOpeningCashAmount(BigDecimal.valueOf(500_000L));
        request.setNote("Ca kiểm thử scenario");
        cashierShiftService.open(request, staff);
    }

    private AssignRoomRequest assignment(Long roomId, String guestName) {
        return assignment(roomId, new String[]{guestName});
    }

    private AssignRoomRequest assignment(Long roomId, String... guestNames) {
        List<GuestRequest> guests = java.util.stream.IntStream.range(0, guestNames.length)
                .mapToObj(index -> GuestRequest.builder()
                        .fullName(guestNames[index])
                        .isPrimary(index == 0)
                        .build())
                .toList();
        return AssignRoomRequest.builder()
                .roomId(roomId)
                .guests(guests)
                .build();
    }

    private CancelReservationRequest cancellation(String reason, boolean refund) {
        RefundRecipientRequest recipient = new RefundRecipientRequest();
        recipient.setBankCode("NCB");
        recipient.setBankName("National Citizen Bank");
        recipient.setAccountNumber("012345678901");
        recipient.setAccountHolderName("CUSTOMER TEST");
        return CancelReservationRequest.builder()
                .cancellationReason(reason)
                .refundPayment(refund)
                .refundChannel(refund ? RefundChannel.MANUAL_BANK_TRANSFER : null)
                .refundRecipient(recipient)
                .build();
    }

    private ReservationRefundRequest refundRequest(RefundChannel channel) {
        ReservationRefundRequest request = new ReservationRefundRequest();
        request.setRefundChannel(channel);
        return request;
    }

    private RoomHold holdOf(Long reservationId) {
        RoomHold hold = holdOfOrNull(reservationId);
        assertNotNull(hold, "Expected reservation to have a room hold");
        return hold;
    }

    private int booked(Long typeId, Long excludeId, LocalDateTime start, LocalDateTime end, LocalDateTime now) {
        return roomInventory.demand(start, Map.of(typeId, end), excludeId, now)
                .getOrDefault(typeId, RoomInventoryService.Demand.NONE).booked();
    }

    private int availableFor(RoomType type, LocalDateTime arrival, LocalDateTime departure) {
        return reservationService.checkAvailability(arrival, departure).stream()
                .filter(item -> item.getRoomTypeId().equals(type.getId())).findFirst().orElseThrow().getAvailableRooms();
    }

    private MediaAsset refundReceipt(User operator) {
        String path = "refund_proofs/test-" + suffix() + ".webp";
        return mediaAssetRepository.save(MediaAsset.builder()
                .url("/uploads/" + path).objectKey(path).purpose(UploadFolder.REFUND_PROOFS)
                .status(MediaAssetStatus.TEMPORARY).contentType("image/webp").fileSize(24000L)
                .width(1200).height(900).uploadedByUserId(operator.getId()).build());
    }

    private void reloadPersistenceContext() {
        entityManager.flush();
        entityManager.clear();
    }

    private RoomHold holdOfOrNull(Long reservationId) {
        return roomHoldRepository.findAll().stream()
                .filter(hold -> hold.getReservationRoomType().getReservation().getId().equals(reservationId))
                .findFirst()
                .orElse(null);
    }

    private String uniqueEmail() {
        return "guest-" + suffix() + "@example.com";
    }

    private String suffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private void fundRefundDrawer(User cashier, long amount) {
        var manager = admin();
        manager = userRepository.save(manager);
        var in = new com.hotel.backend.dto.request.CashMovementRequest();
        in.setAmount(java.math.BigDecimal.valueOf(amount));
        in.setReason("Simulated cash from safe");
        in.setExternalHandoverConfirmed(true);
        String ref = "QA-" + java.util.UUID.randomUUID();
        in.setFundingReference(ref);
        cashierShiftService.addCashIn(cashierShiftService.current(cashier).id(), in, ref, manager);
    }
}
