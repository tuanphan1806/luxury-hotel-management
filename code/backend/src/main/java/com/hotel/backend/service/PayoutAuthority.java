package com.hotel.backend.service;

import com.hotel.backend.constant.*;
import com.hotel.backend.entity.*;
import com.hotel.backend.dto.request.VerifyPayoutRequest;
import com.hotel.backend.exception.*;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Eligibility is defined by the receipt, never by a room number or a booking contact. */
final class PayoutAuthority {
    private PayoutAuthority() {}

    static boolean ordinary(PaymentRefund r) {
        var p = r.getPaymentTransaction();
        if (p == null || StayRefundRights.assigned(r)) return false;
        if (p.getProvider() == PaymentProvider.CASH && p.getPurpose() == PaymentPurpose.WALK_IN)
            return true;
        return p.getProvider() == PaymentProvider.SEPAY && (p.getPurpose() == PaymentPurpose.FINAL_PAYMENT || p.getPurpose() == PaymentPurpose.WALK_IN)
                && (p.getStayTender() == null || p.getStayTender().slotId() == null)
                && p.getRoomFolioCollectionId() == null
                && (r.getSourceType() == RefundSourceType.CHECKOUT_OVERPAYMENT
                    || value(p.getReceivedAmount()) > value(p.getExpectedAmount())
                       && value(p.getExpectedAmount()) > 0 && r.getSourceType() != RefundSourceType.ACCEPTED_ALLOCATION);
    }

    private static long value(Long amount) { return amount == null ? 0 : amount; }
    static boolean required(PaymentRefund r) {
        return r.getPayoutEvidence() != null || ordinary(r)
                || (CancellationPayee.applies(r) && r.getStatus() != RefundStatus.SUCCEEDED);
    }
    static boolean blank(String value) { return value == null || value.isBlank(); }

    static boolean valid(PaymentRefund r) {
        if (!required(r)) return true;
        if (r.getStatus() == RefundStatus.SUCCEEDED && r.getPayoutEvidence() != null)
            return r.getActualRefundAmount() != null; // stored result is never a new permission
        return validAt(r, Instant.now());
    }

    static Instant payoutTime(PaymentRefund refund) {
        var now = Instant.now();
        // Cancellation QR verification in JSON must agree with the persisted start.
        return CancellationPayee.applies(refund) && !refund.requiresCashClaim() ? payoutStart(now) : now;
    }

    static Instant payoutStart(Instant now) {
        // Never let the database round a start into the future. Keep the actual
        // report, expiry, revocation and cash verification timestamps exact.
        return now.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    static boolean validAt(PaymentRefund r, Instant at) {
        if (!required(r)) return true;
        var e = r.getPayoutEvidence();
        var p = r.getPaymentTransaction();
        if (e == null || at == null || e.verifiedAt() == null || at.isBefore(e.verifiedAt())
                || (e.revoked() && (e.revokedAt() == null || !at.isBefore(e.revokedAt()))) || p == null || p.getReservation() == null
                || !Objects.equals(e.booking(), p.getReservation().getId())
                || (r.getReservation() != null && !Objects.equals(r.getReservation().getId(), e.booking()))
                || !Objects.equals(r.getId(),e.refund()) || !Objects.equals(p.getId(),e.payment())
                || !Objects.equals(r.getAmount(),e.amount()) || !r.getChannel().name().equals(e.channel())
                || blank(e.basis()) || blank(e.payerKey()) || blank(e.receiverKey()) || blank(e.receiver())
                || e.verifier() == null
                || (e.expires() != null && !at.isBefore(e.expires()))
                || (!Objects.equals(e.payerKey(),e.receiverKey()) && blank(e.mandate()))) return false;
        if (CancellationPayee.applies(r) || e.cancellation() != null) {
            if (!CancellationPayee.bound(r, e) || CancellationPayee.roleUnconfirmed(e)) return false;
        } else if (p.getCashOrigin() != null && !Objects.equals(p.getCashOrigin().key(),e.payerKey())) return false;
        if (e.receiverKey().equals(e.payerKey()) && !matches(e.payer(), e.receiver())) return false;
        if (p.getCashOrigin() != null && !matches(p.getCashOrigin().name(), e.payer())) return false;
        if (r.requiresCashClaim()) return e.account() == null;
        var account = r.getRecipient();
        return account != null && account.getPaymentRefund() != null && !blank(e.account())
                && r.getId().equals(account.getPaymentRefund().getId())
                && e.account().equals(account.getId()) && r.getRecipientCorrectionRequestedAt() == null
                && account.getStatus() != RefundRecipientStatus.SUPERSEDED;
    }

    /** Provider receipts carry seconds. Compare against the same second as the start,
     * but never extend validity past a revocation or an expiry. */
    static boolean occurredUnderAuthority(PaymentRefund r, Instant occurrence) {
        if (occurrence == null || r.getPayoutStartedAt() == null || occurrence.isAfter(Instant.now())) return false;
        var start = r.getPayoutStartedAt();
        if (r.getCashReadyAt() != null && r.getCashReadyAt().isAfter(start)) start = r.getCashReadyAt();
        var e = r.getPayoutEvidence();
        if (e != null && e.verifiedAt() != null && e.verifiedAt().isAfter(start)) start = e.verifiedAt();
        if (occurrence.isBefore(start)) {
            if (occurrence.getNano() != 0 || occurrence.getEpochSecond() != start.getEpochSecond()) return false;
            occurrence = start;
        }
        return validAt(r, occurrence);
    }

    static void require(PaymentRefund r) {
        if (!valid(r)) throw invalid("Chờ xác minh người nhận. Đối chiếu biên nhận gốc và quyền nhận trước khi giao.");
    }

    static AppException invalid(String message) { return new AppException(ErrorCode.INVALID_REQUEST, message); }

    static PayoutEvidence verify(PaymentRefund r, VerifyPayoutRequest v, User actor, String ownerKey, String owner,
                                 boolean mayDelegate, RefundDataCipher cipher) {
        var p = r.getPaymentTransaction();
        if (!v.verified() || blank(v.basis()) || v.basis().strip().length() < 4 || blank(v.receiver()) || blank(owner) || blank(ownerKey))
            throw invalid("Đối chiếu người nộp và chứng từ trước khi xác minh.");
        if (!ownerKey.equals(v.payerKey()) || !matches(owner,v.payer()))
            throw invalid("Người nộp không khớp nguồn tiền.");
        boolean proxy = !ownerKey.equals(v.receiverKey());
        if (proxy && (!mayDelegate || blank(v.mandate()) || actor.getType() != UserType.ADMIN
                || !CancellationPayee.acceptsRole(r, v)))
            throw invalid("Chưa có căn cứ nhận thay từ đúng người có quyền.");
        if (!proxy && (!matches(owner,v.receiver()) || !blank(v.mandate())))
            throw invalid("Người nhận không khớp người có quyền.");
        if (v.expires() != null && !v.expires().isAfter(Instant.now())) throw invalid("Căn cứ nhận tiền đã hết hạn.");
        var cancellation = CancellationPayee.applies(r) ? CancellationPayee.capture(r, v, actor, proxy) : null;
        String accountId = null;
        if (!r.requiresCashClaim()) {
            var a = r.getRecipient();
            var requested = v.account();
            if (a == null || requested == null || !matches(v.receiver(),requested.getAccountHolderName())
                    || !matches(v.receiver(),cipher.decrypt(a.getAccountHolderCiphertext()))
                    || !a.getBankCode().equals(VietQrBankCatalog.canonicalCode(requested.getBankCode()))
                    || !cipher.decrypt(a.getAccountNumberCiphertext()).equals(requested.getAccountNumber()))
                throw invalid("Tài khoản hoặc chủ tài khoản không khớp chứng từ đã đối chiếu.");
            accountId = a.getId();
        }
        return new PayoutEvidence(r.getId(), p.getId(), p.getReservation().getId(), r.getAmount(), r.getChannel().name(),
                ownerKey, owner.strip(), proxy ? "proxy-" + UUID.randomUUID() : ownerKey,
                cancellation != null && !proxy ? owner.strip() : v.receiver().strip(),
                v.basis().strip(), v.mandate(), v.expires(), accountId, actor.getId(), payoutTime(r), false, null, cancellation);
    }

    private static boolean matches(String a,String b) {
        return !blank(a) && !blank(b) && StayRefundRights.canonical(a).equals(StayRefundRights.canonical(b));
    }
}
