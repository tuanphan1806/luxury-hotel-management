package com.hotel.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StaySettlementCommandTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void keepsExactAmountAndAllowsZeroSharedCredit() throws Exception {
        var cmd = json.readValue("""
                {"action":"CASH","amount":427531,"useShared":0,"shiftId":0,"slotId":2,"payerId":3}
                """, StaySettlementService.Command.class);
        assertThat(cmd.amount()).isEqualTo(427531L);
        assertThat(cmd.useShared()).isZero();
        assertThat(cmd.fee()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"amount", "useShared", "fee", "slotId", "payerId", "shiftId"})
    void rejectsCoercionBeforeBookingOrIdempotency(String field) {
        for (String value : new String[]{"427531.99", "1e2", "\"12\""}) {
            String body = "{\"" + field + "\":" + value + "}";
            assertThatThrownBy(() -> json.readValue(body, StaySettlementService.Command.class))
                    .isInstanceOf(MismatchedInputException.class);
        }
    }
}
