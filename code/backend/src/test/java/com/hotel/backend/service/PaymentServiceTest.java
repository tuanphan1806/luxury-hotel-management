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
