package com.hotel.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.backend.constant.*;
import com.hotel.backend.entity.*;
import com.hotel.backend.repository.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class StayTransferSourceTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unavailableCreditDoesNotMoveToAnotherReceiptWhileReviewingTransfers(boolean pendingQr) {
        var owner = new ReservationRoom();
        owner.setId(1L);
        var move = new StayTerms.Transfer(null, 100000, 17, 2, "2026-12-20T01:00:00Z", null);
        owner.setSettlementTerms(new StayTerms(Map.of(), List.of(), 0, null, null, List.of(move)));
        var dependent = new ReservationRoom();
        dependent.setId(3L);
        var selection = Map.of("a", 100000L);
        var payments = new ArrayList<>(List.of(receipt("a", 1L, 17, 1000000), receipt("group", null, 19, 900000)));
        if (pendingQr) {
            payments.add(PaymentTransaction.builder().id("qr").status(PaymentStatus.PENDING)
                    .provider(PaymentProvider.SEPAY).expectedAmount(800000L)
                    .stayTender(new StayTender(3L, 3L, "103", 19, 2, 0, Map.of(), selection)).build());
        } else {
            dependent.setSettlementTerms(StayTerms.empty().withCredit(selection));
        }
        var sources = new StaySources(new RoomFolioPayments.Funding(1900000, 0, payments,
                Map.of("a", 1000000L, "group", 900000L), "initial"), List.of(owner, dependent), List.of(),
                Map.of(1L, 900000L, 3L, 900000L), new PaymentRefundService.CheckoutFunds(1900000, 0, 0, "initial"));
        assertThat(sources.unresolvedTransfers).containsExactlyInAnyOrder(1L, 3L);
        assertThat(sources.blocked).containsExactlyInAnyOrder(1L, 3L);
        assertThat(sources.free.get("group")).isEqualTo(900000L);
        assertThat(sources.credit(3L)).isZero();
        assertThat(sources.waiting).isEqualTo(pendingQr ? 800000L : 0L);
        assertThat(dependent.terms().reserved()).isEqualTo(pendingQr ? Map.of() : selection);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {" ", "missing", "other", "group"})
    void anUntraceableTransferCannotBecomePrivateChangeOrAuthorizeAGroupRefund(String receipt) throws Exception {
        var view = statement(receipt, 17, 100000, true);
        assertThat(view.unresolvedTransfer()).isTrue();
        assertThat(view.disputed()).isTrue();
        assertThat(view.blocked()).isTrue();
        assertThat(view.refundable()).isEmpty();
        var affected = view.rooms().get(0);
        assertThat(affected.blocked()).isTrue();
        assertThat(affected.refundable()).isEmpty();
        assertThat(view.rooms().get(1).blocked()).isEqualTo("other".equals(receipt));
        assertThat(view.rooms().get(2).blocked()).isFalse();
        assertThat(view.rooms().get(1).paid()).isEqualTo(900000);
        assertThat(view.settlerSources()).isEmpty();
    }

    @Test
    void mismatchedPayerAndExcessAssignmentRequireReview() throws Exception {
        assertThat(statement("a", 19, 100000, true).unresolvedTransfer()).isTrue();
        assertThat(statement("a", 17, 1000001, true).unresolvedTransfer()).isTrue();
        assertThat(statement(null, 17, 100000, false).unresolvedTransfer()).isTrue();
    }

    @Test
    void sourceReviewStillProtectsASettledBalance() throws Exception {
        var view = statement(null, 17, 100000, true, 800000);
        assertThat(view.difference()).isZero();
        assertThat(view.unresolvedTransfer()).isTrue();
        assertThat(view.blocked()).isTrue();
        assertThat(view.rooms().get(2).maximum()).isZero();
    }

    @Test
    void theOriginalReceiptStillFollowsTheStayWhenItsPhysicalRoomChanges() throws Exception {
        for (boolean consent : List.of(true, false)) {
            var view = statement("a", 17, 100000, consent);
            assertThat(view.disputed()).isFalse();
            assertThat(view.blocked()).isFalse();
            assertThat(view.rooms().get(0).paid()).isEqualTo(900000);
            assertThat(view.settlerSources()).isEqualTo(consent ? Set.of("a") : Set.of());
            assertThat(view.refundable()).containsExactly(Map.entry("a", 100000L));
        }
    }

    private static PaymentTransaction receipt(String id, Long slot, long payer, long paid) {
        return PaymentTransaction.builder().id(id).provider(PaymentProvider.CASH)
                .status(PaymentStatus.SUCCESS).purpose(PaymentPurpose.FINAL_PAYMENT)
                .stayTender(new StayTender(slot, slot, "101", payer, 2, 0, Map.of(), Map.of()))
                .receivedAmount(paid).expectedAmount(paid).acceptedAmount(paid).build();
    }

    private StaySettlementService.View statement(String key, long payer, long amount, boolean delegated) throws Exception {
        return statement(key, payer, amount, delegated, 900000);
    }

    private StaySettlementService.View statement(String key, long payer, long amount, boolean delegated, long common) throws Exception {
        var booking = Reservation.builder().status(ReservationStatus.CHECKED_IN).build();
        booking.setId(1L);
        var rows = new ArrayList<ReservationRoom>();
        var prices = new ArrayList<RoomDepartureService.Charge>();
        for (long i = 1; i <= 3; i++) {
            var room = Room.builder().roomName("20" + i).status(RoomStatus.CHECKED_IN).build();
            room.setId(10L + i);
            var slot = ReservationRoom.builder().room(room).status(AssignStatus.CHECKED_IN).build();
            slot.setId(i);
            rows.add(slot);
            prices.add(new RoomDepartureService.Charge(slot, 1, 0, BigDecimal.valueOf(900000),
                    BigDecimal.ZERO, BigDecimal.ZERO));
        }
        var consent = new StayTerms.Consent(StayTerms.Right.FINAL_SETTLER, 1, 1, 1, "101", 0L, amount, "v1", null);
        var transfer = new StayTerms.Transfer(key, amount, payer, 2, "2026-12-20T01:00:00Z", delegated ? consent : null);
        var json = new ObjectMapper();
        var stored = json.valueToTree(new StayTerms(Map.of(), List.of(), 0, null, null, List.of(transfer)));
        if (key == null) ((com.fasterxml.jackson.databind.node.ObjectNode) stored.at("/transfers/0")).remove("paymentId");
        rows.get(0).setSettlementTerms(json.treeToValue(stored, StayTerms.class));

        var bookings = mock(ReservationRepository.class);
        var slots = mock(ReservationRoomRepository.class);
        var departures = mock(RoomDepartureService.class);
        var folios = mock(RoomFolioPayments.class);
        var refunds = mock(PaymentRefundService.class);
        var service = new StaySettlementService(mock(ReservationService.class), bookings, slots, mock(RoomRepository.class),
                mock(GuestRepository.class), mock(PaymentRefundRepository.class), mock(PaymentTransactionRepository.class),
                departures, folios, refunds, mock(CashierShiftService.class), mock(PaymentService.class), mock(ReservationAuditService.class));
        when(bookings.findById(1L)).thenReturn(Optional.of(booking));
        when(slots.findAllByReservationId(1L)).thenReturn(rows);
        when(departures.options(1L)).thenReturn(mock(RoomDepartureService.Options.class));
        when(departures.tariff(eq(booking), anyList(), anyList(), any())).thenReturn(
                new RoomDepartureService.Tariff(prices, BigDecimal.valueOf(2700000)));
        var payments = List.of(receipt("group", null, 19, common), receipt("a", 1L, 17, 1000000),
                receipt("other", 2L, 18, 900000));
        when(folios.funding(eq(1L), eq(0L), anyList())).thenReturn(new RoomFolioPayments.Funding(
                1900000 + common, 0, payments, Map.of("a", 1000000L, "other", 900000L, "group", common), "initial"));
        when(refunds.checkoutFunds(eq(1L), anyList())).thenReturn(
                new PaymentRefundService.CheckoutFunds(1900000 + common, 0, 0, "initial"));
        return service.read(1L, null);
    }
}
