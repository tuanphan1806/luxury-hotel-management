package com.hotel.backend.service;

import com.hotel.backend.constant.AssignStatus;
import com.hotel.backend.entity.*;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class StayHandoverTest {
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
