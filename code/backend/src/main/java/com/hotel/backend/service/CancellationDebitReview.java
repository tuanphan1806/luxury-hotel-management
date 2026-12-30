package com.hotel.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.backend.config.SePayConfig;
import com.hotel.backend.constant.*;
import com.hotel.backend.dto.request.ReviewBankDebitRequest;
import com.hotel.backend.dto.response.BankDebitReview;
import com.hotel.backend.entity.*;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;

import static com.hotel.backend.dto.request.ReviewBankDebitRequest.Finding.*;

/** Decisions about an observed transfer only. Never sends money or issues a QR. */
@Service
@RequiredArgsConstructor
public class CancellationDebitReview {
    private final PaymentProviderEventRepository events;
    private final CancellationDebitDecisionRepository decisions;
    private final FinancialJournalService journal;
    private final SePayConfig config;
    private final SePayEventIdentity identity;
    private final RefundDataCipher cipher;
    private final ObjectMapper mapper;

    private static AppException invalid(String message) {
        return new AppException(ErrorCode.INVALID_REQUEST, message);
    }

    private record Movements(List<PaymentProviderEvent> out, List<PaymentProviderEvent> in,
                             List<CancellationDebitDecision> history, String snapshot) {}

    private Movements movements(PaymentRefund r) {
        var outgoing = events.cancellationDebits(r.getRefundCode()).stream()
                .filter(e -> r.getCompletionProviderEvent() == null ||
                        !e.getId().equals(r.getCompletionProviderEvent().getId())).toList();
        var incoming = events.pendingReturns(r.getRefundCode());
        var history = decisions.findByRefundIdOrderById(r.getId());
        String state = Stream.concat(outgoing.stream(), incoming.stream())
                .map(e -> e.getId()+"/"+e.getVersion()+"/"+e.getStatus()).sorted()
                .collect(java.util.stream.Collectors.joining(","));
        String snapshot = identity.sha256(r.getId()+"/"+r.getVersion()+"/"+r.getRecipientQrVersion()
                +"/"+r.getRecipient().getId()+"/"+r.getRecipient().getVersion()+"/"+state);
        return new Movements(outgoing,incoming,history,snapshot);
    }

    private static boolean wrong(List<CancellationDebitDecision> records, String id) {
        return records.stream().anyMatch(d -> d.getEventId().equals(id) && d.getFinding().equals("WRONG_DESTINATION"));
    }

    private String attempt(PaymentRefund r) {
        return r.getRefundCode()+" TK"+r.getRecipientQrVersion();
    }

    private boolean bankRecord(PaymentProviderEvent e) {
        String account = org.springframework.util.StringUtils.hasText(config.getMerchantBankAccount())
                ? config.getMerchantBankAccount() : config.getQrBankAccount();
        return e.getProvider() == PaymentProvider.SEPAY && e.getPaymentTransaction() == null &&
                identity.merchantAccountId(account).equals(e.getMerchantAccountId()) &&
                e.getProviderOccurredAtUtc() != null && !e.getProviderOccurredAtUtc().isAfter(Instant.now())
                && e.getBankReferenceCode() != null && !e.getBankReferenceCode().isBlank()
                && (e.getStatus() == PaymentProviderEventStatus.REVIEW_REQUIRED ||
                    e.getStatus() == PaymentProviderEventStatus.IGNORED) && journal.unallocated(e);
    }

    // A whole-second bank timestamp cannot establish ordering within that second.
    // When the bank supplies a fraction, preserve it in both display eligibility and posting checks.
    private static boolean precedes(Instant eventTime, Instant earlier) {
        return eventTime.getEpochSecond()<earlier.getEpochSecond() ||
                (eventTime.getNano()!=0 && eventTime.isBefore(earlier));
    }

    private boolean matchesReturn(PaymentRefund r, PaymentProviderEvent credit, Movements m) {
        if (!attempt(r).equals(credit.getRefundAttempt()) || !bankRecord(credit) || m.out.size()!=1) return false;
        var outgoing = m.out.get(0);
        return current(r,outgoing,m) && !precedes(credit.getProviderOccurredAtUtc(),outgoing.getProviderOccurredAtUtc());
    }

    private boolean current(PaymentRefund r, PaymentProviderEvent e, Movements m) {
        if (r.getPayoutStartedAt() == null || r.getRecipientQrVersion() == null ||
                r.getBankPayoutUserId() == null || !Objects.equals(r.getAmount(),e.getAmount())
                || !bankRecord(e) || precedes(e.getProviderOccurredAtUtc(),r.getPayoutStartedAt()))
            return false;
        if (e.getRefundAttempt() != null) return attempt(r).equals(e.getRefundAttempt());
        // For pre-upgrade observations there is no signed revision in storage.
        // Only an independent trace of the single original instruction may establish it.
        return m.out.size()==1 && m.history.stream().noneMatch(d -> "REOPEN".equals(d.getFinding()));
    }

    private BankDebitReview.Movement line(PaymentProviderEvent e, boolean eligible, boolean wrongDestination) {
        return new BankDebitReview.Movement(e.getId(),e.getVersion(),e.getBankReferenceCode(),
                e.getAmount(),e.getProviderOccurredAtUtc(),e.getReceivedAtUtc(),e.getRefundAttempt(),
                eligible,e.getRefundAttempt()==null,wrongDestination);
    }

    BankDebitReview view(PaymentRefund r, boolean admin) {
        if (!r.cancellationAllocation() || r.requiresCashClaim() || r.getRecipient()==null) return null;
        var m = movements(r);
        if (m.out.isEmpty() && m.in.isEmpty() && m.history.isEmpty()) return null;
        var history = m.history.stream().map(d -> {
            var detail = d.getDetailJson();
            return new BankDebitReview.Decision(d.getFinding(),d.getReviewedAt(),d.getReviewerId(),
                    detail.path("reference").asText(),admin ? d.getEvidence() : null,
                    detail.path("amount").asLong(),detail.path("revision").asLong(),detail.hasNonNull("operator") ? detail.get("operator").asLong() : null,
                    detail.hasNonNull("started") ? Instant.parse(detail.get("started").asText()) : null,
                    detail.hasNonNull("occurred") ? Instant.parse(detail.get("occurred").asText()) : null);
        }).toList();
        boolean pending = !m.out.isEmpty() || !m.in.isEmpty();
        boolean wrong = m.out.stream().anyMatch(e -> wrong(m.history,e.getId()));
        boolean reopen = !pending && r.getStatus()==RefundStatus.FAILED && r.getNoPayoutVerifiedAt()!=null
                && !r.isPayoutReconciliationRequired() && !r.isVoidedByRestoration();
        long out = m.out.stream().mapToLong(e -> Objects.requireNonNullElse(e.getAmount(),0L)).sum();
        long in = m.in.stream().filter(c -> matchesReturn(r,c,m))
                .mapToLong(e -> Objects.requireNonNullElse(e.getAmount(),0L)).sum();
        var evidence = r.getPayoutEvidence();
        var captured = evidence==null ? null : evidence.cancellation();
        return new BankDebitReview(m.snapshot, captured==null ? null : captured.holder(),
                captured==null ? null : evidence.receiver(), captured==null ? null : evidence.mandate(),
                captured==null ? null : captured.uncertainAt(),wrong,reopen,pending,r.disbursedAmount()>0 ? 0 : r.getAmount(),
                out-in, m.out.stream().map(e -> line(e,current(r,e,m),wrong(m.history,e.getId()))).toList(),
                m.in.stream().map(e -> line(e,matchesReturn(r,e,m),false)).toList(),
                history);
    }

    void reopen(PaymentRefund r, Long version, User actor) {
        var m = movements(r);
        if (!Objects.equals(r.getVersion(),version) || !m.in.isEmpty() || !m.out.isEmpty() ||
                m.history.isEmpty() || r.getNoPayoutVerifiedAt()==null || r.isPayoutReconciliationRequired())
            throw invalid("Đọc lại khoản hoàn và kiểm tra báo nợ trước khi mở lại.");
        var last = m.history.get(m.history.size()-1);
        var previous = events.findById(last.getEventId()).orElseThrow();
        if (previous.getStatus()!=PaymentProviderEventStatus.PROCESSED ||
                !Set.of("RETURNED","NOT_DEBITED","REOPEN").contains(last.getFinding()) ||
                !Objects.equals(previous.getPaymentCode(),r.getRefundCode()))
            throw invalid("Kết quả ngân hàng chưa loại trừ khả năng chi muộn.");
        decision(r,previous,"REOPEN","Đã kiểm tra lại kết quả và nghĩa vụ còn mở",actor.getId(),List.of());
    }

    private ReviewBankDebitRequest.Confirmation required(ReviewBankDebitRequest.Finding finding) {
        return switch(finding) {
            case BANK_DELAY -> ReviewBankDebitRequest.Confirmation.ORIGINAL_PAYMENT_AND_DESTINATION;
            case NOT_DEBITED -> ReviewBankDebitRequest.Confirmation.REJECTED_NO_LATE_DEBIT;
            case RETURNED -> ReviewBankDebitRequest.Confirmation.RETURN_FINAL_NO_LATE_DEBIT;
            case WRONG_DESTINATION -> ReviewBankDebitRequest.Confirmation.VERIFIED_MISDIRECTED;
            case PENDING -> null;
        };
    }

    private void validateReference(ReviewBankDebitRequest req, PaymentProviderEvent e) {
        if (req.confirmation()!=required(req.finding()))
            throw invalid("Cần kết quả xác minh của ngân hàng, mã gửi yêu cầu chưa đủ căn cứ.");
        String reference = Objects.toString(req.evidence(),"").strip();
        if (reference.length()<5 || reference.length()>160 || reference.matches(".*[0-9]{10,}.*"))
            throw invalid("Ghi căn cứ đối soát. Không nhập số tài khoản hoặc thông tin riêng.");
        if (req.finding()==PENDING) return;
        String key = reference.toUpperCase(Locale.ROOT);
        if (!key.matches("(?=.*[0-9])(?=.*[A-Z])[A-Z0-9][A-Z0-9/._-]{5,79}") ||
                key.equalsIgnoreCase(e.getBankReferenceCode()) || key.equalsIgnoreCase(e.getPaymentCode()) ||
                decisions.existsByEvidenceKey(key))
            throw invalid("Cần mã kết quả tra soát độc lập, chưa dùng cho kết luận khác.");
    }

    private void decision(PaymentRefund r, PaymentProviderEvent e, String finding, String evidence,
                          Long reviewer, List<PaymentProviderEvent> returns) {
        var detail = mapper.createObjectNode().put("booking",r.getReservation().getId())
                .put("source",r.getSourceKey()).put("payment",r.getPaymentTransaction().getId())
                .put("cancellation",r.getCancellationId()).put("refundVersion",r.getVersion())
                .put("recipient",r.getRecipient().getId()).put("recipientVersion",r.getRecipient().getVersion())
                .put("revision",r.getRecipientQrVersion()).put("operator",r.getBankPayoutUserId())
                .put("attempt",e.getRefundAttempt()).put("amount",e.getAmount()).put("reference",e.getBankReferenceCode())
                .put("eventVersion",e.getVersion()).put("before",e.getStatus().name())
                .put("refundBefore",r.getStatus().name()).put("refundAmount",r.getAmount());
        if (!finding.equals("REOPEN") && !finding.equals("PENDING"))
            detail.put("confirmation",required(ReviewBankDebitRequest.Finding.valueOf(finding)).name());
        if (r.getPayoutStartedAt()!=null) detail.put("started",r.getPayoutStartedAt().toString());
        if (e.getProviderOccurredAtUtc()!=null) detail.put("occurred",e.getProviderOccurredAtUtc().toString());
        if (e.getReceivedAtUtc()!=null) detail.put("received",e.getReceivedAtUtc().toString());
        if (r.getProofAsset()!=null) detail.put("proof",r.getProofAsset().getId());
        detail.set("authority",mapper.valueToTree(r.getPayoutEvidence()));
        detail.set("credits",mapper.valueToTree(returns.stream().map(PaymentProviderEvent::getId).toList()));
        decisions.saveAndFlush(CancellationDebitDecision.builder().refundId(r.getId()).eventId(e.getId())
                .reviewerId(reviewer).reviewedAt(Instant.now()).detailJson(detail).finding(finding).evidence(evidence)
                .evidenceKey(finding.equals("PENDING") || finding.equals("REOPEN") ? null : evidence.toUpperCase(Locale.ROOT))
                .build());
        r.setDebitReviewSequence(Objects.requireNonNullElse(r.getDebitReviewSequence(),0L)+1);
    }

    private void resolved(PaymentProviderEvent e, User actor, String finding) {
        e.setStatus(PaymentProviderEventStatus.PROCESSED);
        e.setReviewedAtUtc(Instant.now());
        e.setReviewedBy(actor.getUsername());
        e.setReviewNote("Đối soát trên phiếu hoàn · "+finding);
        e.setProcessedAtUtc(Instant.now());
        e.setNextRetryAtUtc(null);
    }

    private void requireCredits(PaymentRefund r, PaymentProviderEvent out, Movements m) {
        if (m.in.isEmpty() || m.out.size()!=1 ||
                m.in.stream().anyMatch(c -> !matchesReturn(r,c,m)) ||
                m.in.stream().mapToLong(PaymentProviderEvent::getAmount).reduce(0L,Math::addExact)!=out.getAmount())
            throw invalid("Tiền về chưa đủ hoặc chưa khớp đúng lần chi. Giữ chờ đối soát.");
    }

    /** Caller holds the provider events, reservation and refund, in that order. */
    PaymentProviderEvent apply(PaymentRefund r, ReviewBankDebitRequest req, User actor) {
        if (!r.cancellationAllocation() || r.requiresCashClaim() || !CancellationPayee.linked(r)
                || r.getRecipient()==null || req.finding()==null ||
                !Objects.equals(r.getVersion(),req.version()) || !Objects.equals(r.getRecipientQrVersion(),req.revision())
                || !Objects.equals(r.getRecipient().getId(),req.recipientId())
                || !Objects.equals(r.getRecipient().getVersion(),req.recipientVersion()))
            throw invalid("Phiếu hoặc tài khoản đã đổi. Mở lại để kiểm tra.");
        var m = movements(r);
        var e = m.out.stream().filter(row -> row.getId().equals(req.eventId())).findFirst()
                .orElseThrow(() -> invalid("Chưa xác định được báo nợ trên đúng phiếu."));
        if (!m.snapshot.equals(req.snapshot()) || !e.getVersion().equals(req.eventVersion()) ||
                (e.getStatus()!=PaymentProviderEventStatus.REVIEW_REQUIRED && e.getStatus()!=PaymentProviderEventStatus.IGNORED))
            throw invalid("Giao dịch đã thay đổi. Đọc lại phiếu trước khi kết luận.");
        validateReference(req,e);
        var finding = req.finding();
        boolean progress = finding==PENDING || finding==WRONG_DESTINATION;
        boolean paid = r.getStatus()==RefundStatus.SUCCEEDED;
        if (finding==WRONG_DESTINATION && (!current(r,e,m) || paid))
            throw invalid("Cần xác định đúng lần chi trước khi ghi nhận sai đích.");
        if (!progress) {
            if (!current(r,e,m) || events.legacyPayoutHold(r)
                    || (!paid && !r.isAwaitingBankConfirmation())
                    || (paid && (finding!=BANK_DELAY || r.getCompletionProviderEvent()!=null ||
                    r.getCompletionMethod()!=RefundCompletionMethod.MANUAL_FALLBACK ||
                    r.getProofAsset()==null || r.getManualTransferredAtUtc()==null ||
                    r.getManualTransferredAtUtc().getEpochSecond()!=e.getProviderOccurredAtUtc().getEpochSecond() ||
                    !Objects.equals(r.getActualRefundAmount(),r.getAmount()))))
                throw invalid("Chưa xác minh được đúng lần chuyển ban đầu. Không chi tiếp.");
            if (finding==RETURNED) requireCredits(r,e,m);
            else if (!m.in.isEmpty() || (m.out.size()!=1 && finding!=BANK_DELAY) || wrong(m.history,e.getId()))
                throw invalid("Còn giao dịch khác hoặc chuyển nhầm cần làm rõ.");
            if (finding==BANK_DELAY && (!PayoutAuthority.occurredUnderAuthority(r,e.getProviderOccurredAtUtc())
                    || !StayRefundRights.canonical(r.getPayoutEvidence().receiver()).equals(
                        StayRefundRights.canonical(cipher.decrypt(r.getRecipient().getAccountHolderCiphertext())))))
                throw invalid("Không đủ căn cứ xác minh người nhận đúng thời điểm chuyển.");
        }
        decision(r,e,finding.name(),req.evidence().strip(),actor.getId(),finding==RETURNED?m.in:List.of());
        if (progress) return e;
        if (finding==RETURNED) {
            for (var credit : m.in) {
                journal.clearObservation(r,credit,e,false,finding.name());
                resolved(credit,actor,finding.name());
            }
        }
        if (finding!=BANK_DELAY || paid)
            journal.clearObservation(r,e,e,finding!=RETURNED,paid ? "ALREADY_POSTED" : finding.name());
        resolved(e,actor,finding.name());
        return e;
    }
}
