package com.hotel.backend.service;

import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.PaymentPurpose;
import com.hotel.backend.constant.PaymentStatus;
import com.hotel.backend.constant.ReservationStatus;
import com.hotel.backend.constant.HoldStatus;
import com.hotel.backend.constant.UserType;
import com.hotel.backend.dto.request.PaymentRequest;
import com.hotel.backend.dto.response.PaymentResponse;
import com.hotel.backend.dto.response.PaymentRefundResponse;
import com.hotel.backend.constant.RefundStatus;
import com.hotel.backend.entity.PaymentTransaction;
import com.hotel.backend.entity.Reservation;
import com.hotel.backend.entity.ReservationRoomType;
import com.hotel.backend.entity.RoomHold;
import com.hotel.backend.entity.User;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.repository.PaymentTransactionRepository;
import com.hotel.backend.repository.ReservationRepository;
import com.hotel.backend.repository.ReservationRoomTypeRepository;
import com.hotel.backend.repository.RoomHoldRepository;
import com.hotel.backend.security.ClientIpResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.LocalDateTime;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PaymentServiceTest {

    @Mock SePayService sePayService;
    @Mock PaymentTransactionRepository transactionRepository;
    @Mock ReservationRepository reservationRepository;
    @Mock ReservationRoomTypeRepository reservationRoomTypeRepository;
    @Mock RoomHoldRepository roomHoldRepository;
    @Mock ReservationService reservationService;
    @Mock ReservationAuditService reservationAuditService;
    @Mock PaymentRefundService paymentRefundService;
    @Mock PaymentSessionExpiryService paymentSessionExpiryService;
    @Mock ApplicationEventPublisher eventPublisher;
    @Mock PaymentResponseMapper responseMapper;
    @Mock PaymentReservationAccessPolicy accessPolicy;
    @Mock PaymentBalanceCalculator balanceCalculator;
    @Mock CashierShiftService cashierShiftService;
    @Mock FinancialJournalService financialJournalService;
    @Mock ClientIpResolver clientIpResolver;
    @InjectMocks PaymentService paymentService;

    @Test
    void sameKeyCanRecoverTheReplacementAndNormalizesLegacyAmountAndExpiry() {
        var booking = Reservation.builder().status(ReservationStatus.CHECKED_IN).build();
        booking.setId(8L);
        var localExpiry = LocalDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).plusMinutes(2);
        var qr = PaymentTransaction.builder().id("new").reservation(booking).amount(50_000L)
                .provider(PaymentProvider.SEPAY).purpose(PaymentPurpose.FINAL_PAYMENT)
                .status(PaymentStatus.PENDING).expiresAt(localExpiry).build();
        var request = new PaymentRequest();
        request.setBookingId(8L);
        request.setPaymentRevision("before-replacement");
        request.setExpectedAmount(50_000L);
        var staff = User.builder().type(UserType.STAFF).build();
        when(reservationRepository.findByIdForUpdate(8L)).thenReturn(Optional.of(booking));
        when(transactionRepository.findById("new")).thenReturn(Optional.of(qr));
        when(balanceCalculator.resolve(booking))
                .thenReturn(new PaymentBalanceCalculator.PaymentBalance(50_000L, 50_000L, false, "after-replacement"))
                .thenReturn(new PaymentBalanceCalculator.PaymentBalance(45_000L, 45_000L, false, "changed"));
        var instructions = new com.hotel.backend.dto.response.SePayPaymentInstructions(
                "qr", "test", "account", "code", "bank", "name", 50_000L, localExpiry);
        when(sePayService.instructionsFor(qr)).thenReturn(instructions);
        when(responseMapper.toSePayCreateResponse(eq(qr), eq(instructions), anyString())).thenCallRealMethod();
        var result = paymentService.replayOnlinePayment(request, "new", staff, null);
        assertEquals(50_000L, result.getExpectedAmount());
        assertEquals(localExpiry.atZone(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).toInstant(), result.getExpiresAtUtc());
        assertThrows(AppException.class, () -> paymentService.replayOnlinePayment(request, "new", staff, null));
        verify(transactionRepository, never()).save(any());
    }

    @Test
    void elapsedFinalQrIsNeverReplayedAndFreshAttemptUsesSchedulerTransitionBeforeInsert() {
        var booking = Reservation.builder().status(ReservationStatus.CHECKED_IN).build();
        booking.setId(8L);
        var old = PaymentTransaction.builder().id("old").reservation(booking).expectedAmount(50_000L)
                .provider(PaymentProvider.SEPAY).purpose(PaymentPurpose.FINAL_PAYMENT).status(PaymentStatus.PENDING)
                .expiresAtUtc(java.time.Instant.now().minusSeconds(1)).expiresAt(LocalDateTime.now().plusDays(1)).build();
        var request = new PaymentRequest();
        request.setBookingId(8L);
        request.setExpectedAmount(50_000L);
        var staff = User.builder().type(UserType.STAFF).build();
        when(reservationRepository.findByIdForUpdate(8L)).thenReturn(Optional.of(booking));
        when(transactionRepository.findById("old")).thenReturn(Optional.of(old));
        var error = assertThrows(AppException.class, () ->
                paymentService.replayOnlinePayment(request, "old", staff, null));
        assertEquals(com.hotel.backend.exception.ErrorCode.FINAL_QR_EXPIRED, error.getErrorCode());
        verifyNoInteractions(sePayService);
        when(balanceCalculator.resolve(booking))
                .thenReturn(new PaymentBalanceCalculator.PaymentBalance(50_000L, 50_000L, false, "r1"));
        when(transactionRepository.findByReservationPurposeStatusForUpdate(
                8L, PaymentPurpose.FINAL_PAYMENT, PaymentStatus.PENDING)).thenReturn(List.of(old));
        when(paymentSessionExpiryService.timeout("old")).thenAnswer(invocation -> {
            old.setStatus(PaymentStatus.CANCELLED);
            return true;
        });
        request.setPaymentRevision("before-qr");
        when(paymentRefundService.revisionBeforeQr(old)).thenReturn("before-qr");
        when(transactionRepository.findByReservationId(8L)).thenReturn(List.of(old));
        when(sePayService.newExpiryTime()).thenReturn(LocalDateTime.now().plusMinutes(5));
        when(transactionRepository.save(any(PaymentTransaction.class))).thenAnswer(call -> call.getArgument(0));
        paymentService.createPayment(request, new MockHttpServletRequest(), staff, null);
        var order = inOrder(paymentSessionExpiryService, transactionRepository);
        order.verify(paymentSessionExpiryService).timeout("old");
        order.verify(transactionRepository).save(argThat(p -> p != old && p.getStatus() == PaymentStatus.PENDING
                && p.getExpectedAmount() == 50_000L && p.getReservation() == booking));
        verifyNoInteractions(roomHoldRepository);
    }

    @Test
    void depositPaymentUsesReservationLockAndRejectsExpiredHold() {
        Reservation reservation = Reservation.builder()
                .reservationCode("RSV-EXPIRED")
                .status(ReservationStatus.PAYMENT_PENDING)
                .totalAmount(BigDecimal.valueOf(100_000L))
                .roomTypes(new HashSet<>())
                .build();
        reservation.setId(7L);
        ReservationRoomType item = ReservationRoomType.builder()
                .reservation(reservation)
                .quantity(1)
                .build();
        RoomHold hold = RoomHold.builder()
                .reservationRoomType(item)
                .status(HoldStatus.ACTIVE)
                .expiresAt(LocalDateTime.now().minusSeconds(1))
                .build();
        item.setRoomHold(hold);
        reservation.getRoomTypes().add(item);
        User staff = User.builder().type(UserType.STAFF).build();
        PaymentRequest request = new PaymentRequest();
        request.setBookingId(7L);
        request.setProvider(PaymentProvider.SEPAY);
        request.setPurpose(PaymentPurpose.DEPOSIT);
        when(reservationRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(reservation));
        when(balanceCalculator.resolve(reservation))
                .thenReturn(new PaymentBalanceCalculator.PaymentBalance(50_000L, 100_000L, false, null));
        when(sePayService.newExpiryTime()).thenReturn(LocalDateTime.now().plusMinutes(5));
        when(reservationRoomTypeRepository.countByReservationId(7L)).thenReturn(1L);
        when(roomHoldRepository.findByReservationId(7L)).thenReturn(List.of(hold));

        assertThrows(AppException.class, () -> paymentService.createPayment(
                request, new org.springframework.mock.web.MockHttpServletRequest(), staff, null));

        verify(reservationRepository).findByIdForUpdate(7L);
        verify(reservationRepository, never()).findById(7L);
        verify(transactionRepository, never()).save(any());
    }

    @Test
    void pendingRefundBlocksEveryNewTenderBeforeAnyPaymentIsSaved() {
        Reservation reservation = Reservation.builder().status(ReservationStatus.CHECKED_IN).build();
        reservation.setId(8L);
        User staff = User.builder().type(UserType.STAFF).build();
        var http = new MockHttpServletRequest();
        PaymentRequest request = new PaymentRequest();
        request.setBookingId(8L);
        request.setExpectedAmount(50_000L);
        when(reservationRepository.findByIdForUpdate(8L)).thenReturn(Optional.of(reservation));
        when(balanceCalculator.resolve(reservation))
                .thenReturn(new PaymentBalanceCalculator.PaymentBalance(50_000L, 50_000L, true, "revision"));
        assertThrows(AppException.class, () -> paymentService.createCashPayment(request, http, staff));
        assertThrows(AppException.class, () -> paymentService.createPayment(request, http, staff, null));
        assertThrows(AppException.class, () -> paymentService.createWalkInSePayPayment(8L, 50_000L, http, staff));
        verify(balanceCalculator, times(3)).resolve(reservation);
        verify(transactionRepository, never()).save(any());
        verifyNoInteractions(cashierShiftService, financialJournalService);
    }

    @Test
    void cashFinalPaymentUsesReservationLockAndCollectsRemainingBalance() {
        Reservation reservation = Reservation.builder()
                .reservationCode("RSV-CASH")
                .status(ReservationStatus.CHECKED_IN)
                .totalAmount(BigDecimal.valueOf(100_000L))
                .build();
        reservation.setId(8L);
        User staff = User.builder().type(UserType.STAFF).build();
        PaymentRequest request = new PaymentRequest();
        request.setBookingId(8L);
        request.setProvider(PaymentProvider.CASH);
        request.setExpectedAmount(50_000L);
        request.setPaymentRevision("revision");
        request.setPurpose(PaymentPurpose.FINAL_PAYMENT);
        MockHttpServletRequest httpRequest = new MockHttpServletRequest();
        when(clientIpResolver.resolve(httpRequest)).thenReturn("198.51.100.8");
        when(reservationRepository.findByIdForUpdate(8L)).thenReturn(Optional.of(reservation));
        when(balanceCalculator.resolve(reservation))
                .thenReturn(new PaymentBalanceCalculator.PaymentBalance(50_000L, 50_000L, false, "revision"));
        when(transactionRepository.save(any(PaymentTransaction.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        PaymentResponse response = paymentService.createCashPayment(
                request, httpRequest, staff);

        assertEquals(50_000L, response.getAmount());
        assertEquals(50_000L, response.getExpectedAmount());
        assertEquals(50_000L, response.getReceivedAmount());
        assertEquals(50_000L, response.getAcceptedAmount());
        assertEquals(0L, response.getRefundRequiredAmount());
        assertEquals(PaymentStatus.SUCCESS, response.getStatus());
        verify(reservationRepository).findByIdForUpdate(8L);
        verify(reservationRepository, never()).findById(8L);
        verify(clientIpResolver).resolve(httpRequest);
        verify(transactionRepository).save(argThat(transaction ->
                "198.51.100.8".equals(transaction.getIpAddress())));
        verify(reservationService).convertHoldsAfterPayment(8L);
        verify(cashierShiftService).recordCashPayment(any(PaymentTransaction.class), eq(staff), org.mockito.ArgumentMatchers.isNull());
        verify(financialJournalService).postPayment(any(PaymentTransaction.class));
        verify(reservationAuditService).record(
                eq(reservation),
                eq(com.hotel.backend.constant.ReservationAuditAction.PAYMENT_RECEIVED),
                contains("50000"));
    }

    @Test
    void retryRefundDelegatesWithoutManualCompletion() {
        PaymentRefundResponse expected = PaymentRefundResponse.builder()
                .refundId("refund-2")
                .status(RefundStatus.PROCESSING)
                .build();
        when(paymentRefundService.retry("refund-2")).thenReturn(expected);

        assertSame(expected, paymentService.retryRefund("refund-2"));
        verify(paymentRefundService).retry("refund-2");
    }

    @Test
    void pendingRefundQueueReturnsOperationalFields() {
        PaymentRefundResponse pending = PaymentRefundResponse.builder()
                .refundId("refund-3")
                .reservationCode("RSV-2")
                .amount(25_000L)
                .status(RefundStatus.PROCESSING)
                .build();
        when(paymentRefundService.getOperationalQueue()).thenReturn(List.of(pending));

        List<PaymentRefundResponse> responses = paymentService.getPendingRefunds();

        assertEquals(1, responses.size());
        assertEquals("RSV-2", responses.get(0).getReservationCode());
        assertEquals(25_000L, responses.get(0).getAmount());
    }
}
