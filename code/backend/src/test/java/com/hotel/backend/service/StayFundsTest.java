package com.hotel.backend.service;

import com.hotel.backend.exception.AppException;
import org.junit.jupiter.api.Test;
import java.util.LinkedHashMap;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

class StayFundsTest {
    private Map<String, Long> shared() {
        var funding = new LinkedHashMap<String, Long>();
        funding.put("deposit", 600000L);
        funding.put("counter", 800000L);
        return funding;
    }

    @Test void amendmentKeepsOriginalReceiptsEvenAfterAnotherGuestReleasesAnOlderSource() {
        var first = StayFunds.assign(Map.of("counter", 300000L), shared(), 900000);
        assertThat(first).containsExactlyInAnyOrderEntriesOf(Map.of("counter", 300000L, "deposit", 600000L));
        assertThat(StayFunds.increase(Map.of("counter", 300000L), first)).containsOnly(entry("deposit", 600000L));
        assertThat(StayFunds.increase(first, Map.of("counter", 300000L))).isEmpty();
        assertThat(StayFunds.assign(Map.of(), shared(), 0)).isEmpty();
        assertThatThrownBy(() -> StayFunds.assign(Map.of(), shared(), 1400001)).isInstanceOf(AppException.class);
    }

    @Test void overpaymentAndGroupDebtAreDifferentObligations() {
        var t07 = StayFunds.balance(2000000, 2000000, 200000);
        assertThat(t07.difference()).isZero();
        assertThat(t07.due()).isEqualTo(200000);
        assertThat(t07.surplus()).isEqualTo(200000);
        assertThat(t07.groupSurplus()).isZero();
        var t11 = StayFunds.balance(2000000, 1850000, 0);
        assertThat(t11.due()).isEqualTo(150000);
        var t11b = StayFunds.balance(1100000, 1200000, 0);
        assertThat(t11b.due()).isZero();
        assertThat(t11b.groupSurplus()).isEqualTo(100000);
        assertThat(StayFunds.cap(900000,700000,1400000)).isEqualTo(200000);
        assertThat(StayFunds.cap(900000,1000000,1400000)).isZero();
    }
}
