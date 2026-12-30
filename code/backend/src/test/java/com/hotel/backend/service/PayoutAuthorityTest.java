package com.hotel.backend.service;

import com.hotel.backend.constant.*;
import com.hotel.backend.dto.request.VerifyPayoutRequest;
import com.hotel.backend.entity.*;
import com.hotel.backend.exception.AppException;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class PayoutAuthorityTest {
    private PaymentRefund receipt() {
        Reservation stay = new Reservation();
        stay.setId(8L);
        var p = PaymentTransaction.builder().id("r8").purpose(PaymentPurpose.WALK_IN)
                .provider(PaymentProvider.CASH).reservation(stay).build();
        p.setCashOrigin(new CashOrigin("guest-1","QA A", 6L, 7L, 0L,"GROUP"));
        return PaymentRefund.builder().paymentTransaction(p).id("f8").amount(120000L)
                .channel(RefundChannel.CASH_AT_COUNTER).status(RefundStatus.REQUESTED).build();
    }

    private VerifyPayoutRequest check(String name, String key, String mandate, Instant end) {
        return new VerifyPayoutRequest(0L,"r8",120000L,"CASH_AT_COUNTER","guest-1","QA A",
                name,key,"receipt-8",mandate,end,true,false,null,false,null);
    }

    @Test void bothOperatorsMustRespectReceiptAndProxy() {
        var r = receipt();
        var staff = User.builder().type(UserType.STAFF).build();
        var admin = User.builder().type(UserType.ADMIN).build();
        staff.setId(7L);
        admin.setId(9L);
        assertFalse(PayoutAuthority.valid(r));
        for (var actor : new User[]{staff,admin}) {
            assertThrows(AppException.class, () -> PayoutAuthority.verify(r,check("QA B","guest-1",null,null),
                    actor,"guest-1","QA A",true,null));
            var actual = PayoutAuthority.verify(r,check("QA A","guest-1",null,null),actor,"guest-1","QA A",true,null);
            r.setPayoutEvidence(actual);
            assertTrue(PayoutAuthority.valid(r));
            r.setAmount(119999L);
            assertFalse(PayoutAuthority.valid(r));
            r.setAmount(120000L);
        }
        var proxy = check("QA B","PROXY","mandate-8",Instant.now().plusSeconds(90));
        assertThrows(AppException.class, () -> PayoutAuthority.verify(r,proxy,staff,"guest-1","QA A",true,null));
        assertThrows(AppException.class, () -> PayoutAuthority.verify(r,check("QA B","PROXY","mandate-8",Instant.EPOCH),
                admin,"guest-1","QA A",true,null));
        r.setPayoutEvidence(PayoutAuthority.verify(r,proxy,admin,"guest-1","QA A",true,null));
        assertTrue(PayoutAuthority.valid(r));
        var prior = r.getPayoutEvidence().verifiedAt();
        r.setPayoutEvidence(r.getPayoutEvidence().invalidate());
        assertFalse(PayoutAuthority.valid(r));
        assertFalse(PayoutAuthority.validAt(r, prior.minusSeconds(1)));
        assertFalse(PayoutAuthority.validAt(r, r.getPayoutEvidence().revokedAt()));
    }

    @Test void wholeBookingQrIsCheckedWithOrWithoutStayInstruction() {
        var r = receipt();
        var p = r.getPaymentTransaction();
        p.setCashOrigin(null);
        p.setProvider(PaymentProvider.SEPAY);
        p.setPurpose(PaymentPurpose.FINAL_PAYMENT);
        r.setSourceType(RefundSourceType.CHECKOUT_OVERPAYMENT);
        r.setChannel(RefundChannel.MANUAL_BANK_TRANSFER);
        assertFalse(PayoutAuthority.valid(r));
        p.setStayTender(new StayTender(null,null,null,1L,2L,3L,Map.of(),Map.of()));
        assertFalse(PayoutAuthority.valid(r));
        p.setStayTender(new StayTender(1L,2L,"A",1L,2L,3L,Map.of(),Map.of()));
        assertFalse(PayoutAuthority.required(r));
    }

    @Test void compareBankSecondsWithOriginalStartAndMandateWindow() {
        var r = receipt();
        var admin = User.builder().type(UserType.ADMIN).build();
        admin.setId(3L);
        var start = Instant.now();
        var e = PayoutAuthority.verify(r,check("QA A","guest-1",null,null),admin,"guest-1","QA A",true,null);
        r.setPayoutEvidence(e);
        r.setPayoutStartedAt(e.verifiedAt());
        assertFalse(PayoutAuthority.occurredUnderAuthority(r,start.minusSeconds(1)));
        assertTrue(PayoutAuthority.occurredUnderAuthority(r,Instant.ofEpochSecond(e.verifiedAt().getEpochSecond())));
        r.setPayoutEvidence(e.invalidate());
        assertFalse(PayoutAuthority.occurredUnderAuthority(r,r.getPayoutEvidence().revokedAt()));
    }

    @Test void revocationDoesNotKeepTheDisputedPayerAsTheOnlyChoice() {
        var r = receipt();
        var admin = User.builder().type(UserType.ADMIN).build();
        admin.setId(3L);
        var e = PayoutAuthority.verify(r,check("QA A","guest-1",null,null),admin,"guest-1","QA A",true,null);
        r.setPayoutEvidence(e);
        org.junit.jupiter.api.Assertions.assertEquals("QA A",PaymentRefundService.documentedPayer(r));
        r.setPayoutEvidence(e.invalidate());
        org.junit.jupiter.api.Assertions.assertNull(PaymentRefundService.documentedPayer(r));
        org.junit.jupiter.api.Assertions.assertEquals("QA A", r.getPaymentTransaction().getCashOrigin().name());
    }
}
