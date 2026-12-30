package com.hotel.backend.controller;

import com.hotel.backend.dto.request.CashDeskRequest;
import com.hotel.backend.dto.response.ManualRefundDetailsResponse;
import com.hotel.backend.entity.ReservationRestoration;
import com.hotel.backend.entity.User;
import com.hotel.backend.service.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/reservation-operations")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('STAFF','ADMIN')")
public class ReservationRecoveryController {
    private final ReservationCancellationService cancellations;
    private final BookingNoticeService notices;
    private final RefundRecipientAccessService recipientAccess;
    private final PaymentRefundService refunds;
    private final IdempotencyService idempotency;
    private final com.hotel.backend.repository.ReservationRestorationRepository requests;

    public record Reason(@NotBlank @Size(max=500) String reason) {}
    public record Restore(@NotNull Long cancellationId, @NotBlank @Size(max=500) String reason,
            @NotBlank @Size(max=100) String contact, boolean consent) {}
    public record Version(@NotNull Long version, @Size(max=64) String screen,
            @Valid com.hotel.backend.dto.request.VerifyPayoutRequest verification) {}

    public record RecipientContact(@NotNull Long version, @NotNull Boolean paused, @Size(max=500) String reason) {}

    @PostMapping("/{id}/refunds/{refundId}/recipient-contact")
    @PreAuthorize("hasRole('ADMIN')")
    public void changeRecipientContact(@PathVariable long id, @PathVariable String refundId,
            @Valid @RequestBody RecipientContact request) {
        cancellations.changeRecipientContact(id, refundId, request.version(), request.paused(), request.reason());
    }

    public record Correction(@NotNull Long version, @NotNull Boolean confirmedUnpaid, @Size(max=500) String note) {}

    @PostMapping("/{id}/refunds/{refundId}/recipient-correction")
    @PreAuthorize("hasRole('ADMIN')")
    public BookingNoticeService.CorrectionResult correct(@PathVariable long id, @PathVariable String refundId,
            @Valid @RequestBody Correction request) {
        return notices.requestCorrection(id, refundId, request.version(), request.confirmedUnpaid(), request.note());
    }

    @GetMapping("/{id}/refunds/{refundId}/recipient-account")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<RefundRecipientAccessService.Account> currentAccount(@PathVariable long id, @PathVariable String refundId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(recipientAccess.current(id, refundId));
    }

    @GetMapping("/{id}/recipient-history")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<RefundRecipientAccessService.Version>> recipientHistory(@PathVariable long id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(recipientAccess.history(id));
    }

    @GetMapping("/{id}/recipient-history/{recipientId}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<RefundRecipientAccessService.Account> historicalAccount(@PathVariable long id, @PathVariable String recipientId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(recipientAccess.historical(id, recipientId));
    }

    @GetMapping("/{id}/cancellation")
    public ReservationCancellationService.Details details(@PathVariable long id) { return cancellations.details(id); }

    @GetMapping("/index")
    public Map<String,List<Long>> index() { return cancellations.index(); }

    @GetMapping("/pending-restorations")
    public List<Long> pending() { return cancellations.pending(); }

    @PostMapping("/{id}/finalize")
    public void finalizeLegacy(@PathVariable long id, @Valid @RequestBody Reason body, @AuthenticationPrincipal User user) {
        cancellations.finishLegacy(id, body.reason(), user.getUsername());
    }

    @PostMapping("/{id}/restorations")
    public ReservationRestoration request(@PathVariable long id, @Valid @RequestBody Restore body,
            @RequestHeader("Idempotency-Key") String key, @AuthenticationPrincipal User user) {
        return idempotency.execute(key, "REQUEST_RESTORATION", idempotency.actorScope(user, null),
                Map.of("bookingId",id,"request",body), "RESTORATION",
                () -> cancellations.request(id, body.cancellationId(), body.reason(), body.contact(), body.consent(), user.getUsername()),
                r -> r.getId().toString(), ref -> requests.findById(Long.valueOf(ref)).orElseThrow());
    }

    @PostMapping("/{id}/restorations/{requestId}/{action:approve|reject}")
    @PreAuthorize("hasRole('ADMIN')")
    public ReservationRestoration decision(@PathVariable long id, @PathVariable long requestId, @PathVariable String action,
            @Valid @RequestBody Reason body, @AuthenticationPrincipal User user) {
        return cancellations.decide(id, requestId, action, body.reason(), user.getUsername());
    }

    @PostMapping("/{id}/restorations/{requestId}/withdraw")
    public ReservationRestoration withdraw(@PathVariable long id, @PathVariable long requestId,
            @Valid @RequestBody Reason body, @AuthenticationPrincipal User user) {
        return cancellations.decide(id, requestId, "withdraw", body.reason(), user.getUsername());
    }

    @PostMapping("/{id}/notices/{noticeId}/resend")
    public void resend(@PathVariable long id, @PathVariable long noticeId, @RequestHeader("Idempotency-Key") UUID key) {
        notices.resend(id, noticeId, key.toString());
    }

    // Older dashboard tabs may still submit this retired action.
    @PostMapping("/{id}/replacement")
    public ResponseEntity<Map<String, String>> replacementRetired() {
        return ResponseEntity.status(HttpStatus.GONE).body(Map.of("message",
                "Đã bỏ thao tác liên kết đơn. Vui lòng tải lại hồ sơ hủy."));
    }

    @PostMapping("/{id}/refunds/{refundId}/verify-unpaid")
    @PreAuthorize("hasRole('ADMIN')")
    public void verify(@PathVariable long id, @PathVariable String refundId, @Valid @RequestBody Reason body, @AuthenticationPrincipal User user) {
        cancellations.verifyNoPayout(id, refundId, body.reason(), user.getUsername());
    }

    public record Resume(@NotBlank @Size(max=500) String reason, Long version) {}

    @PostMapping("/{id}/refunds/{refundId}/resume")
    @PreAuthorize("hasRole('ADMIN')")
    public void resume(@PathVariable long id, @PathVariable String refundId, @Valid @RequestBody Resume body,
                       @AuthenticationPrincipal User user,
                       @RequestHeader(value="Idempotency-Key",required=false) String key) {
        if (body.version()==null) {
            cancellations.resumeVerifiedPayout(id, refundId, body.reason(), null, user);
            return;
        }
        idempotency.execute(key,"CANCELLATION_DEBIT_REOPEN",idempotency.actorScope(user,null),
                Map.of("booking",id,"id",refundId,"request",body),"PAYMENT_REFUND",
                () -> {
                    cancellations.resumeVerifiedPayout(id, refundId, body.reason(), body.version(), user);
                    return refundId;
                }, value -> value, value -> value);
    }

    @PostMapping("/refunds/{refundId}/begin")
    public ManualRefundDetailsResponse begin(@PathVariable String refundId, @Valid @RequestBody Version body, @AuthenticationPrincipal User user) {
        return refunds.beginBankPayout(refundId, body.version(), user, body.screen(), body.verification());
    }

    @PostMapping("/refunds/{refundId}/cash-status")
    public com.hotel.backend.dto.response.PaymentRefundResponse status(@PathVariable String refundId,
            @Valid @RequestBody CashDeskRequest body, @AuthenticationPrincipal User user) {
        return refunds.cashStatus(refundId, body.screen(), user);
    }

    @PostMapping("/refunds/{refundId}/review-debit")
    @PreAuthorize("hasRole('ADMIN')")
    public com.hotel.backend.dto.response.PaymentRefundResponse reviewDebit(@PathVariable String refundId,
            @Valid @RequestBody com.hotel.backend.dto.request.ReviewBankDebitRequest request,
            @RequestHeader("Idempotency-Key") String key, @AuthenticationPrincipal User user) {
        return idempotency.execute(key,"CANCELLATION_DEBIT_REVIEW",idempotency.actorScope(user,null),
                Map.of("id",refundId,"request",request),"PAYMENT_REFUND",
                () -> refunds.reviewDebit(refundId,request,user),r -> refundId,refunds::getById);
    }

    @PostMapping("/refunds/{refundId}/review-cash")
    public com.hotel.backend.dto.response.PaymentRefundResponse reconcileCash(@PathVariable String refundId,
            @Valid @RequestBody com.hotel.backend.dto.request.CashReviewRequest body, @AuthenticationPrincipal User user) {
        return refunds.reviewCash(refundId, body, user);
    }

    @PostMapping("/refunds/{refundId}/release-cash")
    @PreAuthorize("hasRole('ADMIN')")
    public com.hotel.backend.dto.response.PaymentRefundResponse releaseCash(@PathVariable String refundId,
            @Valid @RequestBody CashDeskRequest body, @AuthenticationPrincipal User user) {
        return refunds.releaseCashPayout(refundId, body, user);
    }

    @PostMapping("/refunds/{refundId}/begin-cash")
    public com.hotel.backend.dto.response.PaymentRefundResponse beginCash(@PathVariable String refundId,
            @Valid @RequestBody CashDeskRequest body, @AuthenticationPrincipal User user) {
        return refunds.beginCashPayout(refundId, body, user);
    }

    @PostMapping("/refunds/{refundId}/verify-payout")
    public com.hotel.backend.dto.response.PaymentRefundResponse verifyPayout(@PathVariable String refundId,
            @Valid @RequestBody com.hotel.backend.dto.request.VerifyPayoutRequest body, @AuthenticationPrincipal User user) {
        return refunds.verifyPayout(refundId, body, user);
    }
}
