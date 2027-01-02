package com.hotel.backend.repository;

import com.hotel.backend.constant.FinancialPostingKind;
import com.hotel.backend.constant.PaymentProviderEventStatus;
import com.hotel.backend.entity.CancellationDebitDecision;
import com.hotel.backend.entity.FinancialJournalEntry;
import com.hotel.backend.entity.PaymentProviderEvent;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.ParameterExpression;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import lombok.RequiredArgsConstructor;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import static com.hotel.backend.constant.FinancialPostingKind.PAYMENT_ALLOCATED;
import static com.hotel.backend.constant.FinancialPostingKind.PROVIDER_CASH_OBSERVED;
import static com.hotel.backend.constant.FinancialPostingKind.REFUND_ALLOCATED;
import static com.hotel.backend.constant.FinancialPostingKind.REVERSAL;

/**
 * Build the correlated debit predicates directly. Parsing their nested HQL variants
 * during repository bootstrap retained a large parser cache on the 512 MiB service.
 * Criteria nodes belong to one statement only, never to the singleton repository.
 */
@RequiredArgsConstructor
class RefundDebitQueriesImpl implements RefundDebitQueries {
    private final EntityManager em;

    @Override
    public boolean hasDebitEvidence(String code, Collection<PaymentProviderEventStatus> statuses) {
        var q = new DebitQuery<>(em, Integer.class);
        return exists(q, code, q.event.get("status").in(statuses));
    }

    @Override
    public boolean hasOutgoingRefundEvidence(String code) {
        var q = new DebitQuery<>(em, Integer.class);
        // A queue decision cannot authorize a second transfer.
        return exists(q, code, q.cb.or(q.activeDebit(), q.unallocated()));
    }

    private boolean exists(DebitQuery<Integer> q, String code, Predicate condition) {
        q.query.select(q.cb.literal(1)).where(q.outgoing(), condition);
        return !em.createQuery(q.query).setParameter(q.code, code).setMaxResults(1).getResultList().isEmpty();
    }

    @Override
    public List<PaymentProviderEvent> lockMovements(String code) {
        var q = new DebitQuery<>(em, PaymentProviderEvent.class);
        var cb = q.cb;
        var e = q.event;
        var incoming = cb.and(cb.like(e.get("refundAttempt"), cb.concat(q.code, " TK%")),
                cb.equal(cb.lower(e.get("transferType")), "in"));
        // Lock all candidate events in the same order as webhook corrections, before the refund.
        q.query.select(e).where(cb.or(q.outgoing(), incoming)).orderBy(cb.asc(e.get("id")));
        return em.createQuery(q.query).setParameter(q.code, code)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
    }

    @Override
    public List<PaymentProviderEvent> cancellationDebits(String code) {
        var q = new DebitQuery<>(em, PaymentProviderEvent.class);
        var cb = q.cb;
        // A dismissal alone is not a reversal. Only a documented correction releases a debit.
        q.query.select(q.event).where(q.outgoing(), cb.or(q.activeDebit(), q.posted(PROVIDER_CASH_OBSERVED)),
                cb.not(q.reviewed()), cb.not(q.reversedForSameEvent()));
        return em.createQuery(q.query).setParameter(q.code, code).getResultList();
    }

    @Override
    public List<PaymentProviderEvent> unallocatedDebits(String code, String own) {
        var q = new DebitQuery<>(em, PaymentProviderEvent.class);
        var ownId = q.cb.parameter(String.class);
        q.query.select(q.event).where(q.cb.or(q.outgoing(), q.legacyMatch()),
                q.cb.notEqual(q.event.get("id"), ownId), q.unallocated());
        return em.createQuery(q.query).setParameter(q.code, code).setParameter(ownId, own).getResultList();
    }

    private static final class DebitQuery<T> {
        private final CriteriaBuilder cb;
        private final CriteriaQuery<T> query;
        private final Root<PaymentProviderEvent> event;
        private final ParameterExpression<String> code;

        DebitQuery(EntityManager em, Class<T> resultType) {
            cb = em.getCriteriaBuilder();
            query = cb.createQuery(resultType);
            event = query.from(PaymentProviderEvent.class);
            code = cb.parameter(String.class);
        }

        // Conflicting RF and attempt references must both block payout. Only an exact
        // prefix is valid here, so a code containing a LIKE metacharacter stays literal.
        Predicate outgoing() {
            var direction = cb.lower(event.get("transferType"));
            var unknownDirection = cb.and(conflict(event), cb.not(cb.coalesce(direction, "").in("in", "out")));
            var referenced = cb.or(cb.equal(event.get("paymentCode"), code),
                    cb.equal(cb.locate(event.get("refundAttempt"), cb.concat(code, " TK")), 1));
            return cb.or(cb.isMember(code, event.<Set<String>>get("disputedRefundCodes")),
                    cb.and(cb.or(cb.equal(direction, "out"), unknownDirection), referenced));
        }

        private Predicate conflict(Root<PaymentProviderEvent> e) {
            return e.get("lastError").in("SEPAY_INVALID_WEBHOOK", "SEPAY_RECEIPT_CONFLICT");
        }

        // Older clients could dismiss an incomplete debit and clear lastError.
        Predicate activeDebit() {
            var e = event;
            var incomplete = cb.or(e.get("providerTxnId").isNull(), cb.equal(cb.trim(e.get("providerTxnId")), ""),
                    e.get("amount").isNull(), e.get("providerOccurredAtUtc").isNull(),
                    cb.greaterThan(e.<Instant>get("providerOccurredAtUtc"), e.get("receivedAtUtc")));
            var dismissed = cb.and(e.get("lastError").isNull(), e.get("reviewedAtUtc").isNotNull(),
                    e.get("compactPayloadHash").isNotNull(), e.get("verifiedReceiptHash").isNull(),
                    e.get("paymentTransaction").isNull(), incomplete);
            return cb.or(cb.isNotEmpty(e.<Set<String>>get("disputedRefundCodes")),
                    cb.notEqual(e.get("status"), PaymentProviderEventStatus.IGNORED), dismissed);
        }

        Predicate posted(FinancialPostingKind... kinds) {
            var sq = query.subquery(Integer.class);
            var entry = sq.from(FinancialJournalEntry.class);
            sq.select(cb.literal(1)).where(cb.equal(entry.get("providerEvent"), event),
                    entry.get("postingKind").in((Object[]) kinds));
            return cb.exists(sq);
        }

        Predicate unallocated() {
            return cb.and(posted(PROVIDER_CASH_OBSERVED),
                    cb.not(posted(REVERSAL, REFUND_ALLOCATED, PAYMENT_ALLOCATED)));
        }

        Predicate reviewed() {
            var sq = query.subquery(Integer.class);
            var decision = sq.from(CancellationDebitDecision.class);
            sq.select(cb.literal(1)).where(cb.equal(decision.get("eventId"), event.get("id")),
                    decision.get("finding").in("NOT_DEBITED", "RETURNED", "BANK_DELAY"));
            return cb.exists(sq);
        }

        Predicate reversedForSameEvent() {
            var sq = query.subquery(Integer.class);
            var reversal = sq.from(FinancialJournalEntry.class);
            sq.select(cb.literal(1)).where(cb.equal(reversal.get("providerEvent"), event),
                    cb.equal(reversal.get("postingKind"), REVERSAL),
                    cb.equal(reversal.get("reversalOfEntry").get("providerEvent"), event));
            return cb.exists(sq);
        }

        // An ID-less legacy notice can veto another payout, never authorize an allocation.
        // Require the merchant, reference and at least one of amount/time without contradiction.
        Predicate legacyMatch() {
            var sq = query.subquery(Integer.class);
            var n = sq.from(PaymentProviderEvent.class);
            var sameTime = cb.equal(n.get("providerOccurredAtUtc"), event.get("providerOccurredAtUtc"));
            var sameAmount = cb.equal(n.get("amount"), event.get("amount"));
            var reference = cb.trim(n.get("bankReferenceCode"));
            sq.select(cb.literal(1)).where(
                    cb.equal(n.get("paymentCode"), code), n.get("providerTxnId").isNull(),
                    cb.notEqual(n.get("id"), event.get("id")), conflict(n),
                    cb.coalesce(cb.lower(cb.trim(n.get("transferType"))), "").in("out", ""),
                    cb.equal(n.get("provider"), event.get("provider")),
                    cb.equal(n.get("merchantAccountId"), event.get("merchantAccountId")),
                    cb.equal(cb.upper(reference), cb.upper(cb.trim(event.get("bankReferenceCode")))),
                    cb.notEqual(reference, ""),
                    cb.or(cb.and(sameAmount, cb.or(n.get("providerOccurredAtUtc").isNull(), sameTime)),
                            cb.and(n.get("amount").isNull(), sameTime)));
            return cb.and(cb.equal(cb.lower(event.get("transferType")), "out"),
                    event.get("bankReferenceCode").isNotNull(), cb.exists(sq));
        }
    }
}
