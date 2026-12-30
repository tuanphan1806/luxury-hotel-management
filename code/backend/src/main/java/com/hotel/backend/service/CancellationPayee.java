package com.hotel.backend.service;

import com.hotel.backend.constant.*;
import com.hotel.backend.dto.request.VerifyPayoutRequest;
import com.hotel.backend.dto.response.CancellationReceipt;
import com.hotel.backend.entity.*;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import static com.hotel.backend.service.PayoutAuthority.*;

/** Rules specific to the principal returned by the cancellation decision.
 * An excess transfer may carry the same cancellation id just for its notice. */
final class CancellationPayee {
    private CancellationPayee() {}

    private static final Set<String> METHODS = Set.of("ORIGINAL_RECEIPT", "BANK_RECORD", "DEPOSIT_REGISTER");
    // References in the hotel's signed authority or verified-contact register, not a free-text assertion.
    private static final Pattern AUTHORIZATION = Pattern.compile(
            "(?:Sổ ủy quyền|Sổ liên hệ|Thỏa thuận|Authority register|Contact register|Agreement) " +
            "\\d{1,2}/\\d{1,2}(?:/\\d{4})? (?:mục|entry) [1-9]\\d{0,5}",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    static boolean applies(PaymentRefund r) {
        return r.cancellationAllocation();
    }

    static boolean linked(PaymentRefund r) {
        if (!applies(r) || r.isVoidedByRestoration() || r.getStatus() == RefundStatus.CANCELLED) return false;
        var p = r.getPaymentTransaction();
        if (p == null || p.getId() == null || p.getReservation() == null || r.getReservation() == null
                || !Objects.equals(r.getReservation().getId(),p.getReservation().getId())
                || r.getReservation().getStatus() != ReservationStatus.CANCELLED
                || StayRefundRights.assigned(r)) return false;
        String prefix = "reservation-cancellation:" + p.getReservation().getId() + ":";
        return (prefix + p.getId()).equals(r.getSourceKey())
                || r.getCancellationId() != null && (prefix + r.getCancellationId() + ":" + p.getId()).equals(r.getSourceKey());
    }

    static String key(PaymentRefund r) {
        return "deposit:" + r.getId();
    }

    static boolean bound(PaymentRefund r, PayoutEvidence e) {
        var c = e == null ? null : e.cancellation();
        return c != null && linked(r) && Objects.equals(r.getId(),e.refund())
                && Objects.equals(r.getCancellationId(), c.decision())
                && r.getSourceKey().equals(c.sourceKey()) && key(r).equals(e.payerKey())
                && Objects.equals(e.payment(), r.getPaymentTransaction().getId())
                && Objects.equals(e.booking(),r.getReservation().getId())
                && e.amount() == r.getAmount() && e.channel().equals(r.getChannel().name())
                && c.version() != null && !blank(c.receipt())
                && c.receipt().equals(blank(r.getPaymentTransaction().getTxnRef())
                    ? r.getPaymentTransaction().getId() : r.getPaymentTransaction().getTxnRef())
                && (Objects.equals(e.payerKey(), e.receiverKey()) || recordedReference(e.mandate())) && !blank(e.basis()) && METHODS.contains(e.basis())
                && !blank(e.payer()) && e.verifier() != null && e.verifiedAt() != null;
    }

    static String knownPayer(PaymentRefund r) {
        var previous = r.getPayoutEvidence();
        if (bound(r, previous) && (!previous.revoked() || previous.cancellation().destinationChanged()))
            return previous.payer();
        var origin = r.getPaymentTransaction() == null ? null : r.getPaymentTransaction().getCashOrigin();
        return origin == null ? null : origin.name();
    }

    // Changing an account withdraws the payment instruction, not the underlying agreement.
    private static boolean keepsRight(PaymentRefund r, PayoutEvidence e) {
        return bound(r,e) && (!e.revoked() || e.cancellation().destinationChanged())
                && (e.expires() == null || e.expires().isAfter(java.time.Instant.now()));
    }

    static boolean agreement(String reference) {
        return reference != null && (reference.regionMatches(true,0,"Thỏa thuận ",0,11)
                || reference.regionMatches(true,0,"Agreement ",0,10));
    }

    static boolean acceptsRole(PaymentRefund r, VerifyPayoutRequest v) {
        if (applies(r) && agreement(v.mandate())) {
            var prior = r.getPayoutEvidence();
            if (roleUnconfirmed(prior) && keepsRight(r,prior)) {
                // A stale QR form could send HOLDER at the current version without asking.
                if ("CONFIRM_HOLDER".equals(v.receiverKey()) || "CONFIRM_DELEGATE".equals(v.receiverKey()))
                    return true;
                throw invalid("Mở lại phiếu và đối chiếu quyền nhận trên thỏa thuận cũ.");
            }
            return "HOLDER".equals(v.receiverKey()) || "DELEGATE".equals(v.receiverKey());
        }
        return "PROXY".equals(v.receiverKey());
    }

    // The old form only offered PROXY. Its holder was derived from the document title,
    // so it cannot distinguish a delegation from an assignment.
    static boolean roleUnconfirmed(PayoutEvidence e) {
        return e != null && e.cancellation() != null && e.cancellation().transferredRight() == null
                && agreement(e.mandate());
    }

    private static boolean transferred(PayoutEvidence e) {
        return Boolean.TRUE.equals(e.cancellation().transferredRight());
    }

    private static boolean recordedReference(String reference) {
        if (blank(reference) || !AUTHORIZATION.matcher(reference).matches()) return false;
        var date = reference.split(" ");
        var parts = date[date.length - 3].split("/");
        try {
            java.time.LocalDate.of(parts.length == 3 ? Integer.parseInt(parts[2]) : 2000,
                    Integer.parseInt(parts[1]),Integer.parseInt(parts[0]));
            return true;
        } catch (java.time.DateTimeException invalid) {
            return false;
        }
    }

    private static String canonicalRegister(String key) {
        // Stored keys already omit the localized entry label. Preserve date, optional year and entry number.
        if (key.startsWith("agreement ")) return "thỏa thuận " + key.substring("agreement ".length());
        if (key.startsWith("authority register ")) return "sổ ủy quyền " + key.substring("authority register ".length());
        if (key.startsWith("contact register ")) return "sổ liên hệ " + key.substring("contact register ".length());
        return key;
    }

    private static String registerKey(String ref) {
        // "1/2" and "01/02" are the same entry in the paper register.
        var words = ref.toLowerCase(java.util.Locale.ROOT).split(" ");
        var date = words[words.length-3].split("/");
        return canonicalRegister(String.join(" ", java.util.Arrays.copyOf(words, words.length-3)) + " " +
                Integer.parseInt(date[0]) + "/" + Integer.parseInt(date[1]) +
                (date.length == 3 ? "/" + date[2] : "") + " " + words[words.length-1]);
    }

    // A report by the operator can be reconciled by receipt. A bank conflict cannot.
    static boolean recordingExistingTransfer(PaymentRefund r) {
        var e = r.getPayoutEvidence();
        if (!applies(r) || r.requiresCashClaim() || r.getBankPayoutUserId() == null
                || (!r.isAwaitingBankConfirmation() && !r.isAwaitingStaffConfirmation())
                || r.getActualRefundAmount() != null || r.getManualTransferredAtUtc() != null
                || e == null || e.revoked() || !validAt(r,r.getPayoutStartedAt())) return false;
        if (!r.isPayoutReconciliationRequired())
            return e.expires() != null && !e.expires().isAfter(java.time.Instant.now());
        var reported = e.cancellation().uncertainAt();
        return reported != null && !reported.isBefore(r.getPayoutStartedAt());
    }

    static PayoutEvidence.Cancellation capture(PaymentRefund r, VerifyPayoutRequest v, User actor, boolean proxy) {
        if (!linked(r) || !key(r).equals(v.payerKey()) || blank(v.basis()) || !METHODS.contains(v.basis())
                || !Objects.equals(r.getVersion(), v.version()) || !Objects.equals(r.getAmount(),v.amount())
                || !Objects.equals(r.getPaymentTransaction().getId(),v.paymentId())
                || !Objects.equals(r.getChannel().name(),v.channel()))
            throw invalid("Chưa xác minh được người nhận. Vui lòng đối chiếu chứng từ cọc của đúng phiếu.");
        if (proxy && (actor.getType() != UserType.ADMIN || !recordedReference(v.mandate())))
            throw invalid("Đối chiếu thỏa thuận hoặc mục sổ xác nhận từ người có quyền cho đúng khoản hoàn.");
        var prior = r.getPayoutEvidence();
        var retired = new java.util.HashSet<String>();
        if (bound(r,prior)) {
            prior.cancellation().retiredMandates().stream().map(CancellationPayee::canonicalRegister).forEach(retired::add);
            if (!blank(prior.mandate()) && (!keepsRight(r,prior) || !proxy
                    || !registerKey(prior.mandate()).equals(registerKey(v.mandate()))))
                retired.add(registerKey(prior.mandate()));
        }
        if (proxy && retired.contains(registerKey(v.mandate())))
            throw invalid("Căn cứ đã hết hiệu lực. Cần đối chiếu xác nhận mới cho đúng khoản.");
        boolean transfer = proxy && ("HOLDER".equals(v.receiverKey()) || "CONFIRM_HOLDER".equals(v.receiverKey()));
        // An active ambiguous reference can be clarified once, without replacing its
        // beneficiary, register entry or expiry. Revocation still retires the reference.
        if (keepsRight(r,prior) && roleUnconfirmed(prior)
                && (!proxy || !registerKey(prior.mandate()).equals(registerKey(v.mandate()))))
            throw invalid("Đối chiếu vai trò người nhận trên đúng thỏa thuận đã lưu trước khi chi.");
        if (keepsRight(r,prior) && transferred(prior)
                && (!proxy || !Objects.equals(prior.mandate(), v.mandate())
                || !Objects.equals(prior.expires(),v.expires())
                || !StayRefundRights.canonical(prior.receiver()).equals(StayRefundRights.canonical(v.receiver()))))
            throw invalid("Đang có thỏa thuận còn hiệu lực. Đối chiếu đúng người có quyền trước khi chi.");
        if (keepsRight(r,prior) && proxy && prior.mandate() != null && registerKey(prior.mandate()).equals(registerKey(v.mandate()))
                && ((!roleUnconfirmed(prior) && transferred(prior) != transfer) || !Objects.equals(prior.expires(),v.expires())
                || !StayRefundRights.canonical(prior.receiver()).equals(StayRefundRights.canonical(v.receiver()))))
            throw invalid("Căn cứ đã lưu chỉ áp dụng cho người nhận và thời hạn đã xác minh.");
        if (v.payer().strip().length() < 2 || v.receiver().strip().length() < 2)
            throw invalid("Cần họ tên người nộp và người nhận.");
        var p = r.getPaymentTransaction();
        String ref = p.getTxnRef();
        if (blank(ref)) ref = p.getId();
        if (r.requiresCashClaim() && v.account() != null)
            throw invalid("Kênh chi không khớp với khoản hoàn.");
        return new PayoutEvidence.Cancellation(r.getSourceKey(), r.getCancellationId(), r.getVersion(),
                ref, transfer ? v.receiver().strip() : v.payer().strip(), false, retired, null, transfer);
    }

    static CancellationReceipt view(PaymentRefund r) {
        if (!applies(r)) return null;
        var e = r.getPayoutEvidence();
        boolean paid = r.getStatus() == RefundStatus.SUCCEEDED;
        boolean recorded = bound(r,e);
        var c = recorded ? e.cancellation() : null;
        boolean usable = recorded && (paid ? r.getActualRefundAmount() != null
                : keepsRight(r,e) || recordingExistingTransfer(r));
        boolean unconfirmed = usable && roleUnconfirmed(e);
        boolean delegated = usable && !unconfirmed && !e.payerKey().equals(e.receiverKey()) && !transferred(e);
        var p = r.getPaymentTransaction();
        return new CancellationReceipt(r.getCancellationId(), recorded ? c.receipt() : p == null ? null : p.getTxnRef(),
                recorded ? c.version() : null, paid ? (usable ? e.payer() : null) : knownPayer(r),
                recorded && (usable || knownPayer(r) != null) ? e.basis() : null, usable && !unconfirmed ? c.holder() : null,
                usable ? e.receiver() : null, delegated, usable ? e.mandate() : null,
                usable ? e.verifier() : null, usable ? e.verifiedAt() : null,
                paid && usable ? e.receiver() : null,
                paid ? (r.requiresCashClaim() ? r.getCashClaimUserId() : r.getBankPayoutUserId()) : null,
                paid ? r.getManualTransferredAtUtc() : null, r.getCompletionMethod(), r.getCashClaimShiftId(),
                r.getCashSource(), paid, linked(r), unconfirmed ? Boolean.TRUE : null);
    }
}
