package com.hotel.backend.service;

import com.hotel.backend.constant.ReservationStatus;
import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.PaymentPurpose;
import com.hotel.backend.constant.PaymentStatus;
import com.hotel.backend.entity.PaymentTransaction;
import com.hotel.backend.entity.Reservation;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

@Component
@RequiredArgsConstructor
public class PaymentBalanceCalculator {

    private final PaymentReservationPort reservationService;
    private final PaymentRefundService paymentRefundService;

    public PaymentBalance resolve(Reservation reservation) {
        long requiredTotal = reservation.getStatus() == ReservationStatus.CHECKED_IN
                ? reservationService.getProjectedCheckoutTotal(reservation.getId())
                : reservation.getTotalAmount().longValue();
        var ledger = reservation.getStatus() == ReservationStatus.CHECKED_IN
                ? paymentRefundService.checkoutFunds(reservation.getId()) : null;
        long paidAmount = ledger == null ? paymentRefundService.getNetPaidAmount(reservation.getId()) : ledger.paid();
        long remainingAmount = Math.max(0L, requiredTotal - paidAmount);
        long defaultAmount = reservation.getStatus() == ReservationStatus.PAYMENT_PENDING
                ? getRequiredDepositAmount(reservation) : remainingAmount;
        return new PaymentBalance(defaultAmount, remainingAmount, ledger != null && ledger.blocked(),
                ledger == null ? null : ledger.revision(), requiredTotal - paidAmount, paidAmount);
    }

    // A late transfer for an earlier QR can put the entire stay on hold while
    // the replacement QR is still PENDING. Polling must then hide bank details.
    public boolean canPresentQr(PaymentTransaction payment) {
        if (payment.getProvider() != PaymentProvider.SEPAY || payment.getStatus() != PaymentStatus.PENDING
                || !payment.hasLiveExpiry()) return false;
        var reservation = payment.getReservation();
        if (payment.getPurpose() == PaymentPurpose.DEPOSIT) {
            return reservation.getStatus() == ReservationStatus.PAYMENT_PENDING;
        }
        if (reservation.getStatus() != ReservationStatus.CHECKED_IN) return false;
        if (payment.getRoomFolioCollectionId() != null || payment.getStayTender() != null) {
            return !paymentRefundService.checkoutFunds(reservation.getId()).blocked()
                    || paymentRefundService.independentRoomQr(payment);
        }
        var balance = resolve(reservation);
        Long amount = payment.effectiveExpectedAmount();
        if (balance.refundPending() || amount == null || amount <= 0) return false;
        if (payment.getCollectionIntent() != null) {
            return java.util.Objects.equals(payment.getConfirmedBalance(), balance.signedBalance())
                    && java.util.Objects.equals(payment.getConfirmedVersion(), reservation.getVersion())
                    && paymentRefundService.hasCurrentQrRevision(payment);
        }
        // Legacy checkout codes cover the entire balance. Walk-ins may pay part on arrival.
        return payment.getPurpose() == PaymentPurpose.WALK_IN
                ? amount <= balance.remainingAmount() : amount == balance.defaultAmount();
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

    public record PaymentBalance(long defaultAmount, long remainingAmount, boolean refundPending,
                                 String paymentRevision, long signedBalance, long paidAmount) {
        public PaymentBalance(long defaultAmount, long remainingAmount, boolean refundPending, String paymentRevision) {
            this(defaultAmount, remainingAmount, refundPending, paymentRevision, remainingAmount, 0);
        }
    }
}
