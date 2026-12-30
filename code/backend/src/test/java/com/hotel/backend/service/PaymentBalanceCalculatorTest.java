package com.hotel.backend.service;

import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.PaymentPurpose;
import com.hotel.backend.constant.PaymentStatus;
import com.hotel.backend.constant.ReservationStatus;
import com.hotel.backend.entity.PaymentTransaction;
import com.hotel.backend.entity.Reservation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentBalanceCalculatorTest {

    @Mock
    private PaymentReservationPort reservationService;

    @Mock
    private PaymentRefundService paymentRefundService;

    @InjectMocks
    private PaymentBalanceCalculator calculator;

    @Test
    void paymentPendingUsesStoredRequiredInitialPaymentAndCurrentNetPaidBalance() {
        Reservation reservation = reservation(
                ReservationStatus.PAYMENT_PENDING,
                BigDecimal.valueOf(100_000L));
        reservation.setRequiredInitialPayment(new BigDecimal("50000.2"));
        when(paymentRefundService.getNetPaidAmount(71L)).thenReturn(10_000L);

        PaymentBalanceCalculator.PaymentBalance balance = calculator.resolve(reservation);

        assertEquals(50_001L, balance.defaultAmount());
        assertEquals(90_000L, balance.remainingAmount());
    }

    @Test
    void paymentPendingFallsBackToCeilingHalfOfReservationTotal() {
        Reservation reservation = reservation(
                ReservationStatus.PAYMENT_PENDING,
                BigDecimal.valueOf(100_001L));
        when(paymentRefundService.getNetPaidAmount(71L)).thenReturn(0L);

        PaymentBalanceCalculator.PaymentBalance balance = calculator.resolve(reservation);

        assertEquals(50_001L, balance.defaultAmount());
        assertEquals(100_001L, balance.remainingAmount());
    }

    @Test
    void checkedInUsesProjectedCheckoutTotalAndRemainingAmountAsDefault() {
        Reservation reservation = reservation(
                ReservationStatus.CHECKED_IN,
                BigDecimal.valueOf(100_000L));
        when(reservationService.getProjectedCheckoutTotal(71L)).thenReturn(130_000L);
        when(paymentRefundService.checkoutFunds(71L))
                .thenReturn(new PaymentRefundService.CheckoutFunds(50_000L, 0L, 0L, "revision"));

        PaymentBalanceCalculator.PaymentBalance balance = calculator.resolve(reservation);

        assertEquals(80_000L, balance.defaultAmount());
        assertEquals(80_000L, balance.remainingAmount());
    }

    @Test
    void partialCollectionIsOnlyValidForWalkInWithinCurrentDebtAndOutsideRefundHolds() {
        var stay = reservation(ReservationStatus.CHECKED_IN, BigDecimal.valueOf(100_000L));
        when(reservationService.getProjectedCheckoutTotal(71L)).thenReturn(100_000L);
        when(paymentRefundService.checkoutFunds(71L))
                .thenReturn(new PaymentRefundService.CheckoutFunds(20_000L, 0L, 0L, "revision"));
        var intent = PaymentTransaction.builder().reservation(stay).provider(PaymentProvider.SEPAY)
                .purpose(PaymentPurpose.WALK_IN).status(PaymentStatus.PENDING)
                .expiresAtUtc(java.time.Instant.now().plusSeconds(120)).build();
        for (long amount : new long[] { 0L, 20_000L, 80_000L, 80_001L }) {
            intent.setExpectedAmount(amount);
            intent.setPurpose(PaymentPurpose.WALK_IN);
            assertEquals(amount > 0 && amount <= 80_000L, calculator.canPresentQr(intent));
            intent.setPurpose(PaymentPurpose.FINAL_PAYMENT);
            assertEquals(amount == 80_000L, calculator.canPresentQr(intent));
        }
        intent.setPurpose(PaymentPurpose.WALK_IN);
        intent.setExpectedAmount(20_000L);
        when(paymentRefundService.checkoutFunds(71L))
                .thenReturn(new PaymentRefundService.CheckoutFunds(20_000L, 1L, 0L, "hold"));
        org.junit.jupiter.api.Assertions.assertFalse(calculator.canPresentQr(intent));
    }

    private Reservation reservation(ReservationStatus status, BigDecimal totalAmount) {
        Reservation reservation = Reservation.builder()
                .status(status)
                .totalAmount(totalAmount)
                .build();
        reservation.setId(71L);
        return reservation;
    }
}
