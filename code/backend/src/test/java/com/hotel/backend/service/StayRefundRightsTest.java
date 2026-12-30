package com.hotel.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.backend.entity.PaymentRefund;
import com.hotel.backend.entity.StayTerms;
import com.hotel.backend.exception.AppException;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class StayRefundRightsTest {
    @Test
    void aMissingShiftIsNotEvidenceOfAnAdministratorConfirmation() throws Exception {
        var json = new ObjectMapper();
        var room = new com.hotel.backend.entity.ReservationRoom();
        room.setId(6L);
        var consent = new StayTerms.Consent(StayTerms.Right.FINAL_SETTLER,1,6,3,"101",0L,100000,"v1",person());
        var move = new StayTerms.Transfer("a",100000,17,1,"2026-12-19T01:00:00Z",consent);
        var terms = new StayTerms(Map.of(),List.of(),0,null,null,List.of(move));
        room.setSettlementTerms(terms);
        var valid = new StayRefundRights(1,List.of(room));
        assertThat(StayRefundRights.matches(claimFor(person()), viewFor(valid))).isTrue();
        for (String path : List.of("/transfers/0/consent", "/transfers/0/consent/verified")) {
            var tree = json.valueToTree(terms);
            ((com.fasterxml.jackson.databind.node.ObjectNode) tree.at(path)).remove("shiftId");
            room.setSettlementTerms(json.treeToValue(tree, StayTerms.class));
            var rights = new StayRefundRights(1,List.of(room));
            assertThat(StayRefundRights.matches(claimFor(person()), viewFor(rights))).as(path).isFalse();
        }
    }

    private static PaymentRefund claimFor(StayTerms.Verification person) {
        var claim = PaymentRefund.builder().build();
        StayRefundRights.bind(claim, 17, person);
        return claim;
    }

    private StaySettlementService.View viewFor(StayRefundRights rights) {
        var line = org.mockito.Mockito.mock(StaySettlementService.Line.class);
        var guest = new StaySettlementService.Person(person().guestId(),person().name());
        org.mockito.Mockito.when(line.guests()).thenReturn(List.of(guest));
        var view = org.mockito.Mockito.mock(StaySettlementService.View.class);
        org.mockito.Mockito.when(view.finalSettler()).thenReturn(guest);
        boolean disputed = rights.disputed(List.of(line));
        org.mockito.Mockito.when(view.disputed()).thenReturn(disputed);
        return view;
    }

    @Test
    void partialDelegationEvidenceCannotAuthorizePayment() {
        var room = new com.hotel.backend.entity.ReservationRoom();
        room.setId(6L);
        var noRoom = new StayTerms.Consent(StayTerms.Right.FINAL_SETTLER,1,6,0,null,0L,100000,"v1",null);
        var noRevision = new StayTerms.Consent(StayTerms.Right.FINAL_SETTLER,1,6,3,"101",0L,100000,null,null);
        var full = new StayTerms.Consent(StayTerms.Right.FINAL_SETTLER,1,6,3,"101",0L,100000,"v1",null);
        String confirmed = "2026-12-19T01:00:00Z";
        for (var bad : List.of(
                new StayTerms.Transfer("a",100000,17,1,confirmed,noRoom),
                new StayTerms.Transfer("a",100000,17,1,confirmed,noRevision),
                new StayTerms.Transfer("a",100000,17,0,null,full),
                new StayTerms.Transfer("a",50000,17,1,confirmed,full))) {
            room.setSettlementTerms(new StayTerms(Map.of(),List.of(),0,null,null,List.of(bad)));
            assertThat(new StayRefundRights(1,List.of(room)).disputed(List.of())).isTrue();
        }
        // Older agreements could cover two receipts together. Keep the entire group valid.
        var first = new StayTerms.Transfer("a",50000,17,1,confirmed,full);
        var second = new StayTerms.Transfer("b",50000,17,1,confirmed,full);
        room.setSettlementTerms(new StayTerms(Map.of(),List.of(),0,null,null,List.of(first,second)));
        assertThat(new StayRefundRights(1,List.of(room)).disputed(List.of())).isFalse();
    }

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
        return new StayTerms.Verification(19, "Đỗ Hà", 2, 12L, "2026-12-20T01:00:00Z",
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
