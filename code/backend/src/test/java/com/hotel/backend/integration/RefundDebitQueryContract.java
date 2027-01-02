package com.hotel.backend.integration;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.hotel.backend.constant.FinancialPostingKind;
import com.hotel.backend.constant.FinancialSourceType;
import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.RefundChannel;
import com.hotel.backend.constant.RefundStatus;
import com.hotel.backend.entity.CancellationDebitDecision;
import com.hotel.backend.entity.FinancialJournalEntry;
import com.hotel.backend.entity.PaymentRefund;
import com.hotel.backend.entity.PaymentProviderEvent;
import com.hotel.backend.entity.User;
import com.hotel.backend.repository.PaymentProviderEventRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static com.hotel.backend.constant.FinancialPostingKind.*;
import static com.hotel.backend.constant.PaymentProviderEventStatus.*;
import static org.junit.jupiter.api.Assertions.*;

/** Same payout guards against the H2 model and the migrated PostgreSQL schema. */
interface RefundDebitQueryContract {
    String RF = "RFQ000000000000001";
    String OTHER = "RFQ000000000000002";
    Instant WHEN = Instant.parse("2026-11-23T07:00:00Z");

    private static PaymentProviderEvent receipt(EntityManager em, String code, String direction) {
        String id = UUID.randomUUID().toString();
        var e = PaymentProviderEvent.builder().provider(PaymentProvider.SEPAY)
                .providerEventId(id).dedupKey(id).payloadHash("a".repeat(64))
                .status(REVIEW_REQUIRED).transferType(direction).paymentCode(code)
                .receivedAtUtc(WHEN).providerOccurredAtUtc(WHEN).amount(50000L).build();
        em.persist(e);
        return e;
    }

    private static FinancialJournalEntry post(EntityManager em, PaymentProviderEvent e,
            FinancialPostingKind kind, FinancialJournalEntry reversed) {
        var day = LocalDate.of(2026, 11, 23);
        var entry = FinancialJournalEntry.builder().entryNumber(UUID.randomUUID().toString())
                .businessDate(day).originalBusinessDate(day).occurredAtUtc(WHEN).postedAtUtc(WHEN)
                .sourceType(FinancialSourceType.PAYMENT_PROVIDER_EVENT).sourceId(e.getId())
                .postingKind(kind).providerEvent(e).reversalOfEntry(reversed).currency("VND")
                .description("Debit query fixture").totalDebit(BigDecimal.ZERO).totalCredit(BigDecimal.ZERO)
                .detailJson(JsonNodeFactory.instance.objectNode()).createdAtUtc(WHEN).build();
        em.persist(entry);
        return entry;
    }

    @Test
    @Transactional
    default void locksOnlyExactMovementsInIdOrderAndKeepsDisputes(@Autowired EntityManager em,
            @Autowired PaymentProviderEventRepository events) {
        var debit = receipt(em, OTHER, "OuT");
        debit.setRefundAttempt(RF + " TK3");
        var incoming = receipt(em, null, "in");
        incoming.setRefundAttempt(RF + " TK3");
        var disputed = receipt(em, OTHER, "in");
        disputed.setStatus(IGNORED);
        disputed.getDisputedRefundCodes().add(RF);
        var conflict = receipt(em, RF, null);
        conflict.setLastError("SEPAY_RECEIPT_CONFLICT");
        receipt(em, RF, "in");
        receipt(em, RF, null);
        receipt(em, null, "out").setRefundAttempt(RF + "X TK3");
        receipt(em, null, "out").setRefundAttempt("X" + RF + " TK3");
        em.flush();
        em.clear();

        assertTrue(events.hasDebitEvidence(OTHER, List.of(REVIEW_REQUIRED)));
        assertTrue(events.hasDebitEvidence(RF, List.of(IGNORED)));
        assertFalse(events.hasDebitEvidence(RF, List.of(PROCESSED)));
        assertFalse(events.hasDebitEvidence(RF, List.of()));
        var rows = events.lockMovements(RF);
        assertEquals(Stream.of(debit, incoming, disputed, conflict).map(PaymentProviderEvent::getId).sorted().toList(),
                rows.stream().map(PaymentProviderEvent::getId).toList());
        rows.forEach(row -> assertEquals(LockModeType.PESSIMISTIC_WRITE, em.getLockMode(row)));
        assertEquals(Stream.of(debit, disputed, conflict).map(PaymentProviderEvent::getId).sorted().toList(),
                events.cancellationDebits(RF).stream().map(PaymentProviderEvent::getId).sorted().toList());
    }

    @Test
    @Transactional
    default void dismissalDoesNotClearAnIncompleteOrObservedDebit(@Autowired EntityManager em,
            @Autowired PaymentProviderEventRepository events) {
        var event = receipt(em, RF, "out");
        event.setStatus(IGNORED);
        event.setReviewedAtUtc(WHEN);
        event.setCompactPayloadHash("b".repeat(64));
        event.setProviderTxnId(" ");
        assertTrue(events.hasOutgoingRefundEvidence(RF));
        event.setProviderTxnId("bank-id");
        assertFalse(events.hasOutgoingRefundEvidence(RF));
        event.setProviderOccurredAtUtc(WHEN.plusSeconds(1));
        assertTrue(events.hasOutgoingRefundEvidence(RF));
        event.setVerifiedReceiptHash("c".repeat(64));
        assertFalse(events.hasOutgoingRefundEvidence(RF));

        var original = post(em, event, PROVIDER_CASH_OBSERVED, null);
        assertTrue(events.hasOutgoingRefundEvidence(RF));
        assertEquals(List.of(event), events.cancellationDebits(RF));
        assertEquals(List.of(event), events.unallocatedDebits(RF, ""));
        assertTrue(events.unallocatedDebits(RF, event.getId()).isEmpty());
        post(em, event, REVERSAL, original);
        assertFalse(events.hasOutgoingRefundEvidence(RF));
        assertTrue(events.cancellationDebits(RF).isEmpty());
        assertTrue(events.unallocatedDebits(RF, "").isEmpty());
    }

    @Test
    @Transactional
    default void legacyNoticeRequiresSameMerchantReferenceAndCompatibleEvidence(@Autowired EntityManager em,
            @Autowired PaymentProviderEventRepository events) {
        var bank = receipt(em, null, "out");
        bank.setMerchantAccountId("merchant");
        bank.setBankReferenceCode("  Ref-01");
        post(em, bank, PROVIDER_CASH_OBSERVED, null);
        var notice = receipt(em, RF, " OUT ");
        notice.setLastError("SEPAY_INVALID_WEBHOOK");
        notice.setMerchantAccountId("merchant");
        notice.setBankReferenceCode("ref-01 ");
        notice.setAmount(null);

        assertEquals(List.of(bank), events.unallocatedDebits(RF, ""));
        assertTrue(events.unallocatedDebits(RF, bank.getId()).isEmpty());
        notice.setProviderOccurredAtUtc(null);
        assertTrue(events.unallocatedDebits(RF, "").isEmpty());
        notice.setAmount(bank.getAmount());
        assertEquals(List.of(bank), events.unallocatedDebits(RF, ""));
        notice.setProviderOccurredAtUtc(WHEN.plusSeconds(1));
        assertTrue(events.unallocatedDebits(RF, "").isEmpty());
        notice.setProviderOccurredAtUtc(WHEN);
        notice.setAmount(bank.getAmount() + 1);
        assertTrue(events.unallocatedDebits(RF, "").isEmpty());
        notice.setAmount(bank.getAmount());
        notice.setMerchantAccountId("other");
        assertTrue(events.unallocatedDebits(RF, "").isEmpty());
        notice.setMerchantAccountId("merchant");
        notice.setBankReferenceCode("ref-02");
        assertTrue(events.unallocatedDebits(RF, "").isEmpty());
        notice.setBankReferenceCode("ref-01");
        notice.setProviderTxnId("identified");
        assertTrue(events.unallocatedDebits(RF, "").isEmpty());
        notice.setProviderTxnId(null);
        assertEquals(List.of(bank), events.unallocatedDebits(RF, ""));
        post(em, bank, REFUND_ALLOCATED, null);
        assertTrue(events.unallocatedDebits(RF, "").isEmpty());
    }

    @Test
    @Transactional
    default void decisionsAndReversalsReleaseOnlyTheAffectedEvent(@Autowired EntityManager em,
            @Autowired PaymentProviderEventRepository events) {
        var reviewer = User.builder().fullName("QA").username("debit-qa").email("debit-qa@example.invalid").build();
        em.persist(reviewer);
        var source = receipt(em, null, "in");
        var refund = PaymentRefund.builder().providerEvent(source).provider(PaymentProvider.SEPAY)
                .channel(RefundChannel.MANUAL_BANK_TRANSFER).status(RefundStatus.PROCESSING)
                .refundCode(RF).requestId("debit-qa").amount(50000L).requestedAmount(50000L).build();
        em.persist(refund);
        var open = receipt(em, RF, "out");
        for (String finding : List.of("NOT_DEBITED", "RETURNED", "BANK_DELAY", "PENDING")) {
            var reviewed = receipt(em, RF, "out");
            em.persist(CancellationDebitDecision.builder().eventId(reviewed.getId()).refundId(refund.getId())
                    .reviewerId(reviewer.getId()).reviewedAt(WHEN).finding(finding).evidence("query fixture")
                    .detailJson(JsonNodeFactory.instance.objectNode()).build());
            var pending = events.cancellationDebits(RF);
            assertTrue(pending.contains(open));
            assertEquals("PENDING".equals(finding), pending.contains(reviewed), finding);
        }

        var unrelated = receipt(em, OTHER, "out");
        var posting = post(em, unrelated, PROVIDER_CASH_OBSERVED, null);
        post(em, open, REVERSAL, posting);
        assertTrue(events.cancellationDebits(RF).contains(open));
        assertEquals(List.of(unrelated), events.unallocatedDebits(OTHER, ""));
        post(em, unrelated, PAYMENT_ALLOCATED, null);
        assertTrue(events.unallocatedDebits(OTHER, "").isEmpty());
    }
}
