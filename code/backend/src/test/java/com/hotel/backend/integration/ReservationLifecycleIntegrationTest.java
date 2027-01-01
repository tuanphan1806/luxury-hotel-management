package com.hotel.backend.integration;

import com.hotel.backend.constant.*;
import com.hotel.backend.dto.request.*;
import com.hotel.backend.dto.response.ReservationInvoiceResponse;
import com.hotel.backend.dto.response.ReservationResponse;
import com.hotel.backend.dto.response.ReservationRoomResponse;
import com.hotel.backend.entity.PaymentTransaction;
import com.hotel.backend.entity.Reservation;
import com.hotel.backend.entity.Room;
import com.hotel.backend.entity.RoomType;
import com.hotel.backend.entity.User;
import com.hotel.backend.repository.*;
import com.hotel.backend.service.PaymentService;
import com.hotel.backend.service.PaymentRefundService;
import com.hotel.backend.service.ReservationService;
import com.hotel.backend.service.RoomService;
import com.hotel.backend.service.OperationsDashboardService;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.service.CashierShiftService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import com.hotel.backend.util.PaymentUtil;
import java.time.LocalDateTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "hotel.pricing.engine-v2-enabled=true",
        "hotel.pricing.engine-v2-room-type-codes=*"
})
@ActiveProfiles("test")
class ReservationLifecycleIntegrationTest {

    @Autowired ReservationService reservationService;
    @Autowired PaymentService paymentService;
    @Autowired PaymentRefundService paymentRefundService;
    @Autowired RoomTypeRepository roomTypeRepository;
    @Autowired RoomRateProfileRepository roomRateProfileRepository;
    @Autowired StayPolicyVersionRepository stayPolicyVersionRepository;
    @Autowired RoomRepository roomRepository;
    @Autowired RoomService roomService;
    @Autowired OperationsDashboardService dashboard;
    @Autowired ReservationRepository reservationRepository;
    @Autowired PaymentTransactionRepository paymentTransactionRepository;
    @Autowired PaymentRefundRepository paymentRefundRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired ReservationRoomRepository reservationRoomRepository;
    @Autowired RoomHoldRepository roomHoldRepository;
    @Autowired ReservationAuditLogRepository auditLogRepository;
    @Autowired UserRepository userRepository;
    @Autowired CashierShiftService cashierShiftService;
    @Autowired com.hotel.backend.service.ReservationCancellationService recovery;
    @Autowired com.hotel.backend.service.RefundRecipientService recipients;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void depositConfirmMultiRoomCheckInFeeFinalPaymentCheckoutAndInvoice() {
        RoomType roomType = pricedRoomType(RoomType.builder()
                .typeName("Integration Family")
                .description("Integration test room")
                .maxGuests(2)
                .build());
        Room room101 = roomRepository.save(readyRoom("IT-101", roomType));
        Room room102 = roomRepository.save(readyRoom("IT-102", roomType));

        LocalDateTime checkIn = LocalDateTime.now().plusMinutes(30);
        LocalDateTime checkOut = checkIn.plusHours(2);
        CreateReservationRequest createRequest = CreateReservationRequest.builder()
                .customer(CustomerProfileRequest.builder()
                        .fullName("Khách integration")
                        .phone("0900000001")
                        .email("integration@example.com")
                        .build())
                .checkIn(checkIn)
                .checkOut(checkOut)
                .guestCount(2)
                .roomTypes(List.of(RoomTypeItemRequest.builder()
                        .roomTypeId(roomType.getId()).quantity(2).build()))
                .build();

        User customer = userRepository.save(User.builder().fullName("Khách integration")
                .username("integration-customer").email("integration@example.com")
                .phone("0900000001").password("test")
                .type(UserType.CUSTOMER).status(UserStatus.ACTIVE).build());
        ReservationResponse created = reservationService.createReservation(customer, createRequest);
        assertEquals(ReservationStatus.PAYMENT_PENDING, created.getStatus());
        assertTrue(reservationService.getMyReservations(customer).isEmpty(),
                "PAYMENT_PENDING must not appear as a booking in My Booking");

        var reservation = reservationRepository.findById(created.getId()).orElseThrow();
        reservationService.activatePaymentHolds(reservation.getId(), PaymentUtil.hotelNow().plusMinutes(5));
        long deposit = reservation.getTotalAmount().multiply(BigDecimal.valueOf(0.5)).longValue();
        paymentTransactionRepository.save(PaymentTransaction.builder()
                .reservation(reservation)
                .txnRef("IT-DEPOSIT-" + reservation.getId())
                .provider(PaymentProvider.SEPAY)
                .purpose(PaymentPurpose.DEPOSIT)
                .status(PaymentStatus.SUCCESS)
                .amount(deposit)
                .currency("VND")
                .paidAt(LocalDateTime.now())
                .build());

        reservationService.convertHoldsAfterPayment(reservation.getId());
        assertEquals(1, reservationService.getMyReservations(customer).size());
        assertEquals(ReservationStatus.CONFIRMED,
                reservationService.confirmReservation(reservation.getId()).getStatus());

        List<AssignRoomRequest> assignments = List.of(
                assignment(room101.getId(), "Khách chính"),
                assignment(room102.getId(), "Khách đi cùng"));
        assertEquals(ReservationStatus.CHECKED_IN,
                reservationService.checkIn(reservation.getId(), assignments).getStatus());

        var feeRequest = quotedFee(reservation.getId());
        feeRequest.setAdditionalFee(5_000L);
        feeRequest.setReasonCode("INTEGRATION_TEST");
        feeRequest.setReason("Kiểm tra vòng đời checkout");
        reservationService.updateCheckoutAdditionalFee(reservation.getId(), feeRequest);

        User staff = userRepository.save(User.builder().fullName("Nhân viên integration")
                .username("integration-staff").email("integration-staff@example.com")
                .phone("0900000002").type(UserType.STAFF).status(UserStatus.ACTIVE).build());
        openCashierShift(staff);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(staff, null, staff.getAuthorities()));

        var settlement = reservationService.calculateFinalPayment(reservation.getId(), staff);
        assertTrue(settlement.getRemainingAmount() > 0,
                () -> "Expected remaining payment, settlement=" + settlement);

        PaymentRequest finalPayment = new PaymentRequest();
        finalPayment.setBookingId(reservation.getId());
        finalPayment.setExpectedAmount(settlement.getRemainingAmount());
        finalPayment.setPaymentRevision(reservationService.getCheckoutReconciliation(reservation.getId(), staff).getPaymentRevision());
        finalPayment.setProvider(PaymentProvider.CASH);
        finalPayment.setPurpose(PaymentPurpose.FINAL_PAYMENT);
        assertEquals(PaymentStatus.SUCCESS,
                paymentService.createCashPayment(finalPayment, new MockHttpServletRequest(), staff).getStatus());

        ReservationResponse checkedOut = reservationService.checkOut(reservation.getId());
        assertEquals(ReservationStatus.CHECKED_OUT, checkedOut.getStatus());

        long auditCountBeforeInvoice = auditLogRepository
                .findByReservationIdOrderByCreatedAtDesc(reservation.getId()).size();
        ReservationInvoiceResponse invoice = reservationService.getInvoice(reservation.getId(), staff);
        assertEquals(reservation.getReservationCode(), invoice.getReservationCode());
        assertEquals(2, invoice.getGuestCount());
        assertEquals(1, invoice.getRoomTypes().size());
        assertEquals(2, invoice.getRoomTypes().get(0).getQuantity());
        assertNotNull(invoice.getIssuedAtUtc());
        assertEquals(invoice.getRoomCharge(), invoice.getActualRoomCharge());
        assertEquals(invoice.getRefundedAmount(), invoice.getCompletedRefundAmount());
        assertEquals(invoice.getBalanceAmount(), invoice.getRemainingAmount());
        long auditCountAfterInvoice = auditLogRepository
                .findByReservationIdOrderByCreatedAtDesc(reservation.getId()).size();
        assertEquals(auditCountBeforeInvoice, auditCountAfterInvoice,
                "Mở hoặc in hóa đơn không được tạo thêm audit log vận hành");
        assertTrue(auditCountAfterInvoice >= 5);

        var current = roomService.getById(room101.getId());
        var stopped = roomService.setSellable(room101.getId(),
                new RoomSaleRequest(false, "Sửa lại tầng 1"), current.getVersion());
        assertFalse(stopped.isSellable());
        assertTrue(reservationRoomRepository.existsByRoomId(room101.getId()));
        assertThrows(AppException.class, () -> roomService.delete(room101.getId()));
        var reopened = roomService.setSellable(room101.getId(), new RoomSaleRequest(true, null), stopped.getVersion());
        assertEquals(current.getCleaningStatus(), reopened.getCleaningStatus());
        assertEquals(invoice.getIssuedAtUtc(), reservationService.getInvoice(reservation.getId(), staff).getIssuedAtUtc());
        assertTrue(reservationRoomRepository.existsByRoomId(room101.getId()));
    }

    @Test
    void oneReservationCanCheckInMultipleRoomTypesAndQuantities() {
        String suffix = shortSuffix();
        RoomType standard = pricedRoomType(RoomType.builder()
                .typeName("Standard multi " + suffix)
                .description("Multi type standard")
                .maxGuests(2)
                .build());
        RoomType suite = pricedRoomType(RoomType.builder()
                .typeName("Suite multi " + suffix)
                .description("Multi type suite")
                .maxGuests(3)
                .build());
        Room standardOne = roomRepository.save(readyRoom("MULTI-S-1-" + suffix, standard));
        Room standardTwo = roomRepository.save(readyRoom("MULTI-S-2-" + suffix, standard));
        Room suiteOne = roomRepository.save(readyRoom("MULTI-U-1-" + suffix, suite));
        User customer = customer("multi-type-" + suffix);
        LocalDateTime checkIn = LocalDateTime.now().plusMinutes(30);
        ReservationResponse created = reservationService.createReservation(customer,
                CreateReservationRequest.builder()
                        .customer(CustomerProfileRequest.builder()
                                .fullName(customer.getFullName())
                                .phone(customer.getPhone())
                                .email(customer.getEmail())
                                .build())
                        .checkIn(checkIn)
                        .checkOut(checkIn.plusHours(2))
                        .guestCount(3)
                        .roomTypes(List.of(
                                RoomTypeItemRequest.builder()
                                        .roomTypeId(standard.getId()).quantity(2).build(),
                                RoomTypeItemRequest.builder()
                                        .roomTypeId(suite.getId()).quantity(1).build()))
                        .build());
        Reservation reservation = reservationRepository.findById(created.getId()).orElseThrow();
        reservationService.activatePaymentHolds(
                reservation.getId(), PaymentUtil.hotelNow().plusMinutes(5));
        successfulPayment(reservation.getId(),
                reservation.getTotalAmount().multiply(BigDecimal.valueOf(0.5)).longValue(),
                PaymentPurpose.DEPOSIT, "MULTI-DEPOSIT-" + suffix);
        reservationService.convertHoldsAfterPayment(reservation.getId());
        reservationService.confirmReservation(reservation.getId());

        ReservationResponse checkedIn = reservationService.checkIn(reservation.getId(), List.of(
                assignment(standardOne.getId(), "Standard guest 1"),
                assignment(standardTwo.getId(), "Standard guest 2"),
                assignment(suiteOne.getId(), "Suite guest")));
        ReservationResponse checkedInDetail = reservationService.getReservation(
                reservation.getId(), customer, null);

        assertEquals(ReservationStatus.CHECKED_IN, checkedIn.getStatus());
        assertEquals(3, reservationRoomRepository.findAllByReservationId(reservation.getId()).stream()
                .filter(room -> room.getStatus() == AssignStatus.CHECKED_IN)
                .count());
        assertEquals(3, checkedInDetail.getRoomTypes().stream()
                .mapToInt(item -> item.getQuantity()).sum());
        assertEquals(2, checkedInDetail.getRoomTypes().size());
        assertEquals(3, checkedInDetail.getRooms().size());
        assertEquals(0,
                reservation.getTotalAmount().multiply(BigDecimal.valueOf(0.5))
                        .compareTo(checkedInDetail.getPaidAmount()));
        assertEquals(
                Set.of(standardOne.getRoomName(), standardTwo.getRoomName(), suiteOne.getRoomName()),
                checkedInDetail.getRooms().stream()
                        .map(ReservationRoomResponse::getRoomName)
                        .collect(Collectors.toSet()));
    }

    @Test
    void concurrentCheckoutFeeUpdatesAreSerializedWithoutLostTotals() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        RoomType roomType = pricedRoomType(RoomType.builder()
                .typeName("Concurrent " + suffix)
                .description("Concurrent checkout test")
                .maxGuests(2)
                .build());
        Room room = roomRepository.save(readyRoom("LOCK-" + suffix, roomType));
        User customer = userRepository.save(User.builder()
                .fullName("Concurrent customer")
                .username("concurrent-" + suffix)
                .email("concurrent-" + suffix + "@example.com")
                .phone("091" + Math.abs(suffix.hashCode() % 10_000_000))
                .password("test")
                .type(UserType.CUSTOMER)
                .status(UserStatus.ACTIVE)
                .build());
        LocalDateTime checkIn = LocalDateTime.now().plusMinutes(30);
        ReservationResponse created = reservationService.createReservation(customer,
                CreateReservationRequest.builder()
                        .customer(CustomerProfileRequest.builder()
                                .fullName(customer.getFullName())
                                .phone(customer.getPhone())
                                .email(customer.getEmail())
                                .build())
                        .checkIn(checkIn)
                        .checkOut(checkIn.plusHours(2))
                        .guestCount(1)
                        .roomTypes(List.of(RoomTypeItemRequest.builder()
                                .roomTypeId(roomType.getId()).quantity(1).build()))
                        .build());
        var reservation = reservationRepository.findById(created.getId()).orElseThrow();
        reservationService.activatePaymentHolds(reservation.getId(), PaymentUtil.hotelNow().plusMinutes(5));
        paymentTransactionRepository.save(PaymentTransaction.builder()
                .reservation(reservation)
                .txnRef("LOCK-DEPOSIT-" + suffix)
                .provider(PaymentProvider.SEPAY)
                .purpose(PaymentPurpose.DEPOSIT)
                .status(PaymentStatus.SUCCESS)
                .amount(reservation.getTotalAmount().multiply(BigDecimal.valueOf(0.5)).longValue())
                .currency("VND")
                .paidAt(LocalDateTime.now())
                .build());
        reservationService.convertHoldsAfterPayment(reservation.getId());
        reservationService.confirmReservation(reservation.getId());
        reservationService.checkIn(reservation.getId(), List.of(assignment(room.getId(), "Concurrent guest")));
        long baseTotal = reservationRepository.findById(reservation.getId())
                .orElseThrow().getTotalAmount().longValue();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> first = executor.submit(() -> updateFeeAfterSignal(reservation.getId(), 1_000L, ready, start));
            Future<?> second = executor.submit(() -> updateFeeAfterSignal(reservation.getId(), 2_000L, ready, start));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS),
                    "Only one cashier may replace fees from the same quote");
        } finally {
            executor.shutdownNow();
        }

        var updated = reservationRepository.findById(reservation.getId()).orElseThrow();
        long finalFee = updated.getCheckoutAdditionalFee().longValue();
        assertTrue(finalFee == 1_000L || finalFee == 2_000L);
        assertEquals(baseTotal, updated.getTotalAmount().longValue() - finalFee,
                "Concurrent replacement fees must not be added twice or lose the room total");
    }

    @Test
    void disjointBookingAndHoldLeaveOneRoomForALongerStay() {
        String suffix = shortSuffix();
        RoomType type = pricedRoomType(RoomType.builder().typeName("Time windows " + suffix)
                .description("Disjoint occupancy windows").maxGuests(2).build());
        roomRepository.save(readyRoom("W1-" + suffix, type));
        roomRepository.save(readyRoom("W2-" + suffix, type));
        LocalDateTime firstStart = LocalDateTime.now().plusDays(2).toLocalDate().atTime(8, 0);
        Reservation first = pendingReservation(type, "win-a-" + suffix, firstStart, firstStart.plusHours(2));
        reservationService.activatePaymentHolds(first.getId(), PaymentUtil.hotelNow().plusMinutes(5));
        successfulPayment(first.getId(), first.getRequiredInitialPayment().longValueExact(),
                PaymentPurpose.DEPOSIT, "WINDOW-" + suffix);
        reservationService.convertHoldsAfterPayment(first.getId());
        reservationService.confirmReservation(first.getId());
        LocalDateTime secondStart = first.getInventoryProtectedUntil().plusHours(2);
        Reservation second = pendingReservation(type, "win-b-" + suffix, secondStart, secondStart.plusHours(2));
        reservationService.activatePaymentHolds(second.getId(), PaymentUtil.hotelNow().plusMinutes(5));

        LocalDateTime from = firstStart.minusHours(1);
        LocalDateTime to = second.getInventoryProtectedUntil().plusHours(1);
        var availability = reservationService.checkAvailability(from, to).stream()
                .filter(row -> type.getId().equals(row.getRoomTypeId())).findFirst().orElseThrow();
        assertEquals(1, availability.getAvailableRooms());
        assertEquals(1, availability.getBookedRooms() + availability.getHeldRooms());
        Reservation longStay = pendingReservation(type, "win-long-" + suffix, from, to);
        reservationService.activatePaymentHolds(longStay.getId(), PaymentUtil.hotelNow().plusMinutes(5));
        assertEquals(0, reservationService.checkAvailability(from, to).stream()
                .filter(row -> type.getId().equals(row.getRoomTypeId()))
                .findFirst().orElseThrow().getAvailableRooms());
    }

    @Test
    void suspendAndRestoreChangeAvailabilityAndKeepMaintenanceHistory() {
        String suffix = shortSuffix();
        RoomType type = pricedRoomType(RoomType.builder().typeName("Sale " + suffix).build());
        Room room = roomRepository.save(readyRoom("106-" + suffix, type));
        var maintenance = new RoomMaintenanceRequest();
        maintenance.setReason("Kiểm tra đèn");
        maintenance.setExpectedCompletedDate(PaymentUtil.hotelNow().toLocalDate().plusDays(1));
        var repairing = roomService.startMaintenance(room.getId(), maintenance);
        var off = roomService.setSellable(room.getId(), new RoomSaleRequest(false, "Cải tạo"), repairing.getVersion());
        assertEquals(RoomStatus.MAINTENANCE, off.getStatus());
        var repaired = roomService.completeMaintenance(room.getId());
        assertFalse(repaired.isSellable());
        var clean = roomService.updateCleaningStatus(room.getId(), CleaningStatus.CLEAN, repaired.getVersion());
        var on = roomService.setSellable(room.getId(), new RoomSaleRequest(true, null), clean.getVersion());
        assertEquals(2, on.getMaintenanceHistory().size());
        var before = dashboard.getSummary();
        var arrival = PaymentUtil.hotelNow().plusDays(3);
        var departure = arrival.plusHours(2);
        var suspended = roomService.setSellable(room.getId(), new RoomSaleRequest(false, null), on.getVersion());
        assertNotNull(suspended.getDecommissionedAt());
        assertEquals(0, roomTypeRepository.countAvailableRoomsByType(type.getId(), true));
        var inventory = reservationService.checkAvailability(arrival, departure).stream()
                .filter(row -> type.getId().equals(row.getRoomTypeId())).findFirst().orElseThrow();
        assertEquals(0, inventory.getTotalRooms());
        assertEquals(0, inventory.getAvailableRooms());
        var after = dashboard.getSummary();
        assertEquals(before.getTotalRooms(), after.getTotalRooms());
        assertEquals(before.getAvailableRooms() - 1, after.getAvailableRooms());
        assertEquals(before.getSellableRooms() - 1, after.getSellableRooms());
        assertEquals(before.getSuspendedRooms() + 1, after.getSuspendedRooms());
        assertTrue(roomService.search(room.getRoomName(), RoomStatus.AVAILABLE, CleaningStatus.CLEAN).isEmpty());
        assertTrue(roomService.getAll().stream().anyMatch(r -> r.getId().equals(room.getId()) && !r.isSellable()));
        assertThrows(AppException.class, () -> roomService.setSellable(room.getId(),
                new RoomSaleRequest(true, null), on.getVersion()));
        var restored = roomService.setSellable(room.getId(), new RoomSaleRequest(true, null), suspended.getVersion());
        assertNull(restored.getDecommissionedAt());
        assertEquals(on.getId(), restored.getId());
        assertEquals(2, restored.getMaintenanceHistory().size());
        assertEquals(before.getAvailableRooms(), dashboard.getSummary().getAvailableRooms());
        assertEquals(1, reservationService.checkAvailability(arrival, departure).stream()
                .filter(row -> type.getId().equals(row.getRoomTypeId())).findFirst().orElseThrow().getAvailableRooms());
    }

    @Test
    void suspensionProtectsFutureHoldsAndConfirmedStaysButAllowsSpareCapacity() {
        String suffix = shortSuffix();
        RoomType type = pricedRoomType(RoomType.builder().typeName("Reserved " + suffix).build());
        Room room = roomRepository.save(readyRoom("106-" + suffix, type));
        var start = PaymentUtil.hotelNow().plusDays(5);
        var future = pendingReservation(type, "future-" + suffix, start, start.plusHours(2));
        reservationService.activatePaymentHolds(future.getId(), PaymentUtil.hotelNow().plusMinutes(5));
        var stop = new RoomSaleRequest(false, null);
        assertThrows(AppException.class, () -> roomService.setSellable(room.getId(), stop, room.getVersion()));
        Room spare = roomRepository.save(readyRoom("107-" + suffix, type));
        Reservation confirmed = confirmedReservation(type, "now-" + suffix);
        assertFalse(roomService.setSellable(spare.getId(), stop, spare.getVersion()).isSellable());
        var hold = roomHoldRepository.findByReservationId(future.getId()).get(0);
        hold.setExpiresAt(PaymentUtil.hotelNow().minusMinutes(1));
        roomHoldRepository.saveAndFlush(hold);
        assertThrows(AppException.class, () -> roomService.setSellable(room.getId(), stop, room.getVersion()));
        assertEquals(List.of(room.getId()), roomService.getAvailableRoomsForReservation(confirmed.getId(), type.getId())
                .stream().map(r -> r.getId()).toList());
        reservationService.checkIn(confirmed.getId(), List.of(assignment(room.getId(), "Khách")));
        var occupied = roomService.getById(room.getId());
        assertThrows(AppException.class, () -> roomService.setSellable(room.getId(), stop, occupied.getVersion()));
    }

    @Test
    void transferLocksTheActiveStayBeforeADepartureExists() {
        String suffix = shortSuffix();
        var type = pricedRoomType(RoomType.builder().typeName("Move " + suffix).build());
        Room a = roomRepository.save(readyRoom("A-" + suffix, type));
        Room b = roomRepository.save(readyRoom("B-" + suffix, type));
        Room c = roomRepository.save(readyRoom("C-" + suffix, type));
        var booking = confirmedReservation(type, "move-" + suffix);
        reservationService.checkIn(booking.getId(), List.of(assignment(a.getId(), "Khách")));
        var stay = reservationRoomRepository.findAllByReservationId(booking.getId()).get(0);
        assertEquals(0, jdbc.queryForObject(
                "select count(*) from reservation_room_departures where reservation_room_id = ?",
                Integer.class, stay.getId()));

        var source = roomService.getById(a.getId());
        var moved = roomService.transferCheckedInRoom(a.getId(), b.getId(), source.getVersion(), b.getVersion());
        assertEquals(RoomStatus.CHECKED_IN, moved.getStatus());
        assertEquals(CleaningStatus.DIRTY, roomService.getById(a.getId()).getCleaningStatus());
        assertThrows(AppException.class, () -> roomService.transferCheckedInRoom(
                b.getId(), c.getId(), b.getVersion(), c.getVersion()));
        assertEquals(booking.getId(), roomService.getActiveReservationId(b.getId()));

        roomService.transferCheckedInRoom(b.getId(), c.getId(), moved.getVersion(), c.getVersion());
        assertEquals(booking.getId(), roomService.getActiveReservationId(c.getId()));
        assertEquals(c.getId(), reservationRoomRepository.findById(stay.getId()).orElseThrow().getRoom().getId());
        assertEquals(1, reservationRoomRepository.findAllByReservationId(booking.getId()).size());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"hold-delete", "hold-type", "confirmed-delete", "confirmed-type"})
    void protectCommittedCapacityOnCatalogChanges(String mode) {
        String suffix = shortSuffix();
        var origin = pricedRoomType(RoomType.builder().typeName("Origin " + suffix).build());
        var target = pricedRoomType(RoomType.builder().typeName("Target " + suffix).build());
        var room = roomRepository.save(readyRoom("Z-" + suffix, origin));
        if (mode.startsWith("hold")) {
            var when = PaymentUtil.hotelNow().plusDays(2);
            var booking = pendingReservation(origin, suffix, when, when.plusHours(2));
            reservationService.activatePaymentHolds(booking.getId(), PaymentUtil.hotelNow().plusMinutes(6));
        } else {
            confirmedReservation(origin, suffix);
        }
        var retype = new RoomRequest(room.getRoomName(), target.getId(), 1, null);
        Runnable command = mode.endsWith("delete") ? () -> roomService.delete(room.getId())
                : () -> roomService.update(room.getId(), retype);
        assertThrows(AppException.class, command::run);
        assertEquals(1, roomTypeRepository.countAvailableRoomsByType(origin.getId(), false));
        roomRepository.save(readyRoom("Y-" + suffix, origin));
        command.run();
        assertEquals(1, roomTypeRepository.countAvailableRoomsByType(origin.getId(), false));
    }

    @Test
    void maintenanceWarnsDeskAndBlocksConfirmationWithoutLosingPaidDeposit() {
        String suffix = shortSuffix();
        var type = pricedRoomType(RoomType.builder().typeName("Repair " + suffix).build());
        var room = roomRepository.save(readyRoom("W-" + suffix, type));
        var start = PaymentUtil.hotelNow().plusDays(2);
        var booking = pendingReservation(type, suffix, start, start.plusHours(2));
        var id = booking.getId();
        reservationService.activatePaymentHolds(id, PaymentUtil.hotelNow().plusMinutes(5));
        var request = new RoomMaintenanceRequest();
        request.setReason("Sửa điện");
        request.setExpectedCompletedDate(start.plusDays(1).toLocalDate());
        var warning = roomService.startMaintenance(room.getId(), request).getCapacityWarning();
        assertTrue(warning.contains(booking.getReservationCode()));
        long deposit = booking.getTotalAmount().longValueExact() / 2;
        var payment = successfulPayment(id, deposit, PaymentPurpose.DEPOSIT, "REPAIR-" + suffix);
        reservationService.convertHoldsAfterPayment(id);
        assertThrows(AppException.class, () -> reservationService.confirmReservation(id));
        assertEquals(ReservationStatus.DRAFT, reservationRepository.findById(id).orElseThrow().getStatus());
        assertEquals(deposit, paymentTransactionRepository.findById(payment.getId()).orElseThrow().getAcceptedAmount());
        roomService.completeMaintenance(room.getId());
        assertEquals(ReservationStatus.CONFIRMED, reservationService.confirmReservation(id).getStatus());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void deleteOrRetypeCompetesWithHold(boolean delete) throws Exception {
        String suffix = shortSuffix();
        var type = pricedRoomType(RoomType.builder().typeName("Race old " + suffix).build());
        var target = pricedRoomType(RoomType.builder().typeName("Race new " + suffix).build());
        var room = roomRepository.save(readyRoom("U-" + suffix, type));
        var start = PaymentUtil.hotelNow().plusDays(2);
        var pending = pendingReservation(type, suffix, start, start.plusHours(2));
        var result = runConcurrently(
                () -> {
                    if (delete) roomService.delete(room.getId());
                    else roomService.update(room.getId(), new RoomRequest(room.getRoomName(), target.getId(), 1, null));
                },
                () -> reservationService.activatePaymentHolds(pending.getId(), PaymentUtil.hotelNow().plusMinutes(5)));
        assertEquals(1, result.successes());
        assertInstanceOf(AppException.class, result.failures().get(0));
        boolean held = roomHoldRepository.findByReservationId(pending.getId()).stream()
                .anyMatch(hold -> hold.getStatus() == HoldStatus.ACTIVE);
        assertEquals(held ? 1 : 0, roomTypeRepository.countAvailableRoomsByType(type.getId(), false));
    }

    @Test
    void suspensionAndDepositQrCannotBothTakeTheLastRoom() throws Exception {
        String suffix = shortSuffix();
        RoomType type = pricedRoomType(RoomType.builder().typeName("Race " + suffix).build());
        Room room = roomRepository.save(readyRoom("106-" + suffix, type));
        var start = PaymentUtil.hotelNow().plusDays(2);
        var pending = pendingReservation(type, "race-" + suffix, start, start.plusHours(2));
        var result = runConcurrently(
                () -> roomService.setSellable(room.getId(), new RoomSaleRequest(false, null), room.getVersion()),
                () -> reservationService.activatePaymentHolds(pending.getId(), PaymentUtil.hotelNow().plusMinutes(5)));
        assertEquals(1, result.successes());
        assertInstanceOf(AppException.class, result.failures().get(0));
        boolean held = roomHoldRepository.findByReservationId(pending.getId()).stream()
                .anyMatch(hold -> hold.getStatus() == HoldStatus.ACTIVE);
        assertEquals(held, roomService.getById(room.getId()).isSellable());
    }

    @Test
    void concurrentLastRoomDepositQrCreatesOnlyOneActiveHold() throws Exception {
        String suffix = shortSuffix();
        RoomType roomType = pricedRoomType(RoomType.builder()
                .typeName("Last room " + suffix)
                .description("Concurrent hold test")
                .maxGuests(2)
                .build());
        roomRepository.save(readyRoom("LAST-" + suffix, roomType));
        LocalDateTime checkIn = LocalDateTime.now().plusMinutes(30);
        LocalDateTime checkOut = checkIn.plusHours(2);
        Reservation first = pendingReservation(roomType, "hold-a-" + suffix, checkIn, checkOut);
        Reservation second = pendingReservation(roomType, "hold-b-" + suffix, checkIn, checkOut);

        ConcurrentResult result = runConcurrently(
                () -> reservationService.activatePaymentHolds(
                        first.getId(), PaymentUtil.hotelNow().plusMinutes(5)),
                () -> reservationService.activatePaymentHolds(
                        second.getId(), PaymentUtil.hotelNow().plusMinutes(5)));

        assertEquals(1, result.successes());
        assertEquals(1, result.failures().size());
        long activeHolds = List.of(first.getId(), second.getId()).stream()
                .flatMap(id -> roomHoldRepository.findByReservationId(id).stream())
                .filter(hold -> hold.getStatus() == HoldStatus.ACTIVE)
                .count();
        assertEquals(1L, activeHolds,
                "The final sellable room must be held by exactly one deposit QR");
    }

    @Test
    void concurrentCheckInCannotAssignSamePhysicalRoomToTwoReservations() throws Exception {
        String suffix = shortSuffix();
        RoomType roomType = pricedRoomType(RoomType.builder()
                .typeName("Room assignment " + suffix)
                .description("Concurrent room assignment test")
                .maxGuests(2)
                .build());
        Room contested = roomRepository.save(readyRoom("CONTESTED-" + suffix, roomType));
        roomRepository.save(readyRoom("SPARE-" + suffix, roomType));
        Reservation first = confirmedReservation(roomType, "assign-a-" + suffix);
        Reservation second = confirmedReservation(roomType, "assign-b-" + suffix);

        ConcurrentResult result = runConcurrently(
                () -> reservationService.checkIn(first.getId(),
                        List.of(assignment(contested.getId(), "Guest A"))),
                () -> reservationService.checkIn(second.getId(),
                        List.of(assignment(contested.getId(), "Guest B"))));

        assertEquals(1, result.successes());
        assertEquals(1, result.failures().size());
        long assigned = reservationRoomRepository.findByStatus(AssignStatus.CHECKED_IN).stream()
                .filter(item -> item.getRoom() != null
                        && contested.getId().equals(item.getRoom().getId()))
                .count();
        assertEquals(1L, assigned,
                "A physical room must belong to only one active stay");
    }

    @Test
    void concurrentOverpaymentRefundCreatesOneLedgerObligation() throws Exception {
        String suffix = shortSuffix();
        RoomType roomType = pricedRoomType(RoomType.builder()
                .typeName("Refund race " + suffix)
                .description("Concurrent refund test")
                .maxGuests(2)
                .build());
        Room room = roomRepository.save(readyRoom("REFUND-" + suffix, roomType));
        Reservation reservation = confirmedReservation(roomType, "refund-" + suffix);
        reservationService.checkIn(reservation.getId(),
                List.of(assignment(room.getId(), "Refund guest")));
        User staff = staff("refund-staff-" + suffix);
        long remaining = reservationService.calculateFinalPayment(
                reservation.getId(), staff).getRemainingAmount();
        successfulPayment(reservation.getId(), Math.max(0L, remaining) + 20_000L,
                PaymentPurpose.FINAL_PAYMENT, "OVERPAY-" + suffix);
        ReservationRefundRequest request = new ReservationRefundRequest();
        request.setRefundChannel(RefundChannel.CASH_AT_COUNTER);

        ConcurrentResult result = runConcurrently(
                () -> reservationService.requestCheckoutRefund(reservation.getId(), request),
                () -> reservationService.requestCheckoutRefund(reservation.getId(), request));

        assertEquals(2, result.successes(),
                "The duplicate command should replay the existing obligation safely");
        assertTrue(result.failures().isEmpty());
        assertEquals(1, paymentRefundRepository.findByReservationId(reservation.getId()).size(),
                "Concurrent overpayment processing must create one refund ledger row");
    }

    @Test
    void concurrentCashRefundCompletionHasOneLedgerEffect() throws Exception {
        String suffix = shortSuffix();
        RoomType roomType = pricedRoomType(RoomType.builder()
                .typeName("Refund completion " + suffix)
                .description("Concurrent refund completion test")
                .maxGuests(2)
                .build());
        Room room = roomRepository.save(readyRoom("REFUND-DONE-" + suffix, roomType));
        Reservation reservation = confirmedReservation(roomType, "refund-done-" + suffix);
        reservationService.checkIn(reservation.getId(),
                List.of(assignment(room.getId(), "Refund completion guest")));
        User staff = userRepository.save(staff("refund-complete-staff-" + suffix));
        openCashierShift(staff);
        long remaining = reservationService.calculateFinalPayment(
                reservation.getId(), staff).getRemainingAmount();
        successfulPayment(reservation.getId(), Math.max(0L, remaining) + 20_000L,
                PaymentPurpose.FINAL_PAYMENT, "CASH-OVERPAY-" + suffix);
        ReservationRefundRequest refundRequest = new ReservationRefundRequest();
        refundRequest.setRefundChannel(RefundChannel.CASH_AT_COUNTER);
        reservationService.requestCheckoutRefund(reservation.getId(), refundRequest);
        var refund = paymentRefundRepository.findByReservationId(reservation.getId()).stream()
                .findFirst().orElseThrow();

        CashRefundCompleteRequest completeRequest = new CashRefundCompleteRequest();
        completeRequest.setConfirmed(true);
        User colleague = userRepository.save(staff("refund-colleague-" + suffix));
        openCashierShift(colleague);
        fundRefundDrawer(staff, refund.getAmount());
        fundRefundDrawer(colleague, refund.getAmount());
        var claims = runConcurrently(
                () -> paymentRefundService.beginCashPayout(refund.getId(), new com.hotel.backend.dto.request.CashDeskRequest(refund.getVersion(), "nt4-test-unique-page-012345678901234", null, false, null, cashierShiftService.current(staff).id()), staff),
                () -> paymentRefundService.beginCashPayout(refund.getId(), new com.hotel.backend.dto.request.CashDeskRequest(refund.getVersion(), "nt4-test-unique-page-012345678901234", null, false, null, cashierShiftService.current(colleague).id()), colleague));
        assertEquals(1, claims.successes(), claims.failures().toString());
        var claimed = paymentRefundRepository.findById(refund.getId()).orElseThrow();
        User owner = staff.getUsername().equals(claimed.getPayoutStartedBy()) ? staff : colleague;
        User other = owner == staff ? colleague : staff;
        completeRequest.setScreen("nt4-test-unique-page-012345678901234");
        completeRequest.setVersion(claimed.getVersion());
        completeRequest.setRefundedAt(LocalDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")));
        assertThrows(com.hotel.backend.exception.AppException.class,
                () -> paymentRefundService.completeCashAtCounter(refund.getId(), completeRequest, other));
        ConcurrentResult result = runConcurrently(
                () -> paymentRefundService.completeCashAtCounter(
                        refund.getId(), completeRequest, owner),
                () -> paymentRefundService.completeCashAtCounter(
                        refund.getId(), completeRequest, owner));

        assertThrows(com.hotel.backend.exception.AppException.class,
                () -> paymentRefundService.completeCashAtCounter(refund.getId(), completeRequest, other));
        assertEquals(2, result.successes(),
                () -> "The second completion must replay the completed ledger row safely; failures="
                        + result.failures());
        assertTrue(result.failures().isEmpty());
        var completed = paymentRefundRepository.findById(refund.getId()).orElseThrow();
        assertEquals(RefundStatus.SUCCEEDED, completed.getStatus());
        assertEquals(completed.getRequestedAmount(), completed.getActualRefundAmount());
        assertEquals(1, paymentRefundRepository.findByReservationId(
                reservation.getId()).size());
    }

    @Test
    void startingBankPayoutAndApprovingRestorationCannotBothWin() throws Exception {
        String suffix = shortSuffix();
        RoomType type = pricedRoomType(RoomType.builder().typeName("Recovery " + suffix).maxGuests(2).build());
        roomRepository.save(readyRoom("RESTORE-" + suffix, type));
        var booking = confirmedReservation(type, "restore-" + suffix);
        long id = booking.getId();
        var request = requestMistakenCancellation(id);
        var refund = paymentRefundRepository.findByReservationId(id).get(0);
        var operator = userRepository.save(staff("refund-" + suffix));
        var account = new RefundRecipientRequest();
        account.setBankCode("VCB");
        account.setBankName("Vietcombank");
        account.setAccountNumber("000000001230");
        account.setAccountHolderName("QA HOTEL");
        recipients.submitForRefund(refund.getId(), account, operator, null);
        var verifier = staff("lead-" + shortSuffix());
        verifier.setType(UserType.ADMIN);
        var details = paymentRefundService.getManualDetails(refund.getId());
        String key = details.getReceiptPayerKey();
        var version = paymentRefundService.verifyPayout(refund.getId(), new com.hotel.backend.dto.request.VerifyPayoutRequest(
                details.getRefundVersion(), details.getTransactionId(), details.getAmount(), "MANUAL_BANK_TRANSFER",
                key,"QA HOTEL","QA HOTEL",key,"BANK_RECORD",null,null,true,false,account,false,null),
                userRepository.save(verifier)).getRefundVersion();
        var result = runConcurrently(() -> paymentRefundService.beginBankPayout(refund.getId(), version, operator,
                        java.util.UUID.randomUUID().toString()),
                () -> recovery.decide(id, request.getId(), "approve", "Đã kiểm tra chưa chi", "admin"));
        assertEquals(1, result.successes(), () -> result.failures().toString());
        var stored = paymentRefundRepository.findById(refund.getId()).orElseThrow();
        boolean restored = reservationRepository.findById(id).orElseThrow().getStatus() == ReservationStatus.CONFIRMED;
        assertEquals(restored, stored.isVoidedByRestoration());
        assertEquals(!restored, stored.getPayoutStartedAt() != null);
    }

    @Test
    void approvingRestorationAndAnotherGuestsPaymentHoldCompeteForLastRoom() throws Exception {
        String suffix = shortSuffix();
        RoomType type = pricedRoomType(RoomType.builder().typeName("Restored stock " + suffix).maxGuests(2).build());
        roomRepository.save(readyRoom("STOCK-" + suffix, type));
        var booking = confirmedReservation(type, "old-" + suffix);
        long id = booking.getId();
        var request = requestMistakenCancellation(id);
        var other = pendingReservation(type, "new-" + suffix, booking.getCheckIn(), booking.getCheckOut());
        var result = runConcurrently(() -> recovery.decide(id, request.getId(), "approve", "Đã xác minh", "admin"),
                () -> reservationService.activatePaymentHolds(other.getId(), PaymentUtil.hotelNow().plusMinutes(5)));
        assertEquals(1, result.successes(), () -> result.failures().toString());
        boolean restored = reservationRepository.findById(id).orElseThrow().getStatus() == ReservationStatus.CONFIRMED;
        assertEquals(restored, paymentRefundRepository.findByReservationId(id).get(0).isVoidedByRestoration());
        assertEquals(restored ? 0 : 1, roomHoldRepository.findByReservationId(other.getId()).stream()
                .filter(h -> h.getStatus() == HoldStatus.ACTIVE).count());
    }

    @Test
    void concurrentStaffCancellationsKeepOneDecisionObligationAndNotice() throws Exception {
        var suffix = shortSuffix();
        var type = pricedRoomType(RoomType.builder().typeName("Cancellation " + suffix).maxGuests(2).build());
        roomRepository.save(readyRoom("CANCEL-" + suffix, type));
        var booking = confirmedReservation(type, "double-" + suffix);
        var body = CancelReservationRequest.builder().cancellationReason("Chọn nhầm đơn")
                .refundPayment(true).refundChannel(RefundChannel.MANUAL_BANK_TRANSFER).build();
        var result = runConcurrently(() -> reservationService.cancelByStaff(booking.getId(), body),
                () -> reservationService.cancelByStaff(booking.getId(), body));
        assertEquals(1, result.successes(), () -> result.failures().toString());
        var details = recovery.details(booking.getId());
        assertNotNull(details.cancellationId());
        assertEquals(1, details.notices().size());
        assertEquals(1, paymentRefundRepository.findByReservationId(booking.getId()).size());
        assertEquals(ReservationStatus.CANCELLED, reservationRepository.findById(booking.getId()).orElseThrow().getStatus());
    }

    @Test
    void concurrentRecipientSubmissionAndTwoApprovalsKeepOneRestoration() throws Exception {
        var suffix = shortSuffix();
        var type = pricedRoomType(RoomType.builder().typeName("Approval " + suffix).maxGuests(2).build());
        roomRepository.save(readyRoom("APPROVE-" + suffix, type));
        var booking = confirmedReservation(type, "consent-" + suffix);
        long id = booking.getId();
        var request = requestMistakenCancellation(id);
        var refund = paymentRefundRepository.findByReservationId(id).get(0);
        var operator = userRepository.save(staff("review-" + suffix));
        var account = new RefundRecipientRequest();
        account.setBankCode("VCB"); account.setBankName("Vietcombank");
        account.setAccountNumber("000000001230"); account.setAccountHolderName("QA HOTEL");
        runConcurrently(() -> recipients.submitForRefund(refund.getId(), account, operator, null),
                () -> recovery.decide(id, request.getId(), "approve", "Đã kiểm tra sao kê", "admin"));
        var result = runConcurrently(() -> recovery.decide(id, request.getId(), "approve", "Đã xác minh", "admin"),
                () -> recovery.decide(id, request.getId(), "approve", "Đã xác minh", "admin"));
        assertEquals(2, result.successes(), () -> result.failures().toString());
        assertEquals(1, recovery.details(id).notices().stream().filter(n -> n.type().equals("BOOKING_RESTORED")).count());
        assertEquals(RefundStatus.CANCELLED, paymentRefundRepository.findById(refund.getId()).orElseThrow().getStatus());
        assertThrows(com.hotel.backend.exception.AppException.class, () -> recipients.submitForRefund(refund.getId(), account, operator, null));
    }

    private com.hotel.backend.entity.ReservationRestoration requestMistakenCancellation(long id) {
        reservationService.cancelByStaff(id, CancelReservationRequest.builder().cancellationReason("Chọn nhầm đặt phòng")
                .refundPayment(true).refundChannel(RefundChannel.MANUAL_BANK_TRANSFER).build());
        return recovery.request(id, recovery.details(id).cancellationId(), "Khách muốn giữ phòng", "Điện thoại", true, "staff");
    }

    @Autowired com.fasterxml.jackson.databind.ObjectMapper requestMapper;

    @Test
    void onlyTheOptionalPrimitiveFeeDefaultsToZero() throws Exception {
        for (String json : List.of("{}", "{\"additionalFee\":null}", "{\"additionalFee\":\"\"}")) {
            assertEquals(0L, requestMapper.readValue(json, RoomFolioSelection.class).additionalFee());
            assertNull(requestMapper.readValue(json, CheckoutRefundRequest.class).getAdditionalFee());
        }
    }

    @Test
    void wholeDongMustSurviveRequestParsing() {
        var fields = java.util.Map.<Class<?>, String>of(
                CancelReservationRequest.class, "cancellationPenaltyAmount",
                CheckoutReconciliationResolutionRequest.class, "correctedAdditionalFee",
                CheckoutRefundRequest.class, "additionalFee",
                CreateWalkInCheckedInRequest.class, "paymentAmount",
                RefundRequest.class, "amount",
                ReservationRefundRequest.class, "expectedRefundAmount",
                VerifyPayoutRequest.class, "amount",
                RoomFolioSelection.class, "additionalFee",
                RoomTypeItemRequest.class, "quantity");
        fields.forEach((type, key) -> {
            for (String token : List.of("-0.9", "12500.99", "50000.01", "1e-1", "1e3", "\"1.2\"",
                    "true", "9223372036854775808")) {
                var json = "{\"" + key + "\":" + token + "}";
                assertThrows(java.io.IOException.class, () -> requestMapper.readValue(json, type), type + json);
            }
            for (String token : List.of("0", "3", "\"3\"")) {
                var body = org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> requestMapper.readValue("{\"" + key + "\":" + token + "}", type));
                assertEquals(token.equals("0") ? 0L : 3L, requestMapper.valueToTree(body).get(key).asLong());
            }
        });
        assertThrows(java.io.IOException.class, () -> requestMapper.readValue(
                "{\"quantity\":2147483648}", RoomTypeItemRequest.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"stale", "overflow"})
    void protectFeeQuoteAndTotal(String mode) throws Exception {
        String tag = shortSuffix();
        var type = pricedRoomType(RoomType.builder().typeName("Fee " + tag).build());
        var room = roomRepository.save(readyRoom("F-" + tag, type));
        var id = confirmedReservation(type, tag).getId();
        reservationService.checkIn(id, List.of(assignment(room.getId(), "Fee guest")));
        var actor = staff("fee-" + tag);
        var quote = reservationService.getCheckoutReconciliation(id, actor);
        var payload = requestMapper.createObjectNode().put("additionalFee", 50000)
                .put("reason", "Fee test").put("reasonCode", "LATE_SERVICE_CHARGE")
                .put("reservationVersion", quote.getReservationVersion()).put("paymentRevision", quote.getPaymentRevision())
                .put("expectedTotalAmount", quote.getRequiredAmount()).put("expectedAdditionalFee", 0L);
        boolean stale = mode.equals("stale");
        if (stale) reservationService.updateCheckoutAdditionalFee(id, requestMapper.treeToValue(payload, CheckoutRefundRequest.class));
        payload.put("additionalFee", stale ? 30000L : 10_000_000_000L - quote.getRequiredAmount());
        var changed = requestMapper.treeToValue(payload, CheckoutRefundRequest.class);
        assertThrows(AppException.class, () -> reservationService.updateCheckoutAdditionalFee(id, changed));
        assertEquals(quote.getRequiredAmount() + (stale ? 50000L : 0L),
                reservationService.getCheckoutReconciliation(id, actor).getRequiredAmount());
    }

    @Test
    void discountRequiresIntegralVersionAndExpectedTotal() throws Exception {
        for (String field : List.of("reservationVersion", "expectedTotalAmount")) {
            for (String invalid : List.of("6.9", "\"6.9\"", "true", "9223372036854775808")) {
                String json = "{\"" + field + "\":" + invalid + "}";
                assertThrows(java.io.IOException.class, () -> requestMapper.readValue(json, CheckoutDiscountRequest.class));
            }
            for (String valid : List.of("6", "\"6\"")) {
                var parsed = requestMapper.readValue("{\"" + field + "\":" + valid + "}", CheckoutDiscountRequest.class);
                assertEquals(6L, requestMapper.valueToTree(parsed).get(field).asLong());
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs = {9_999_999_999L, 10_000_000_000L})
    void removingDiscountValidatesTheRepricedBillBeforeWriting(long undiscounted) throws Exception {
        String tag = shortSuffix();
        var type = pricedRoomType(RoomType.builder().typeName("Discount " + tag).build());
        var room = roomRepository.save(readyRoom("Limit-" + tag, type));
        var id = confirmedReservation(type, tag).getId();
        reservationService.checkIn(id, List.of(assignment(room.getId(), "Limit guest")));
        var actor = staff("limit-" + tag);
        var quote = reservationService.getCheckoutReconciliation(id, actor);
        reservationService.updateCheckoutDiscount(id, new CheckoutDiscountRequest(BigDecimal.valueOf(10000),
                quote.getRequiredAmount(), quote.getReservationVersion(), quote.getPaymentRevision(), null, null));
        var reduced = reservationService.getCheckoutReconciliation(id, actor);
        var fee = requestMapper.createObjectNode().put("additionalFee", undiscounted - quote.getRequiredAmount())
                .put("reasonCode", "LATE_SERVICE_CHARGE").put("reason", "Test")
                .put("reservationVersion", reduced.getReservationVersion()).put("paymentRevision", reduced.getPaymentRevision())
                .put("expectedTotalAmount", reduced.getRequiredAmount()).put("expectedAdditionalFee", 0L);
        reservationService.updateCheckoutAdditionalFee(id, requestMapper.treeToValue(fee, CheckoutRefundRequest.class));
        var snapshot = reservationService.getCheckoutReconciliation(id, actor);
        var remove = new CheckoutDiscountRequest(BigDecimal.ZERO, snapshot.getRequiredAmount(),
                snapshot.getReservationVersion(), snapshot.getPaymentRevision(), null, null);
        if (undiscounted > 9_999_999_999L) {
            var error = assertThrows(AppException.class, () -> reservationService.updateCheckoutDiscount(id, remove));
            assertEquals(com.hotel.backend.exception.ErrorCode.INVALID_REQUEST, error.getErrorCode());
            var retained = reservationService.getCheckoutReconciliation(id, actor);
            assertEquals(snapshot.getReservationVersion(), retained.getReservationVersion());
            assertEquals(undiscounted - 10000L, retained.getRequiredAmount());
        } else {
            reservationService.updateCheckoutDiscount(id, remove);
            assertEquals(undiscounted, reservationService.getCheckoutReconciliation(id, actor).getRequiredAmount());
        }
    }

    @Test
    void simultaneousDiscountsRequireAFreshCheckoutQuote() throws Exception {
        String suffix = shortSuffix();
        var type = pricedRoomType(RoomType.builder().typeName("Discount " + suffix).maxGuests(2).build());
        var room = roomRepository.save(readyRoom("DISC-" + suffix, type));
        var id = confirmedReservation(type, "disc-" + suffix).getId();
        reservationService.checkIn(id, List.of(assignment(room.getId(), "Discount guest")));
        User operator = staff("disc-" + suffix);
        var quote = reservationService.getCheckoutReconciliation(id, operator);
        var first = new CheckoutDiscountRequest(BigDecimal.valueOf(1_000), quote.getRequiredAmount(),
                quote.getReservationVersion(), quote.getPaymentRevision(), null, null);
        var second = new CheckoutDiscountRequest(BigDecimal.valueOf(2_000), quote.getRequiredAmount(),
                quote.getReservationVersion(), quote.getPaymentRevision(), null, null);
        var result = runConcurrently(() -> reservationService.updateCheckoutDiscount(id, first),
                () -> reservationService.updateCheckoutDiscount(id, second));
        assertEquals(1, result.successes());
        assertInstanceOf(AppException.class, result.failures().get(0));
        var after = reservationService.getCheckoutReconciliation(id, operator);
        assertTrue(after.getDiscountAmount() == 1_000L || after.getDiscountAmount() == 2_000L);
        assertEquals(quote.getRequiredAmount(), after.getRequiredAmount() + after.getDiscountAmount());
    }

    @Test
    void concurrentCheckoutCreatesOneInvoiceAndOneTerminalTransition() throws Exception {
        String suffix = shortSuffix();
        RoomType roomType = pricedRoomType(RoomType.builder()
                .typeName("Checkout race " + suffix)
                .description("Concurrent checkout test")
                .maxGuests(2)
                .build());
        Room room = roomRepository.save(readyRoom("CHECKOUT-" + suffix, roomType));
        Reservation reservation = confirmedReservation(roomType, "checkout-" + suffix);
        reservationService.checkIn(reservation.getId(),
                List.of(assignment(room.getId(), "Checkout guest")));
        User staff = staff("checkout-staff-" + suffix);
        long remaining = reservationService.calculateFinalPayment(
                reservation.getId(), staff).getRemainingAmount();
        if (remaining > 0L) {
            successfulPayment(reservation.getId(), remaining,
                    PaymentPurpose.FINAL_PAYMENT, "SETTLE-" + suffix);
        }

        ConcurrentResult result = runConcurrently(
                () -> reservationService.checkOut(reservation.getId()),
                () -> reservationService.checkOut(reservation.getId()));

        assertEquals(1, result.successes());
        assertEquals(1, result.failures().size());
        assertEquals(ReservationStatus.CHECKED_OUT,
                reservationRepository.findById(reservation.getId()).orElseThrow().getStatus());
        assertEquals(1L, jdbc.queryForObject(
                "select count(*) from reservation_invoices where reservation_id = ?",
                Long.class, reservation.getId()));
        long checkoutAudits = auditLogRepository
                .findByReservationIdOrderByCreatedAtDesc(reservation.getId()).stream()
                .filter(log -> log.getAction() == ReservationAuditAction.CHECK_OUT)
                .count();
        assertEquals(1L, checkoutAudits,
                "Concurrent checkout must create one terminal audit/invoice snapshot");
    }

    private CheckoutRefundRequest quotedFee(Long id) {
        var quote = reservationService.getCheckoutReconciliation(id, staff("fee-" + shortSuffix()));
        var request = new CheckoutRefundRequest();
        request.setReservationVersion(quote.getReservationVersion());
        request.setPaymentRevision(quote.getPaymentRevision());
        request.setExpectedTotalAmount(quote.getRequiredAmount());
        request.setExpectedAdditionalFee(quote.getCheckoutAdditionalFee());
        return request;
    }

    private boolean updateFeeAfterSignal(
            Long reservationId, long fee, CountDownLatch ready, CountDownLatch start) {
        try {
            var request = quotedFee(reservationId);
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting to start concurrent fee update");
            }
            request.setAdditionalFee(fee);
            request.setReasonCode("CONCURRENCY_TEST");
            request.setReason("Kiểm tra cập nhật phụ phí đồng thời");
            reservationService.updateCheckoutAdditionalFee(reservationId, request);
            return true;
        } catch (AppException ex) {
            assertEquals(com.hotel.backend.exception.ErrorCode.DUPLICATE_RESOURCE, ex.getErrorCode());
            return false;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private Reservation pendingReservation(
            RoomType roomType, String suffix,
            LocalDateTime checkIn, LocalDateTime checkOut) {
        User customer = customer(suffix);
        ReservationResponse response = reservationService.createReservation(customer,
                CreateReservationRequest.builder()
                        .customer(CustomerProfileRequest.builder()
                                .fullName(customer.getFullName())
                                .phone(customer.getPhone())
                                .email(customer.getEmail())
                                .build())
                        .checkIn(checkIn)
                        .checkOut(checkOut)
                        .guestCount(1)
                        .roomTypes(List.of(RoomTypeItemRequest.builder()
                                .roomTypeId(roomType.getId()).quantity(1).build()))
                        .build());
        return reservationRepository.findById(response.getId()).orElseThrow();
    }

    private Reservation confirmedReservation(RoomType roomType, String suffix) {
        LocalDateTime checkIn = LocalDateTime.now().plusMinutes(30);
        Reservation reservation = pendingReservation(
                roomType, suffix, checkIn, checkIn.plusHours(2));
        reservationService.activatePaymentHolds(
                reservation.getId(), PaymentUtil.hotelNow().plusMinutes(5));
        successfulPayment(
                reservation.getId(),
                reservation.getTotalAmount().multiply(BigDecimal.valueOf(0.5)).longValue(),
                PaymentPurpose.DEPOSIT,
                "DEPOSIT-" + suffix);
        reservationService.convertHoldsAfterPayment(reservation.getId());
        reservationService.confirmReservation(reservation.getId());
        return reservationRepository.findById(reservation.getId()).orElseThrow();
    }

    private PaymentTransaction successfulPayment(
            Long reservationId, long amount, PaymentPurpose purpose, String txnRef) {
        Reservation reservation = reservationRepository.findById(reservationId).orElseThrow();
        return paymentTransactionRepository.save(PaymentTransaction.builder()
                .reservation(reservation)
                .txnRef(txnRef)
                .provider(PaymentProvider.SEPAY)
                .purpose(purpose)
                .status(PaymentStatus.SUCCESS)
                .amount(amount)
                .expectedAmount(amount)
                .receivedAmount(amount)
                .acceptedAmount(amount)
                .currency("VND")
                .paidAt(LocalDateTime.now())
                .paidAtUtc(Instant.now())
                .build());
    }

    private User customer(String suffix) {
        String normalized = suffix.replaceAll("[^A-Za-z0-9]", "");
        String phoneSuffix = String.format("%07d",
                Math.floorMod(normalized.hashCode(), 10_000_000));
        return userRepository.save(User.builder()
                .fullName("Customer " + suffix)
                .username("customer-" + suffix)
                .email("customer-" + suffix + "@example.com")
                .phone("092" + phoneSuffix)
                .password("test")
                .type(UserType.CUSTOMER)
                .status(UserStatus.ACTIVE)
                .build());
    }

    private User staff(String suffix) {
        return User.builder()
                .fullName("Staff " + suffix)
                .username(suffix)
                .email(suffix + "@example.com")
                .phone("093" + String.format("%07d",
                        Math.floorMod(suffix.hashCode(), 10_000_000)))
                .type(UserType.STAFF)
                .status(UserStatus.ACTIVE)
                .build();
    }

    private void openCashierShift(User staff) {
        OpenCashierShiftRequest request = new OpenCashierShiftRequest();
        request.setOpeningCashAmount(BigDecimal.valueOf(500_000L));
        request.setNote("Ca kiểm thử tích hợp");
        cashierShiftService.open(request, staff);
    }

    private ConcurrentResult runConcurrently(Runnable firstAction, Runnable secondAction)
            throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        try {
            List<Future<?>> futures = new ArrayList<>();
            futures.add(executor.submit(() -> runAfterSignal(
                    firstAction, ready, start, successes, failures)));
            futures.add(executor.submit(() -> runAfterSignal(
                    secondAction, ready, start, successes, failures)));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
        return new ConcurrentResult(successes.get(), List.copyOf(failures));
    }

    private void runAfterSignal(
            Runnable action,
            CountDownLatch ready,
            CountDownLatch start,
            AtomicInteger successes,
            ConcurrentLinkedQueue<Throwable> failures) {
        try {
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for concurrent start");
            }
            action.run();
            successes.incrementAndGet();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            failures.add(exception);
        } catch (Throwable failure) {
            failures.add(failure);
        }
    }

    private String shortSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private record ConcurrentResult(int successes, List<Throwable> failures) {}

    private RoomType pricedRoomType(RoomType draft) {
        return IntegrationPricingFixture.persist(
                roomTypeRepository,
                roomRateProfileRepository,
                stayPolicyVersionRepository,
                draft,
                120,
                100_000,
                10_000);
    }

    private Room readyRoom(String name, RoomType roomType) {
        return Room.builder().roomName(name).roomType(roomType).floor(1)
                .status(RoomStatus.AVAILABLE).cleaningStatus(CleaningStatus.CLEAN).build();
    }

    private AssignRoomRequest assignment(Long roomId, String guestName) {
        return AssignRoomRequest.builder().roomId(roomId)
                .guests(List.of(GuestRequest.builder().fullName(guestName).isPrimary(true).build()))
                .build();
    }

    private void fundRefundDrawer(User cashier, long amount) {
        var manager = staff("lead-" + shortSuffix());
        manager.setType(UserType.ADMIN);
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
