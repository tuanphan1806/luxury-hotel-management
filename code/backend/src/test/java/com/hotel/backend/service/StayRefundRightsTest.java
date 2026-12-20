package com.hotel.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.backend.entity.PaymentRefund;
import com.hotel.backend.entity.StayTerms;
import com.hotel.backend.exception.AppException;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class StayRefundRightsTest {
    @Test
    void legacyTransferDoesNotDelegateEvenAfterSavingTheStatementAgain() throws Exception {
        var json = new ObjectMapper();
        var terms = json.readValue("""
                {"reserved":{},"services":[],"fee":0,"transfers":[{"paymentId":"a","amount":100000,
                 "guestId":17,"operatorId":1,"confirmedAt":"2026-12-19T01:00:00Z"}]}
                """, StayTerms.class);
        var saved = json.readValue(json.writeValueAsBytes(terms.verify(person())), StayTerms.class);
        assertThat(saved.transfers().get(0).consent()).isNull();
        assertThat(saved).isEqualTo(terms);
    }

    private StayTerms.Verification person() {
        return new StayTerms.Verification(19, "Đỗ Hà", 2, 12, "2026-12-20T01:00:00Z",
                "DESK_CONFIRMED_FINAL_SETTLER", "v1");
    }

    @Test
    void accountCorrectionCannotRedirectTheAssignedRefund() {
        var claim = PaymentRefund.builder().build();
        StayRefundRights.bind(claim, 17, person());
        assertThat(claim.getRefundDetailJson().get("payerId").asLong()).isEqualTo(17);
        assertThat(claim.getRefundDetailJson().get("recipientId").asLong()).isEqualTo(19);
        StayRefundRights.requireHolder(claim, "DO   HA");
        assertThatThrownBy(() -> StayRefundRights.requireHolder(claim, "DO HAI")).isInstanceOf(AppException.class);
        assertThatThrownBy(() -> StayRefundRights.requireHolder(claim, null)).isInstanceOf(AppException.class);
    }

    @Test
    void onlyTheRemainderAfterEarlierMoneyIsRefundable() {
        for (long common : new long[]{0,899999,900000,900001,940000,999999,1000000,1000001}) {
            Map<String,Long> receipts = new LinkedHashMap<>();
            receipts.put("B", common);
            receipts.put("A", 100000L);
            var used = StayFunds.assign(Map.of(), receipts, Math.min(common + 100000, 1000000));
            var rest = StayFunds.increase(used, receipts);
            assertThat(rest.getOrDefault("A", 0L)).isEqualTo(Math.min(100000, Math.max(0, common - 900000)));
            assertThat(rest.getOrDefault("B", 0L)).isEqualTo(Math.max(0, common - 1000000));
            assertThat(StayFunds.balance(1000000, common+100000, 0).due()).isEqualTo(Math.max(0, 900000-common));
        }
    }
}
