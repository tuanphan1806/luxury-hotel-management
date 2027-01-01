package com.hotel.backend.service;

import com.hotel.backend.constant.*;
import com.hotel.backend.dto.request.VerifyPayoutRequest;
import com.hotel.backend.entity.*;
import com.hotel.backend.exception.AppException;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CancellationPayeeTest {
    @Test
    void cashStartCannotRoundPastTheFirstReportOrAllowAnEarlierReport() {
        var r = sample("cash-start");
        r.setSourceType(RefundSourceType.UNMATCHED_TRANSFER);
        r.setCancellationId(null);
        var instant = Instant.parse("2026-05-04T01:02:03.999999900Z");
        var start = PayoutAuthority.payoutStart(instant);
        assertEquals(Instant.parse("2026-05-04T01:02:03.999999Z"), start);
        r.setPayoutStartedAt(start);
        assertTrue(PayoutAuthority.occurredUnderAuthority(r, instant));
        assertFalse(PayoutAuthority.occurredUnderAuthority(r, start.minusNanos(1)));
    }

    @Test
    void previousJsonHasNoCancellationAndPaidLegacyStaysAnonymous() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var evidence = mapper.readValue("{\"payment\":\"old\",\"amount\":500000,\"revoked\":false}",PayoutEvidence.class);
        assertNull(evidence.cancellation());
        assertEquals("old",evidence.payment());
        var paid = sample("old-paid");
        paid.setActualRefundAmount(500000L);
        paid.setStatus(RefundStatus.SUCCEEDED);
        var receipt = CancellationPayee.view(paid);
        assertTrue(receipt.paid());
        assertNull(receipt.deliveredTo());
        assertNull(receipt.payer());
        paid.setActualRefundAmount(null);
        assertTrue(CancellationPayee.view(paid).paid());
        assertNull(CancellationPayee.view(paid).deliveredTo());
    }

    private PaymentRefund sample(String id) {
        var booking = Reservation.builder().status(ReservationStatus.CANCELLED).build();
        booking.setId(42L);
        var paid = PaymentTransaction.builder().id("origin").purpose(PaymentPurpose.DEPOSIT)
                .provider(PaymentProvider.SEPAY).reservation(booking).txnRef("QA-DOC-618").build();
        return PaymentRefund.builder().id(id).reservation(booking).paymentTransaction(paid)
                .amount(500000L).status(RefundStatus.REQUESTED).channel(RefundChannel.CASH_AT_COUNTER)
                .sourceType(RefundSourceType.ACCEPTED_ALLOCATION).sourceKey("reservation-cancellation:42:6:origin")
                .cancellationId(6L).version(2L).build();
    }

    @Test
    void onlyTheCancellationAllocationNeedsTheNewCheck() {
        var r = sample("r1");
        r.setSourceKey("stay-advance:42");
        assertFalse(PayoutAuthority.required(r));
        r.setSourceKey("reservation-cancellation:42:6:origin");
        for (var source : new RefundSourceType[]{RefundSourceType.ADDITIONAL_TRANSFER,
                RefundSourceType.UNACCEPTED_PAYMENT, RefundSourceType.CHECKOUT_OVERPAYMENT}) {
            r.setSourceType(source);
            assertFalse(PayoutAuthority.required(r));
        }
        r.setSourceType(RefundSourceType.ACCEPTED_ALLOCATION);
        assertTrue(PayoutAuthority.required(r));
        assertFalse(PayoutAuthority.valid(r));
        r.setSourceKey("reservation-cancellation:42:origin");
        r.setCancellationId(null);
        assertTrue(PayoutAuthority.required(r));
        assertFalse(PayoutAuthority.valid(r));
        r.setStatus(RefundStatus.SUCCEEDED);
        r.setActualRefundAmount(500000L);
        assertFalse(PayoutAuthority.required(r));
    }

    private VerifyPayoutRequest check(PaymentRefund r, String proxy, String mandate) {
        String key = CancellationPayee.key(r);
        return new VerifyPayoutRequest(2L, "origin", 500000L, "CASH_AT_COUNTER", key, "Nguyễn Thị Bình",
                proxy == null ? "Nguyễn Thị Bình" : proxy, proxy == null ? key : "PROXY",
                "ORIGINAL_RECEIPT", mandate, null, true, false, null, false, null);
    }

    @Test
    void revokedMandateCannotBeReenteredWithoutItsExpiry() {
        var r = sample("same");
        var actor = User.builder().type(UserType.ADMIN).build();
        actor.setId(7L);
        var key = CancellationPayee.key(r);
        var original = check(r,"Cường","Sổ ủy quyền 1/12 mục 3");
        var proof = PayoutAuthority.verify(r,original,actor,key,"Nguyễn Thị Bình",true,null);
        r.setPayoutEvidence(proof.invalidate());
        var same = check(r,"Cường","Sổ ủy quyền 01/12 mục 3");
        assertThrows(AppException.class,()->PayoutAuthority.verify(r,same,actor,key,"Nguyễn Thị Bình",true,null));
        var renewal = check(r,"Cường","Sổ ủy quyền 1/12 mục 4");
        r.setPayoutEvidence(PayoutAuthority.verify(r,renewal,actor,key,"Nguyễn Thị Bình",true,null));
        assertThrows(AppException.class,()->PayoutAuthority.verify(r,original,actor,key,"Nguyễn Thị Bình",true,null));
    }

    @Test
    void recordedPermissionCannotTravelBetweenClaimsOrAmounts() {
        var r = sample("r1");
        var actor = User.builder().type(UserType.ADMIN).build();
        actor.setId(7L);
        String key = CancellationPayee.key(r);
        for (String note : new String[]{"Chị Bình đã đồng ý","Cường","0900000000","Sổ ủy quyền"})
            assertThrows(AppException.class, () -> PayoutAuthority.verify(r,check(r,"Cường",note),
                    actor,key,"Nguyễn Thị Bình",true,null));
        var proof = PayoutAuthority.verify(r,check(r,"Cường","Sổ ủy quyền 21/12 mục 3"),
                actor,key,"Nguyễn Thị Bình",true,null);
        r.setPayoutEvidence(proof);
        assertTrue(PayoutAuthority.valid(r));
        assertEquals("Cường",proof.receiver());
        var other = sample("r2");
        other.setPayoutEvidence(proof);
        assertFalse(PayoutAuthority.valid(other));
        r.setAmount(400000L);
        assertFalse(PayoutAuthority.valid(r));
        r.setAmount(500000L);
        r.setCancellationId(7L);
        assertFalse(PayoutAuthority.valid(r));
        r.setCancellationId(6L);
        r.setPayoutEvidence(proof.invalidate());
        assertFalse(PayoutAuthority.validAt(r, Instant.now()));
        r.setPayoutEvidence(proof);
        r.setVoidedByRestoration(true);
        assertFalse(PayoutAuthority.valid(r));
    }

    private VerifyPayoutRequest agreementRequest(PaymentRefund r, String role, String reference) {
        var v = check(r,"Cường",reference);
        return new VerifyPayoutRequest(v.version(),v.paymentId(),v.amount(),v.channel(),v.payerKey(),v.payer(),
                v.receiver(),role,v.basis(),v.mandate(),null,true,false,null,false,null);
    }

    @Test
    void agreementRequiresExplicitRoleAndCannotBeReinterpreted() throws Exception {
        var r = sample("role");
        var manager = User.builder().type(UserType.ADMIN).build();
        manager.setId(7L);
        var key = CancellationPayee.key(r);
        var doc = "Thỏa thuận 21/12 mục 3";
        var proxy = agreementRequest(r,"DELEGATE",doc);
        var holder = agreementRequest(r,"HOLDER",doc);
        for (var ambiguous : new VerifyPayoutRequest[]{check(r,"Cường",doc),
                agreementRequest(r,"CONFIRM_HOLDER",doc),agreementRequest(r,"CONFIRM_DELEGATE",doc),
                agreementRequest(r,"HOLDER","Sổ liên hệ 21/12 mục 1")})
            assertThrows(AppException.class, () -> PayoutAuthority.verify(r,ambiguous,manager,key,proxy.payer(),true,null));
        var proof = PayoutAuthority.verify(r,proxy,manager,key,proxy.payer(),true,null);
        r.setPayoutEvidence(proof);
        assertEquals(proxy.payer(), CancellationPayee.view(r).holder());
        assertTrue(CancellationPayee.view(r).proxy());
        assertThrows(AppException.class, () -> PayoutAuthority.verify(r,holder,manager,key,proxy.payer(),true,null));
        r.setPayoutEvidence(null);
        var assigned = PayoutAuthority.verify(r,holder,manager,key,proxy.payer(),true,null);
        // Only an explicitly classified assignment can lock out reinterpretation.
        r.setPayoutEvidence(assigned);
        assertTrue(PayoutAuthority.valid(r));
        assertFalse(CancellationPayee.view(r).proxy());
        assertEquals("Cường",CancellationPayee.view(r).holder());
        assertThrows(AppException.class, () -> PayoutAuthority.verify(r,proxy,manager,key,proxy.payer(),true,null));
    }

    @Test
    void registerTranslationsCannotChangeRoleOrRestoreRetiredAuthority() throws Exception {
        var actor = User.builder().type(UserType.ADMIN).build();
        actor.setId(7L);
        for (var titles : new String[][]{{"Thỏa thuận","Agreement"},{"Sổ ủy quyền","Authority register"},
                {"Sổ liên hệ","Contact register"}}) {
            var r = sample("language");
            var key = CancellationPayee.key(r);
            boolean agreement = titles[1].equals("Agreement");
            String role = agreement ? "DELEGATE" : "PROXY";
            var original = agreementRequest(r,role,titles[1]+" 1/2 entry 4");
            var proof = PayoutAuthority.verify(r,original,actor,key,original.payer(),true,null);
            r.setPayoutEvidence(proof);
            var vietnamese = titles[0]+" 01/02 mục 4";
            if (agreement)
                assertThrows(AppException.class, () -> PayoutAuthority.verify(r,agreementRequest(r,"HOLDER",vietnamese),
                        actor,key,original.payer(),true,null));
            r.setPayoutEvidence(proof.invalidate());
            var same = agreementRequest(r,role,vietnamese);
            assertThrows(AppException.class, () -> PayoutAuthority.verify(r,same,actor,key,original.payer(),true,null));
            var different = agreementRequest(r,role,titles[0]+" 01/02 mục 5");
            var next = PayoutAuthority.verify(r,different,actor,key,original.payer(),true,null);
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
            var legacy = mapper.valueToTree(next);
            ((com.fasterxml.jackson.databind.node.ObjectNode)legacy.get("cancellation"))
                    .putArray("retiredMandates").add(titles[1].toLowerCase(java.util.Locale.ROOT)+" 1/2 4");
            r.setPayoutEvidence(mapper.treeToValue(legacy,PayoutEvidence.class));
            assertThrows(AppException.class, () -> PayoutAuthority.verify(r,same,actor,key,original.payer(),true,null));
        }
    }

    // Snapshot format produced by the pre-508b03df PROXY form. It inferred holder from
    // the register label even though the clerk never chose to transfer the right.
    private PayoutEvidence unclassifiedAgreement() throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().readValue("""
                {"refund":"legacy","payment":"origin","booking":42,"amount":500000,"channel":"CASH_AT_COUNTER",
                 "payerKey":"deposit:legacy","payer":"Nguyễn Thị Bình","receiverKey":"proxy-legacy",
                 "receiver":"Cường","basis":"ORIGINAL_RECEIPT","mandate":"Thỏa thuận 21/12 mục 3",
                 "verifier":7,"verifiedAt":"2026-01-01T00:00:00Z","revoked":false,
                 "cancellation":{"sourceKey":"reservation-cancellation:42:6:origin","decision":6,
                     "version":1,"receipt":"QA-DOC-618","holder":"Cường","destinationChanged":false}}
                """, PayoutEvidence.class);
    }

    @Test
    void oldAgreementAloneCannotAuthorizeCashOrSwitchToPayer() throws Exception {
        var r = sample("legacy");
        var e = unclassifiedAgreement();
        r.setPayoutEvidence(e);
        assertEquals(e.payer(), CancellationPayee.knownPayer(r));
        assertFalse(PayoutAuthority.valid(r));
        assertNull(CancellationPayee.view(r).holder());
        assertEquals(Boolean.TRUE,CancellationPayee.view(r).roleUnconfirmed());
        assertNull(CancellationPayee.view(r).deliveredTo());
        var manager = User.builder().type(UserType.ADMIN).build();
        manager.setId(8L);
        for (var denied : new VerifyPayoutRequest[]{check(r,null,null),check(r,"Cường",e.mandate()),
                agreementRequest(r,"HOLDER",e.mandate()),agreementRequest(r,"DELEGATE",e.mandate()),
                agreementRequest(r,"CONFIRM_DELEGATE","Thỏa thuận 21/12 mục 4")}) {
            assertThrows(AppException.class, () -> PayoutAuthority.verify(r,denied,manager,e.payerKey(),e.payer(),true,null));
        }
        for (String role : new String[]{"HOLDER","DELEGATE"}) {
            r.setPayoutEvidence(e);
            var clarified = PayoutAuthority.verify(r,agreementRequest(r,"CONFIRM_" + role,e.mandate()),manager,e.payerKey(),e.payer(),true,null);
            r.setPayoutEvidence(clarified);
            assertTrue(PayoutAuthority.valid(r));
            assertEquals(role.equals("HOLDER") ? "Cường" : e.payer(), CancellationPayee.view(r).holder());
            assertEquals(role.equals("DELEGATE"), CancellationPayee.view(r).proxy());
            assertEquals(8L, CancellationPayee.view(r).verifier());
            assertNull(CancellationPayee.view(r).roleUnconfirmed());
        }
    }

    @Test
    void paidLegacyAgreementKeepsDocumentedReceiverWithoutInventingEntitlement() throws Exception {
        var r = sample("legacy");
        var e = unclassifiedAgreement();
        r.setPayoutEvidence(e);
        r.setStatus(RefundStatus.SUCCEEDED);
        r.setActualRefundAmount(500000L);
        var history = CancellationPayee.view(r);
        assertNull(history.holder());
        assertEquals(Boolean.TRUE,history.roleUnconfirmed());
        assertEquals(e.receiver(),history.deliveredTo());
        assertEquals(e.mandate(),history.mandate());
        assertEquals(e.payer(),history.payer());
        assertSame(e,r.getPayoutEvidence());
    }

    @Test
    void changingDestinationDoesNotClarifyAnOldAgreementOrResetItsTerms() throws Exception {
        var r = sample("legacy");
        var e = unclassifiedAgreement();
        var actor = User.builder().type(UserType.ADMIN).build();
        actor.setId(8L);
        r.setPayoutEvidence(e.changeDestination());
        assertEquals(Boolean.TRUE,CancellationPayee.view(r).roleUnconfirmed());
        var v = agreementRequest(r,"CONFIRM_DELEGATE",e.mandate());
        var extended = new VerifyPayoutRequest(v.version(),v.paymentId(),v.amount(),v.channel(),v.payerKey(),v.payer(),
                v.receiver(),v.receiverKey(),v.basis(),v.mandate(),Instant.now().plusSeconds(3600),true,false,null,false,null);
        assertThrows(AppException.class, () -> PayoutAuthority.verify(r,extended,actor,e.payerKey(),e.payer(),true,null));
        r.setPayoutEvidence(e.invalidate());
        assertThrows(AppException.class, () -> PayoutAuthority.verify(r,v,actor,e.payerKey(),e.payer(),true,null));
    }
}
