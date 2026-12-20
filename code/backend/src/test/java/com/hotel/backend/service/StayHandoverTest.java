package com.hotel.backend.service;

import com.hotel.backend.constant.*;
import com.hotel.backend.repository.*;
import static org.mockito.Mockito.*;
import com.hotel.backend.entity.*;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class StayHandoverTest {
    @Test
    void handoverUsesTheValuationInstantEvenIfRoomLockCrossesTheBoundary() {
        var priced = LocalDateTime.of(2026,12,19,11,59,59);
        var clock = new java.util.concurrent.atomic.AtomicReference<>(priced);
        var booking = Reservation.builder().status(ReservationStatus.CHECKED_IN).build();
        booking.setId(1L);
        var actor = new User();
        actor.setType(UserType.ADMIN);
        actor.setId(2L);
        var physical = Room.builder().roomName("101").status(RoomStatus.CHECKED_IN).build();
        physical.setId(4L);
        var a = ReservationRoom.builder().room(physical).status(AssignStatus.CHECKED_IN).build();
        a.setId(5L);
        var other = Room.builder().roomName("102").status(RoomStatus.CHECKED_IN).build();
        other.setId(7L);
        var b = ReservationRoom.builder().room(other).status(AssignStatus.CHECKED_IN).build();
        b.setId(6L);
        var bookings = mock(ReservationRepository.class);
        var slots = mock(ReservationRoomRepository.class);
        var rooms = mock(RoomRepository.class);
        var shifts = mock(CashierShiftService.class);
        var folios = mock(RoomFolioPayments.class);
        var refunds = mock(PaymentRefundService.class);
        var departures = mock(RoomDepartureService.class);
        var service = new StaySettlementService(mock(ReservationService.class), bookings, slots, rooms,
                mock(GuestRepository.class), mock(PaymentRefundRepository.class), mock(PaymentTransactionRepository.class),
                departures, folios, refunds, shifts, mock(PaymentService.class), mock(ReservationAuditService.class));
        when(bookings.findById(1L)).thenReturn(Optional.of(booking));
        when(bookings.findByIdForUpdate(1L)).thenReturn(Optional.of(booking));
        when(slots.findAllByReservationId(1L)).thenReturn(List.of(a,b));
        when(shifts.lockCashOperator(actor)).thenReturn(actor);
        when(folios.funding(eq(1L),eq(0L),anyList())).thenReturn(
                new RoomFolioPayments.Funding(0,0,List.of(),Map.of(),"initial"));
        when(refunds.checkoutFunds(eq(1L),anyList())).thenReturn(new PaymentRefundService.CheckoutFunds(0,0,0,"initial"));
        when(departures.options(1L)).thenReturn(mock(RoomDepartureService.Options.class));
        var price = BigDecimal.valueOf(900000);
        when(departures.tariff(eq(booking),anyList(),anyList(),eq(priced))).thenReturn(
                new RoomDepartureService.Tariff(List.of(
                        new RoomDepartureService.Charge(a,1,0,price,BigDecimal.ZERO,BigDecimal.ZERO),
                        new RoomDepartureService.Charge(b,1,0,price,BigDecimal.ZERO,BigDecimal.ZERO)),price.add(price)));
        when(rooms.findByIdForUpdate(4L)).thenAnswer(call -> {
            clock.set(priced.plusSeconds(2));
            return Optional.of(physical);
        });
        try (var time = mockStatic(LocalDateTime.class, CALLS_REAL_METHODS)) {
            time.when(LocalDateTime::now).thenAnswer(call -> clock.get());
            var v = service.read(1L,actor);
            service.execute(1L,new StaySettlementService.Command(StaySettlementService.Action.HANDOVER,
                    5L,v.rooms().get(0).revision(),v.operator(),v.shiftId(),null,null,null,true,
                    null,null,null,null,null,null),actor,null);
        }
        assertThat(a.terms().handoverPrice().room()).isEqualTo(900000L);
        assertThat(a.terms().handedOverAt()).isEqualTo(priced.toString());
        assertThat(b.terms().handedOverAt()).isNull();
    }

    @Test void notificationAfterNoonDoesNotRepriceTheHandedOverRoomOrCloseIt() {
        var noon = LocalDateTime.of(2026,12,19,12,0);
        var fee = BigDecimal.valueOf(10000);
        var pricing = new LegacyRoomDeparturePricing(new PricingService(fee, fee));
        var booking = Reservation.builder().checkIn(noon.minusHours(1)).actualCheckIn(noon.minusHours(1))
                .checkOut(noon).build();
        var a = ReservationRoom.builder().status(AssignStatus.CHECKED_IN).build();
        var b = ReservationRoom.builder().status(AssignStatus.CHECKED_IN).build();
        var line = ReservationRoomType.builder().roomPrice(BigDecimal.valueOf(900000)).quantity(2)
                .rooms(Set.of(a,b)).build();
        assertThat(pricing.lineTotal(booking,line,noon.minusMinutes(5)).late()).isZero();
        assertThat(pricing.lineTotal(booking,line,noon.plusMinutes(30)).late()).isEqualByComparingTo("20000");
        a.setSettlementTerms(new StayTerms(Map.of(),List.of(),0,noon.minusMinutes(5).toString(),null,List.of()));
        assertThat(pricing.lineTotal(booking,line,noon.plusMinutes(10)).late()).isEqualByComparingTo("10000");
        assertThat(pricing.lineTotal(booking,line,noon.plusMinutes(30)).late()).isEqualByComparingTo("10000");
        assertThat(a.getStatus()).isEqualTo(AssignStatus.CHECKED_IN);
        assertThat(a.getDeparture()).isNull();
        assertThat(booking.getActualCheckOut()).isNull();
    }
}
