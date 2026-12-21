package com.hotel.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.backend.entity.PaymentRefund;
import com.hotel.backend.config.SePayConfig;
import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.PaymentPurpose;
import com.hotel.backend.constant.PaymentStatus;
import com.hotel.backend.constant.PaymentProviderEventStatus;
import com.hotel.backend.constant.RefundChannel;
import com.hotel.backend.constant.RefundStatus;
import com.hotel.backend.constant.RefundSourceType;
import com.hotel.backend.constant.ReservationStatus;
import com.hotel.backend.constant.ReservationAuditAction;
import com.hotel.backend.dto.request.SePayWebhookRequest;
import com.hotel.backend.dto.request.SePayEventMatchRequest;
import com.hotel.backend.dto.request.SePayEventIgnoreRequest;
import com.hotel.backend.dto.request.SePayEventRefundRequest;
import com.hotel.backend.dto.request.ManualPaymentReconciliationRequest;
import com.hotel.backend.dto.response.SePayApiTransaction;
import com.hotel.backend.dto.response.SePayPaymentInstructions;
import com.hotel.backend.dto.response.SePayReviewEventResponse;
import com.hotel.backend.dto.response.PaymentRefundResponse;
import com.hotel.backend.dto.response.PaymentResponse;
import com.hotel.backend.entity.PaymentTransaction;
import com.hotel.backend.entity.PaymentProviderEvent;
import com.hotel.backend.entity.Reservation;
import com.hotel.backend.entity.User;
import com.hotel.backend.event.CheckoutReconciliationChangedEvent;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.repository.PaymentTransactionRepository;
import com.hotel.backend.repository.RoomFolioCollectionRepository;
import com.hotel.backend.repository.PaymentProviderEventRepository;
import com.hotel.backend.repository.PaymentRefundRepository;
import com.hotel.backend.repository.ReservationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.util.UriComponentsBuilder;

import jakarta.persistence.EntityManager;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j(topic = "SEPAY-SERVICE")
@Service
@RequiredArgsConstructor
public class SePayService {
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.hotel.backend.service.StaySettlementService settlements;

    private static final Pattern PAYMENT_CODE = Pattern.compile("(?i)LP[0-9A-Z]{8,38}");
    private static final Pattern REFUND_CODE = Pattern.compile(
            "(?i)(?<![0-9A-Z])RF[0-9A-Z]{16}(?=$|[^0-9A-Z]|TK[0-9]+(?![0-9A-Z]))");
    private static final EnumSet<RefundStatus> DEBIT_MATCH_STATUSES = EnumSet.of(
            RefundStatus.AWAITING_CUSTOMER_INFO,
            RefundStatus.REQUESTED,
            RefundStatus.PROCESSING,
            RefundStatus.READY_FOR_MANUAL_TRANSFER,
            RefundStatus.SUCCEEDED);
    private static final ZoneId HOTEL_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private final SePayConfig config;
    private final ObjectMapper objectMapper;
    private final EntityManager entityManager;
    private final PaymentTransactionRepository transactionRepository;
    private final PaymentProviderEventRepository providerEventRepository;
    private final PaymentRefundRepository refundRepository;
    private final PaymentProviderEventService providerEventService;
    private final ReservationRepository reservationRepository;
    private final PaymentReservationPort reservationService;
    private final PaymentRefundService paymentRefundService;
    private final ReservationAuditService reservationAuditService;
    private final ApplicationEventPublisher eventPublisher;
    private final SePayWebhookAuthenticator webhookAuthenticator;
    private final SePayEventIdentity eventIdentity;
    private final FinancialJournalService financialJournalService;
    private final RoomFolioCollectionRepository folioCollections;
    private final PaymentSessionExpiryService expiryService;

    public void validateCheckoutConfig() {
        validateQrConfig();
        if (config.getPaymentTimeoutMinutes() <= 0) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "SEPAY_PAYMENT_TIMEOUT_MINUTES phải lớn hơn 0");
        }
        if (config.getWebhookRateLimitPerMinute() <= 0) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "SEPAY_WEBHOOK_RATE_LIMIT_PER_MINUTE phải lớn hơn 0");
        }
        if (config.getRefundWebhookTimeoutMinutes() <= 0) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "SEPAY_REFUND_WEBHOOK_TIMEOUT_MINUTES phải lớn hơn 0");
        }
        boolean webhookReady = hasText(config.getWebhookApiKey())
                || hasText(config.getWebhookSecret());
        boolean reconciliationReady = config.isReconciliationEnabled()
                && hasText(config.getApiAccessToken());
        if (!webhookReady && !reconciliationReady) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "SePay chưa có kênh xác nhận giao dịch: cần SEPAY_WEBHOOK_SECRET, "
                            + "SEPAY_WEBHOOK_API_KEY hoặc bật đối soát với SEPAY_API_ACCESS_TOKEN");
        }
    }

    private void validateQrConfig() {
        if (!hasText(config.getQrBankAccount()) || !hasText(config.getQrBankCode())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Thiếu SEPAY_QR_BANK_ACCOUNT hoặc SEPAY_QR_BANK_CODE");
        }
        if (!config.getQrBankAccount().matches("[A-Za-z0-9]{1,19}")) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "SEPAY_QR_BANK_ACCOUNT chỉ được chứa chữ/số và tối đa 19 ký tự");
        }
        if (!config.getQrBankCode().matches("[A-Za-z0-9]{3,20}")) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "SEPAY_QR_BANK_CODE chỉ được chứa chữ/số từ 3 đến 20 ký tự");
        }
    }

    public String newPaymentCode(Long bookingId) {
        String random = UUID.randomUUID().toString().replace("-", "")
                .substring(0, 6).toUpperCase(Locale.ROOT);
        return ("LP" + bookingId + Long.toString(System.currentTimeMillis(), 36) + random)
                .toUpperCase(Locale.ROOT);
    }

    public LocalDateTime newExpiryTime() {
        return LocalDateTime.now().plusMinutes(config.getPaymentTimeoutMinutes());
    }

    public SePayPaymentInstructions instructionsFor(PaymentTransaction transaction) {
        if (transaction == null || transaction.getProvider() != PaymentProvider.SEPAY) {
            return null;
        }
        validateQrConfig();
        long expectedAmount = transaction.getExpectedAmount() != null
                ? transaction.getExpectedAmount() : transaction.getAmount();
        String qrCodeUrl = UriComponentsBuilder.fromUriString(config.getQrBaseUrl())
                .queryParam("acc", config.getQrBankAccount())
                .queryParam("bank", config.getQrBankCode())
                .queryParam("amount", expectedAmount)
                .queryParam("des", transaction.getTxnRef())
                .queryParam("template", safeTemplate(config.getQrTemplate()))
                .queryParam("showinfo", true)
                .queryParamIfPresent("holder", optional(config.getQrAccountHolder()))
                .queryParamIfPresent("store", optional(config.getStoreName()))
                .build()
                .encode()
                .toUriString();
        return new SePayPaymentInstructions(
                qrCodeUrl,
                transaction.getTxnRef(),
                config.getQrBankAccount(),
                config.getQrBankCode(),
                config.getQrBankName(),
                config.getQrAccountHolder(),
                expectedAmount,
                transaction.getExpiresAt());
    }

    public boolean verifyWebhookSignature(byte[] rawBody, String signature, String timestampValue) {
        return webhookAuthenticator.verifySignature(rawBody, signature, timestampValue);
    }

    /**
     * HMAC-SHA256 is the recommended webhook contract. API Key remains a
     * supported alternative. When an API Key is configured, never downgrade to
     * HMAC after a bad Authorization header because that would weaken the
     * explicitly selected authentication mode.
     */
    public boolean verifyWebhookAuthentication(
            byte[] rawBody,
            String authorization,
            String signature,
            String timestampValue) {
        return webhookAuthenticator.verifyAuthentication(
                rawBody, authorization, signature, timestampValue);
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> handleWebhook(byte[] rawBody) {
        try {
            SePayWebhookRequest payload = objectMapper.readValue(rawBody, SePayWebhookRequest.class);
            // The Dashboard's "Test send" is a signed connectivity probe, not a
            // bank transaction.  It deliberately uses a synthetic merchant
            // account (currently 0000000000), so acknowledge only the provider's
            // explicit test markers and never ingest it into the financial ledger.
            // Real events with a mismatched account still fail in processIncoming.
            if (isProviderTestWebhook(payload)) {
                return Map.of("success", true, "message", "provider_test_acknowledged");
            }
            String outcome = processIncoming(
                    payload.getId() != null ? String.valueOf(payload.getId()) : null,
                    payload.getReferenceCode(),
                    payload.getAccountNumber(),
                    payload.getTransferType(),
                    payload.getTransferAmount(),
                    payload.getAccumulated(),
                    payload.getCode(),
                    payload.getContent(),
                    payload.getGateway(),
                    payload.getTransactionDate(),
                    "sepay_webhook",
                    eventIdentity.sha256(rawBody));
            return Map.of("success", true, "message", outcome);
        } catch (java.io.IOException exception) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Payload webhook SePay không hợp lệ");
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void reconcile(SePayApiTransaction transaction) {
        if (transaction == null) return;
        long transferAmount = transferAmount(transaction);
        long accumulated = transaction.accumulated() != null
                ? transaction.accumulated().longValue() : 0L;
        processIncoming(
                transaction.id(),
                transaction.referenceNumber(),
                transaction.accountNumber(),
                transaction.transferType(),
                transferAmount,
                accumulated,
                transaction.code(),
                transaction.transactionContent(),
                transaction.bankBrandName(),
                transaction.transactionDate(),
                "sepay_reconciliation",
                eventIdentity.sha256(String.join("|",
                        value(transaction.id()),
                        value(transaction.referenceNumber()),
                        value(transaction.accountNumber()),
                        value(transaction.transactionContent()),
                        String.valueOf(transferAmount))));
    }

    private boolean cancellationDebit(PaymentProviderEvent e) {
        String code = e.getPaymentCode();
        if ("in".equalsIgnoreCase(e.getTransferType()) && code == null && e.getRefundAttempt() != null)
            code = e.getRefundAttempt().split(" ")[0];
        else if (!"out".equalsIgnoreCase(e.getTransferType())) return false;
        return hasText(code) && refundRepository.findByRefundCode(code)
                .filter(r -> r.cancellationAllocation() && !r.requiresCashClaim()).isPresent();
    }

    @Transactional(readOnly = true)
    public List<SePayReviewEventResponse> getReviewQueue() {
        return providerEventRepository.findByProviderAndStatusOrderByCreatedAtAsc(
                        PaymentProvider.SEPAY,
                        PaymentProviderEventStatus.REVIEW_REQUIRED)
                .stream()
                .map(e -> SePayReviewEventResponse.from(e, cancellationDebit(e)))
                .toList();
    }

    public record ReviewPage(List<SePayReviewEventResponse> items, long total, int pages) {}

    @Transactional(readOnly = true)
    public ReviewPage reviewPage(String term, int page, int size) {
        if (term.length() > 128 || size < 1 || size > 50 || page < 0 || (long) page * size > Integer.MAX_VALUE) {
            throw new AppException(ErrorCode.INVALID_REQUEST);
        }
        var rows = providerEventRepository.reviewPage(PaymentProvider.SEPAY,
                PaymentProviderEventStatus.REVIEW_REQUIRED, term.trim(), PageRequest.of(page, size));
        return new ReviewPage(rows.stream().map(e -> SePayReviewEventResponse.from(e, cancellationDebit(e)))
                .toList(), rows.getTotalElements(), rows.getTotalPages());
    }

    public record MatchTarget(String transactionId, String transactionReference, String reservationCode,
                              Long amount, PaymentStatus status, LocalDateTime createdAt) {}

    // Exact, unique QR reference or internal ID. Matching still requires an explicit choice and PATCH.
    @Transactional(readOnly = true)
    public List<MatchTarget> matchTargets(String code) {
        if (code.isBlank() || code.length() > 128) throw new AppException(ErrorCode.INVALID_REQUEST);
        return java.util.stream.Stream.of(transactionRepository.findByTxnRef(code.trim()),
                        transactionRepository.findById(code.trim()))
                .flatMap(java.util.Optional::stream)
                .filter(tx -> tx.getProvider() == PaymentProvider.SEPAY)
                .map(tx -> new MatchTarget(tx.getId(), tx.getTxnRef(), tx.getReservation().getReservationCode(),
                        tx.getAmount(), tx.getStatus(), tx.getCreatedAt()))
                .distinct().toList();
    }

    @Transactional(readOnly = true)
    public SePayReviewEventResponse getReviewEvent(String eventId) {
        PaymentProviderEvent event = providerEventRepository.findById(eventId)
                .filter(item -> item.getProvider() == PaymentProvider.SEPAY)
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy sự kiện SePay"));
        return SePayReviewEventResponse.from(event, cancellationDebit(event));
    }

    public record CheckoutLink(String eventId, String bankReference, String providerEventId,
                               Instant occurredAtUtc, Long amount, String transactionId, String transactionReference) {}

    @Transactional(readOnly = true)
    public List<CheckoutLink> checkoutLinks(Long reservationId) {
        var targets = transactionRepository.findByReservationId(reservationId).stream()
                .filter(t -> t.getProvider() == PaymentProvider.SEPAY
                        && t.getPurpose() == PaymentPurpose.FINAL_PAYMENT
                        && (t.getStatus() == PaymentStatus.PENDING || t.getStatus() == PaymentStatus.CANCELLED))
                .toList();
        if (targets.isEmpty()) return List.of();
        return providerEventRepository.findByProviderAndStatusOrderByCreatedAtAsc(
                        PaymentProvider.SEPAY, PaymentProviderEventStatus.REVIEW_REQUIRED).stream()
                .filter(e -> !cancellationDebit(e))
                .flatMap(e -> targets.stream().filter(t -> isCheckoutLink(e, t, reservationId))
                        .map(t -> new CheckoutLink(e.getId(),
                                hasText(e.getBankReferenceCode()) ? e.getBankReferenceCode() : e.getProviderReference(),
                                e.getProviderEventId(), e.getProviderOccurredAtUtc(), e.getAmount(),
                                t.getId(), t.getTxnRef())))
                .toList();
    }

    private boolean isCheckoutLink(PaymentProviderEvent event, PaymentTransaction target, Long reservationId) {
        return reservationId.equals(target.getReservation().getId())
                && target.getProvider() == PaymentProvider.SEPAY
                && target.getPurpose() == PaymentPurpose.FINAL_PAYMENT
                && target.getCreatedAt() != null && target.effectiveExpiryUtc() != null
                && event.getProvider() == PaymentProvider.SEPAY
                && event.getStatus() == PaymentProviderEventStatus.REVIEW_REQUIRED
                && event.getPaymentTransaction() == null
                && "in".equalsIgnoreCase(event.getTransferType())
                && hasText(event.getMerchantAccountId())
                && event.getMerchantAccountId().equals(configuredMerchantAccountId())
                && (!hasText(event.getPaymentCode()) || event.getPaymentCode().equalsIgnoreCase(target.getTxnRef()))
                && event.getAmount() != null && event.getAmount() > 0
                && event.getAmount().equals(target.effectiveExpectedAmount())
                && (target.getStatus() == PaymentStatus.PENDING
                    ? canAcceptSuccessfulPayment(target, event.getProviderOccurredAtUtc())
                    : target.getStatus() == PaymentStatus.CANCELLED
                        && canResumeTimedOutSettlement(target, event.getProviderOccurredAtUtc()));
    }

    @Transactional(readOnly = true)
    public List<PaymentResponse> getManualRecoveryCandidates() {
        return transactionRepository.findManualRecoveryCandidates(
                        PaymentProvider.SEPAY,
                        List.of(PaymentStatus.PENDING, PaymentStatus.CANCELLED, PaymentStatus.FAILED),
                        PageRequest.of(0, 100))
                .stream()
                .map(PaymentResponse::from)
                .toList();
    }

    @Transactional
    public SePayReviewEventResponse matchReviewEvent(
            String eventId,
            SePayEventMatchRequest request,
            User reviewer) {
        PaymentProviderEvent event = requireReviewEventForUpdate(eventId);
        if (cancellationDebit(event)) throw new AppException(ErrorCode.INVALID_REQUEST,
                "Đối chiếu tiền về trên đúng phiếu hoàn.");
        if (!"in".equalsIgnoreCase(value(event.getTransferType()))) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ giao dịch tiền vào mới được match với payment");
        }
        PaymentTransaction snapshot = transactionRepository.findById(request.getPaymentTransactionId())
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy payment cần match"));
        if (snapshot.getProvider() != PaymentProvider.SEPAY) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Review event SePay chỉ được match với payment SePay");
        }

        entityManager.detach(snapshot);
        reservationRepository.findByIdForUpdate(snapshot.getReservation().getId())
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        PaymentTransaction transaction = transactionRepository
                .findByIdForUpdate(snapshot.getId())
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy payment cần match"));

        // A reviewer-supplied timestamp is the explicit correction for an
        // event whose provider time was missing/ambiguous.  Prefer it when
        // present; otherwise retain the durable provider timestamp.
        Instant occurredAt = request.getProviderOccurredAtUtc() != null
                ? request.getProviderOccurredAtUtc() : event.getProviderOccurredAtUtc();
        if (occurredAt == null) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Event thiếu providerOccurredAt; cần cung cấp providerOccurredAtUtc đã đối soát");
        }
        if (event.getAmount() == null || event.getAmount() <= 0L) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Event không có số tiền vào hợp lệ để match");
        }

        event.setProviderOccurredAtUtc(occurredAt);
        if (request.getProviderOccurredAtUtc() != null
                || !hasText(event.getProviderOccurredAt())) {
            event.setProviderOccurredAt(occurredAt.toString());
        }
        event.setPaymentCode(transaction.getTxnRef());
        event.setPaymentTransaction(transaction);
        event.setReviewedBy(reviewerName(reviewer));
        event.setReviewedAtUtc(Instant.now());
        event.setReviewNote(hasText(request.getNote())
                ? request.getNote().trim() : "Manual match");
        event.setStatus(PaymentProviderEventStatus.PROCESSING);
        event.setProcessingAttempts(
                (event.getProcessingAttempts() != null ? event.getProcessingAttempts() : 0) + 1);
        event.setLastAttemptAtUtc(Instant.now());
        event.setNextRetryAtUtc(null);
        event.setLastError(null);
        providerEventRepository.save(event);

        String outcome = applyIncomingToTransaction(
                event,
                transaction,
                event.getProviderTxnId() != null
                        ? event.getProviderTxnId() : event.getProviderEventId(),
                event.getProviderReference(),
                event.getAmount(),
                "SEPAY",
                event.getProviderOccurredAt(),
                "sepay_manual_match");
        event.setReviewNote(event.getReviewNote() + "; outcome=" + outcome);
        providerEventRepository.save(event);
        reservationAuditService.recordTarget(
                "PAYMENT_PROVIDER_EVENT", event.getId(),
                ReservationAuditAction.PROVIDER_EVENT_MATCHED,
                "Match event vào payment " + transaction.getId() + "; " + outcome);
        return SePayReviewEventResponse.from(event);
    }

    /**
     * ADMIN recovery path. This is not a generic "set paid" operation: it can
     * only reconcile one existing REVIEW_REQUIRED incoming SePay event and it
     * delegates all allocation/late/under/over-payment decisions to the same
     * state machine used by the automatic webhook flow.
     */
    @Transactional
    public SePayReviewEventResponse manuallyReconcileReviewEvent(
            String eventId,
            ManualPaymentReconciliationRequest request,
            User reviewer) {
        return applyManualReconciliation(eventId, request, reviewer, null);
    }

    // Only the exception queue requires a full, same-reservation correction.
    @Transactional
    public void linkCheckoutPayment(String eventId, ManualPaymentReconciliationRequest request,
                                    User reviewer, Long reservationId) {
        applyManualReconciliation(eventId, request, reviewer, java.util.Objects.requireNonNull(reservationId));
    }

    private SePayReviewEventResponse applyManualReconciliation(
            String eventId, ManualPaymentReconciliationRequest request, User reviewer, Long reservationId) {
        PaymentProviderEvent event = requireReviewEventForUpdate(eventId);
        if (cancellationDebit(event)) throw new AppException(ErrorCode.INVALID_REQUEST,
                "Đối chiếu tiền về trên đúng phiếu hoàn.");
        if (!"in".equalsIgnoreCase(value(event.getTransferType()))) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ giao dịch tiền vào mới được đối soát payment thủ công");
        }
        if (!hasText(event.getMerchantAccountId())
                || !event.getMerchantAccountId().equals(configuredMerchantAccountId())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Merchant account của event không khớp cấu hình hiện tại");
        }
        if (event.getProviderOccurredAtUtc() == null) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Event thiếu provider time; không được nhập thời gian thay thế ở đường khôi phục");
        }
        if (event.getAmount() == null || event.getAmount() <= 0L) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Event không có số tiền vào hợp lệ để đối soát");
        }

        PaymentTransaction snapshot = transactionRepository
                .findById(request.getPaymentTransactionId())
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy payment cần đối soát"));
        if (snapshot.getProvider() != PaymentProvider.SEPAY) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Event SePay chỉ được đối soát với payment SePay");
        }
        if (reservationId != null && !reservationId.equals(snapshot.getReservation().getId())) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Giao dịch không thuộc đơn đang đối soát.");
        }
        entityManager.detach(snapshot);
        reservationRepository.findByIdForUpdate(snapshot.getReservation().getId())
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        PaymentTransaction transaction = transactionRepository
                .findByIdForUpdate(snapshot.getId())
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy payment cần đối soát"));

        if (!List.of(PaymentStatus.PENDING, PaymentStatus.CANCELLED, PaymentStatus.FAILED)
                .contains(transaction.getStatus())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Payment không còn ở trạng thái cho phép khôi phục; không được ghi đè giao dịch đã chốt");
        }

        if (reservationId != null && !isCheckoutLink(event, transaction, reservationId)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Báo có không còn phù hợp với lệnh thu của đơn. Hãy tải lại và đối chiếu chứng từ.");
        }
        String oldPaymentStatus = transaction.getStatus().name();
        String oldReservationStatus = transaction.getReservation().getStatus().name();
        String correlationId = UUID.randomUUID().toString();
        event.setPaymentCode(transaction.getTxnRef());
        event.setPaymentTransaction(transaction);
        event.setReviewedBy(reviewerName(reviewer));
        event.setReviewedAtUtc(Instant.now());
        event.setReviewNote(request.getReasonCode().trim() + ": " + request.getNote().trim());
        event.setStatus(PaymentProviderEventStatus.PROCESSING);
        event.setProcessingAttempts(
                (event.getProcessingAttempts() != null ? event.getProcessingAttempts() : 0) + 1);
        event.setLastAttemptAtUtc(Instant.now());
        event.setNextRetryAtUtc(null);
        event.setLastError(null);
        providerEventRepository.save(event);

        String outcome = applyIncomingToTransaction(
                event,
                transaction,
                hasText(event.getProviderTxnId())
                        ? event.getProviderTxnId() : event.getProviderEventId(),
                event.getProviderReference(),
                event.getAmount(),
                "SEPAY",
                event.getProviderOccurredAt(),
                "sepay_admin_reconciliation");
        if (reservationId != null && (event.getStatus() != PaymentProviderEventStatus.PROCESSED
                || !event.getAmount().equals(transaction.getAcceptedAmount()))) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Không thể ghi nhận đủ khoản này cho đơn. Hãy đối chiếu lại.");
        }
        event.setReviewNote(event.getReviewNote() + "; outcome=" + outcome);
        providerEventRepository.save(event);

        reservationAuditService.record(
                transaction.getReservation(),
                "PAYMENT_PROVIDER_EVENT",
                event.getId(),
                ReservationAuditAction.PAYMENT_MARKED_PAID_MANUALLY,
                "ADMIN đối soát event SePay bằng state machine thanh toán chuẩn",
                Map.of(
                        "eventStatus", PaymentProviderEventStatus.REVIEW_REQUIRED.name(),
                        "paymentStatus", oldPaymentStatus,
                        "reservationStatus", oldReservationStatus),
                Map.of(
                        "eventStatus", event.getStatus().name(),
                        "paymentStatus", transaction.getStatus().name(),
                        "reservationStatus", transaction.getReservation().getStatus().name()),
                Map.ofEntries(
                        Map.entry("reasonCode", request.getReasonCode().trim()),
                        Map.entry("note", request.getNote().trim()),
                        Map.entry("evidenceReference", value(request.getEvidenceReference()).trim()),
                        Map.entry("providerEventId", value(event.getProviderEventId())),
                        Map.entry("providerTransactionId", value(event.getProviderTxnId())),
                        Map.entry("providerOccurredAtUtc", event.getProviderOccurredAtUtc().toString()),
                        Map.entry("amount", event.getAmount()),
                        Map.entry("outcome", outcome)),
                correlationId,
                "PAYMENT_MARKED_PAID_MANUALLY:" + event.getId());
        return SePayReviewEventResponse.from(event);
    }

    @Transactional
    public SePayReviewEventResponse ignoreReviewEvent(
            String eventId,
            SePayEventIgnoreRequest request,
            User reviewer) {
        PaymentProviderEvent event = requireReviewEventForUpdate(eventId);
        if (cancellationDebit(event)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Báo nợ hoàn cọc phải được quản lý đối soát trên đúng phiếu hoàn.");
        }
        event.setStatus(PaymentProviderEventStatus.IGNORED);
        event.setReviewedBy(reviewerName(reviewer));
        event.setReviewedAtUtc(Instant.now());
        event.setReviewNote(request.getReason().trim());
        event.setMessage("Staff/Admin ignore review event: " + request.getReason().trim());
        event.setProcessedAtUtc(Instant.now());
        event.setNextRetryAtUtc(null);
        event.setLastError(null);
        providerEventRepository.save(event);
        reservationAuditService.recordTarget(
                "PAYMENT_PROVIDER_EVENT", event.getId(),
                ReservationAuditAction.PROVIDER_EVENT_IGNORED,
                request.getReason().trim());
        return SePayReviewEventResponse.from(event);
    }

    @Transactional
    public PaymentRefundResponse refundReviewEvent(
            String eventId,
            SePayEventRefundRequest request,
            User reviewer) {
        PaymentProviderEvent event = requireReviewEventForUpdate(eventId);
        if (cancellationDebit(event)) throw new AppException(ErrorCode.INVALID_REQUEST,
                "Đối chiếu tiền về trên đúng phiếu hoàn.");
        if (!"in".equalsIgnoreCase(value(event.getTransferType()))) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Không được tạo thêm refund từ giao dịch tiền ra chưa khớp");
        }
        PaymentRefundResponse refund = paymentRefundService.requestUnmatchedEventRefund(
                event,
                request.getRefundChannel(),
                request.getReason().trim(),
                reviewerName(reviewer));
        event.setStatus(PaymentProviderEventStatus.PROCESSED);
        event.setReviewedBy(reviewerName(reviewer));
        event.setReviewedAtUtc(Instant.now());
        event.setReviewNote("Tạo refund unmatched " + refund.getRefundId()
                + ": " + request.getReason().trim());
        event.setMessage("Unmatched transfer đã được chuyển thành nghĩa vụ hoàn tiền");
        event.setProcessedAtUtc(Instant.now());
        event.setNextRetryAtUtc(null);
        event.setLastError(null);
        providerEventRepository.save(event);
        reservationAuditService.recordTarget(
                "PAYMENT_PROVIDER_EVENT", event.getId(),
                ReservationAuditAction.PROVIDER_EVENT_REFUND_CREATED,
                "Tạo refund " + refund.getRefundId() + " cho unmatched transfer");
        return refund;
    }

    private PaymentProviderEvent requireReviewEventForUpdate(String eventId) {
        PaymentProviderEvent event = providerEventRepository.findByIdForUpdate(eventId)
                .filter(item -> item.getProvider() == PaymentProvider.SEPAY)
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy sự kiện SePay"));
        if (event.getStatus() != PaymentProviderEventStatus.REVIEW_REQUIRED) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Sự kiện SePay không còn ở trạng thái REVIEW_REQUIRED");
        }
        return event;
    }

    private String reviewerName(User reviewer) {
        if (reviewer == null) return "hotel_system";
        if (hasText(reviewer.getUsername())) return reviewer.getUsername();
        if (hasText(reviewer.getFullName())) return reviewer.getFullName();
        return "user:" + reviewer.getId();
    }

    @Transactional(readOnly = true)
    public boolean hasDurableEvent(SePayApiTransaction transaction) {
        if (transaction == null) return false;
        long transferAmount = transferAmount(transaction);
        long accumulated = transaction.accumulated() != null
                ? transaction.accumulated().longValue() : 0L;
        String payloadHash = eventIdentity.sha256(String.join("|",
                value(transaction.id()),
                value(transaction.referenceNumber()),
                value(transaction.accountNumber()),
                value(transaction.transactionContent()),
                String.valueOf(transferAmount)));
        String durableReference = eventIdentity.stableProviderReference(
                transaction.referenceNumber(),
                transaction.accountNumber(),
                transaction.transferType(),
                transferAmount,
                accumulated,
                transaction.transactionDate(),
                transaction.transactionContent());
        String eventId = hasText(transaction.id())
                ? transaction.id() : "missing-" + payloadHash.substring(0, 24);
        String merchantAccountId = eventIdentity.merchantAccountId(transaction.accountNumber());
        String dedupKey = eventIdentity.canonicalDedupKey(
                merchantAccountId,
                durableReference,
                eventId,
                transaction.id(),
                payloadHash,
                transaction.transferType(),
                transferAmount,
                transaction.transactionDate(),
                transaction.transactionContent());
        return findExistingEvent(dedupKey, eventId, durableReference) != null;
    }

    public String configuredMerchantAccountId() {
        return eventIdentity.merchantAccountId(configuredMerchantAccountNumber());
    }

    public Instant providerOccurredAtUtc(SePayApiTransaction transaction) {
        return transaction != null
                ? eventIdentity.parseProviderOccurredAt(transaction.transactionDate()) : null;
    }

    private long transferAmount(SePayApiTransaction transaction) {
        if (transaction == null) return 0L;
        if ("out".equalsIgnoreCase(value(transaction.transferType()))) {
            return transaction.amountOut() != null
                    ? transaction.amountOut().longValue() : 0L;
        }
        return transaction.amountIn() != null
                ? transaction.amountIn().longValue() : 0L;
    }

    private String processIncoming(
            String providerTransactionId,
            String providerReference,
            String accountNumber,
            String transferType,
            Long receivedAmount,
            Long accumulated,
            String extractedCode,
            String content,
            String gateway,
            String transactionDate,
            String source,
            String payloadHash) {
        // Merchant identity is part of webhook authentication, not a normal
        // provider-event outcome. Reject before durable ingestion so a forged
        // account cannot become a valid/ignored financial event.
        if (!isConfiguredMerchantAccount(accountNumber)) {
            if ("sepay_webhook".equals(source)) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        "Merchant account trong webhook SePay không khớp tài khoản nhận đã cấu hình");
            }
            log.warn("Bỏ qua giao dịch SePay từ merchant account không khớp trong reconciliation");
            return "ignored_different_account";
        }
        String durableReference = eventIdentity.stableProviderReference(
                providerReference,
                accountNumber,
                transferType,
                receivedAmount,
                accumulated,
                transactionDate,
                content);
        String eventId = hasText(providerTransactionId)
                ? providerTransactionId : "missing-" + payloadHash.substring(0, 24);
        String paymentCode = resolvePaymentCode(extractedCode, content);
        if ("out".equalsIgnoreCase(transferType)) {
            var codes = resolveRefundCodes(content);
            paymentCode = codes.size() == 1 ? codes.iterator().next() : null;
        }
        String merchantAccountId = eventIdentity.merchantAccountId(accountNumber);
        String dedupKey = eventIdentity.canonicalDedupKey(
                merchantAccountId,
                durableReference,
                eventId,
                providerTransactionId,
                payloadHash,
                transferType,
                receivedAmount,
                transactionDate,
                content);
        Instant providerOccurredAtUtc = eventIdentity.parseProviderOccurredAt(transactionDate);
        PaymentProviderEvent duplicateEvent = findExistingEvent(
                dedupKey, eventId, durableReference);
        if (duplicateEvent != null && "out".equalsIgnoreCase(transferType) && hasText(paymentCode)
                && payloadHash.equals(duplicateEvent.getPayloadHash()) && missingLegacyCode(duplicateEvent)
                && awaitingLegacyRecovery(duplicateEvent)) {
            // An old sender may redeliver the only copy of the memo before the
            // recovery scan. Do not take ownership or shorten a retry deadline.
            var held = reloadProcessingEvent(duplicateEvent);
            if (missingLegacyCode(held) && payloadHash.equals(held.getPayloadHash())
                    && merchantAccountId.equals(held.getMerchantAccountId()) && held.getProviderOccurredAtUtc() != null
                    && receivedAmount != null && receivedAmount > 0 && receivedAmount.equals(held.getAmount())) {
                if (needsOriginalDebit(held)) {
                    held.setRefundAttempt(refundAttempt(transferType,paymentCode,content));
                    held.setLastError(null);
                    return applyOutgoingToRefund(held, content, held.getAmount());
                }
                if (held.getStatus() == PaymentProviderEventStatus.PROCESSING
                        || held.getStatus() == PaymentProviderEventStatus.FAILED_RETRYABLE) {
                    held.setPaymentCode(paymentCode);
                    held.setRefundAttempt(refundAttempt(transferType,paymentCode,content));
                    held.setMessage(receiptMessage(source, transferType, paymentCode, content));
                    providerEventRepository.save(held);
                }
            }
            String outcome = existingEventOutcome(held);
            return outcome != null ? outcome : "retry_scheduled";
        }
        String duplicateOutcome = existingEventOutcome(duplicateEvent);
        if (duplicateOutcome != null) return duplicateOutcome;

        PaymentProviderEvent event;
        if (duplicateEvent != null) {
            event = duplicateEvent;
        } else {
            event = PaymentProviderEvent.builder()
                    .provider(PaymentProvider.SEPAY)
                    .providerEventId(eventId)
                    .providerReference(durableReference)
                    .bankReferenceCode(providerReference)
                    .providerTxnId(providerTransactionId)
                    .merchantAccountId(merchantAccountId)
                    .dedupKey(dedupKey)
                    .status(PaymentProviderEventStatus.RECEIVED)
                    .payloadHash(payloadHash)
                    .transferType(transferType)
                    .accountNumberMasked(maskAccount(accountNumber))
                    .amount(receivedAmount)
                    .paymentCode(paymentCode)
                    .providerOccurredAt(transactionDate)
                    .providerOccurredAtUtc(providerOccurredAtUtc)
                    .receivedAtUtc(Instant.now())
                    .refundAttempt(refundAttempt(transferType,paymentCode,content))
                    .message(receiptMessage(source, transferType, paymentCode, content))
                    .build();
        }

        try {
            event = providerEventService.ingest(event);
        } catch (DataIntegrityViolationException race) {
            event = providerEventService.findExisting(event).orElseThrow(() -> race);
        }

        String racedOutcome = existingEventOutcome(event);
        if (racedOutcome != null) return racedOutcome;

        return processClaim(providerEventService.startProcessing(event), payloadHash, content, gateway, source);
    }

    @Transactional(rollbackFor = Exception.class)
    public void recoverInterrupted(PaymentProviderEvent snapshot) {
        processClaim(snapshot, null, null, null, "sepay_recovery");
    }

    private String processClaim(PaymentProviderEvent event, String payloadHash, String content,
                                String gateway, String source) {
        if (event == null) return "processing_in_progress";
        int attempt = event.getProcessingAttempts();
        var retry = new RetryOnRollback(event.getId(), attempt);
        try {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(retry);
            }
            // ingest/startProcessing commit in REQUIRES_NEW transactions. The
            // surrounding persistence context may still contain an older
            // @Version snapshot (especially on webhook/reconciliation retry).
            // Detach it and lock a fresh managed instance so the terminal event
            // update commits atomically with payment/refund side effects.
            event = reloadProcessingEvent(event);
            if (event.getStatus() != PaymentProviderEventStatus.PROCESSING
                    || event.getProcessingAttempts() != attempt) {
                String outcome = existingEventOutcome(event);
                return outcome != null ? outcome : "retry_scheduled";
            }
            // Re-read amounts and identity under the same lock as all financial writes.
            // Never merge an altered redelivery into a durable receipt.
            Long receivedAmount = event.getAmount();
            String transferType = event.getTransferType();
            String paymentCode = event.getPaymentCode();
            String transactionDate = event.getProviderOccurredAt();
            String providerTransactionId = event.getProviderTxnId();
            String durableReference = event.getProviderReference();
            if (payloadHash == null || !payloadHash.equals(event.getPayloadHash())) {
                gateway = null;
                if (missingLegacyCode(event)) {
                    // An earlier build persisted no refund code until the outer
                    // transaction committed. This may already be a manual payout.
                    event.setLastError(LEGACY_DEBIT);
                    markEvent(event, PaymentProviderEventStatus.REVIEW_REQUIRED,
                            "Giao dịch tiền ra cũ thiếu mã hoàn. Cần đối soát với chứng từ gốc trước khi chi tiếp.", null);
                    return "outgoing_refund_review_required";
                }
                content = "out".equalsIgnoreCase(transferType) ? debitMemo(event) : null;
            }
            if (receivedAmount == null || receivedAmount <= 0L) {
                markEvent(event, PaymentProviderEventStatus.IGNORED,
                        "Số tiền giao dịch SePay không hợp lệ", null);
                return "ignored_invalid_amount";
            }
            if (event.getProviderOccurredAtUtc() == null || !hasText(event.getMerchantAccountId())
                    || !event.getMerchantAccountId().equals(configuredMerchantAccountId())
                    || (event.getProcessingAttempts() != null && event.getProcessingAttempts() > 5)) {
                markEvent(event, PaymentProviderEventStatus.REVIEW_REQUIRED,
                        "Cần kiểm tra thời điểm, tài khoản nhận hoặc số lần thử lại của giao dịch", null);
                return "payment_review_required";
            }
            if ("out".equalsIgnoreCase(value(transferType))) {
                return applyOutgoingToRefund(event, content, receivedAmount);
            }
            if (!"in".equalsIgnoreCase(value(transferType))) {
                markEvent(event, PaymentProviderEventStatus.IGNORED,
                        "Loại giao dịch SePay không được hỗ trợ", null);
                return "ignored_unknown_transfer_type";
            }
            // Lookup theo paymentCode không lọc trạng thái. Giao dịch FAILED/CANCELLED
            // vẫn phải được tìm thấy để ghi nhận tiền đến muộn và tạo yêu cầu hoàn.
            if (event.getRefundAttempt() != null && cancellationDebit(event)) {
                markEvent(event, PaymentProviderEventStatus.REVIEW_REQUIRED,
                        "Có báo có liên quan đến lần hoàn cọc. Đối chiếu trước khi xử lý.", null);
                return "payment_review_required";
            }
            PaymentTransaction transaction = findPayment(paymentCode, content);
            if (transaction == null || transaction.getProvider() != PaymentProvider.SEPAY) {
                markEvent(event, PaymentProviderEventStatus.REVIEW_REQUIRED,
                        transaction == null
                                ? "Không tìm thấy mã thanh toán SePay tương ứng"
                                : "Mã thanh toán không thuộc kênh SePay",
                        transaction);
                // Không ghi reference/account/content/amount vào log ứng dụng;
                // các trường này có thể là dữ liệu ngân hàng nhạy cảm.
                log.warn("SePay incoming transfer queued for review: eventId={}",
                        event.getProviderEventId());
                return "payment_review_required";
            }

            entityManager.detach(transaction);
            reservationRepository.findByIdForUpdate(transaction.getReservation().getId())
                    .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
            transaction = transactionRepository.findByTxnRefForUpdate(transaction.getTxnRef())
                    .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                            "Không tìm thấy giao dịch SePay"));

            return applyIncomingToTransaction(
                    event,
                    transaction,
                    providerTransactionId,
                    durableReference,
                    receivedAmount,
                    gateway,
                    transactionDate,
                    source);
        } catch (RuntimeException failure) {
            retry.cause = failure;
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                providerEventService.markRetryable(event.getId(), attempt, failure);
            }
            throw failure;
        }
    }

    // The durable event is in a separate transaction. Wait for the row lock to be
    // released, including rollbacks raised by listeners or the final database flush.
    private final class RetryOnRollback implements TransactionSynchronization {
        private final String eventId;
        private RuntimeException cause;

        private final int attempt;

        private RetryOnRollback(String eventId, int attempt) {
            this.attempt = attempt;
            this.eventId = eventId;
        }

        @Override
        public void afterCompletion(int status) {
            if (status == STATUS_ROLLED_BACK) {
                providerEventService.markRetryable(eventId, attempt, cause != null ? cause :
                        new IllegalStateException("Giao dịch ghi nhận sự kiện đã bị hủy khi lưu"));
            }
        }
    }

    private String applyOutgoingToRefund(
            PaymentProviderEvent event,
            String content,
            long transferredAmount) {
        LinkedHashSet<String> refundCodes = resolveRefundCodes(content);
        if (refundCodes.size() != 1) {
            markEvent(event, PaymentProviderEventStatus.REVIEW_REQUIRED,
                    "Cần đúng một mã hoàn tiền trong nội dung giao dịch", null);
            log.warn("SePay outgoing transfer queued for code review: eventId={}, codeCount={}",
                    event.getProviderEventId(), refundCodes.size());
            return "outgoing_refund_review_required";
        }

        String refundCode = refundCodes.iterator().next();
        event.setPaymentCode(refundCode);
        var match = refundRepository.findBankRefundForDebit(
                refundCode, RefundChannel.MANUAL_BANK_TRANSFER, DEBIT_MATCH_STATUSES);
        if (match.isEmpty()) {
            reviewRefundDebit(event, refundCode, transferredAmount, "Không tìm thấy khoản hoàn đang chờ giao dịch này");
            return "outgoing_refund_review_required";
        }

        var refund = match.get();
        if (transferredAmount != refund.getExpectedAmount()) {
            paymentRefundService.holdRecipientCorrectionForMismatchedDebit(refund.getRefundId());
            reviewRefundDebit(event, refundCode, transferredAmount, "Mã hoàn khớp nhưng số tiền ra khác số tiền cần hoàn");
            return "outgoing_refund_amount_mismatch_review_required";
        }

        PaymentRefundResponse matched = paymentRefundService.recordSePayOutgoing(
                refund.getRefundId(), event, transferredAmount, content);
        if (matched == null) {
            reviewRefundDebit(event, refundCode, transferredAmount, "Khoản hoàn đã thay đổi hoặc đã khớp một giao dịch khác");
            return "outgoing_refund_state_conflict_review_required";
        }
        markEvent(event, PaymentProviderEventStatus.PROCESSED,
                "Đã đối chiếu đúng mã và số tiền ra, khoản hoàn đã hoàn tất.", null);
        return "outgoing_refund_bank_confirmed";
    }

    private void reviewRefundDebit(PaymentProviderEvent event, String code, long amount, String reason) {
        markEvent(event, PaymentProviderEventStatus.REVIEW_REQUIRED, reason, null);
        refundRepository.findByRefundCode(code).filter(r -> r.getReservation() != null).ifPresent(r ->
                reservationAuditService.recordSystem(r.getReservation(), "PAYMENT_REFUND", r.getId(),
                        ReservationAuditAction.PROVIDER_EVENT_REVIEW_REQUIRED,
                        r.isVoidedByRestoration() ? "Giao dịch tiền ra đến sau khi khôi phục. Cần đối soát khoản " + code : reason,
                        null, null, java.util.Map.of("amount", amount, "refundCode", code),
                        null, "refund-debit-review:" + event.getId()));
    }

    // Keep paymentCode equal to the bare RF code: the refund pause and correction
    // checks (including older apps) query it even before the debit is processed.
    // The initial receipt message lives until markEvent. Persist only the signed
    // revision, never the bank memo or the recipient's account.
    private static final String DEBIT_RECEIPT = "SEPAY_DEBIT_V1 ";
    private static final String LEGACY_DEBIT = "SEPAY_LEGACY_DEBIT_NEEDS_ORIGINAL";

    private boolean missingLegacyCode(PaymentProviderEvent event) {
        return "out".equalsIgnoreCase(event.getTransferType())
                && !value(event.getPaymentCode()).startsWith("RF")
                && !value(event.getMessage()).startsWith(DEBIT_RECEIPT);
    }

    private boolean awaitingLegacyRecovery(PaymentProviderEvent event) {
        return needsOriginalDebit(event) || event.getStatus() == PaymentProviderEventStatus.PROCESSING
                || (event.getStatus() == PaymentProviderEventStatus.FAILED_RETRYABLE
                    && event.getNextRetryAtUtc() != null && event.getNextRetryAtUtc().isAfter(Instant.now()));
    }

    private boolean needsOriginalDebit(PaymentProviderEvent event) {
        return event != null && event.getStatus() == PaymentProviderEventStatus.REVIEW_REQUIRED
                && "out".equalsIgnoreCase(event.getTransferType()) && LEGACY_DEBIT.equals(event.getLastError())
                && event.getReviewedAtUtc() == null && event.getReviewedBy() == null;
    }

    // Persist only an unambiguous RF and TK. Do not treat an incoming LP payment as a return.
    private String refundAttempt(String direction, String paymentCode, String content) {
        if (!"out".equalsIgnoreCase(direction) &&
                (!"in".equalsIgnoreCase(direction) || hasText(paymentCode) ||
                        PAYMENT_CODE.matcher(value(content)).find())) return null;
        var codes = resolveRefundCodes(content);
        if (codes.size() != 1) return null;
        String code = codes.iterator().next();
        var matcher = Pattern.compile("(?i)(?<![A-Z0-9])" + Pattern.quote(code)
                + "[^A-Z0-9]*(TK[0-9]{1,19})(?![A-Z0-9])").matcher(value(content));
        if (!matcher.find()) return "out".equalsIgnoreCase(direction) ? "NO_REVISION" : null;
        String attempt = code + " " + matcher.group(1).toUpperCase(Locale.ROOT);
        return matcher.find() ? ("out".equalsIgnoreCase(direction) ? "NO_REVISION" : null) : attempt;
    }

    private String receiptMessage(String source, String direction, String code, String memo) {
        if ("out".equalsIgnoreCase(direction) && hasText(code)) {
            var matcher = Pattern.compile("(?i)(?<![A-Z0-9])" + Pattern.quote(code)
                    + "[^A-Z0-9]*(TK[0-9]{1,19})(?![A-Z0-9])").matcher(value(memo));
            if (matcher.find()) {
                return DEBIT_RECEIPT + code + " " + matcher.group(1).toUpperCase(Locale.ROOT);
            }
        }
        return "out".equalsIgnoreCase(direction) ? DEBIT_RECEIPT + "NO_REVISION" : "Đã nhận sự kiện từ " + source;
    }

    private String debitMemo(PaymentProviderEvent receipt) {
        String code = receipt.getPaymentCode();
        String message = value(receipt.getMessage());
        String prefix = DEBIT_RECEIPT + code + " ";
        if (hasText(code) && message.startsWith(prefix) && message.substring(prefix.length()).matches("TK[0-9]{1,19}")) {
            return message.substring(DEBIT_RECEIPT.length());
        }
        // Old receipts without a revision must go through the normal manual
        // review guard when a recipient was corrected. Never infer the revision.
        return code;
    }

    private LinkedHashSet<String> resolveRefundCodes(String content) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        Matcher matcher = REFUND_CODE.matcher(value(content).toUpperCase(Locale.ROOT));
        while (matcher.find()) {
            result.add(matcher.group().toUpperCase(Locale.ROOT));
        }
        return result;
    }

    private PaymentProviderEvent reloadProcessingEvent(PaymentProviderEvent snapshot) {
        if (snapshot == null || !hasText(snapshot.getId())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Sự kiện provider chưa có định danh để xử lý");
        }
        String eventId = snapshot.getId();
        entityManager.clear();
        return providerEventRepository.findByIdForUpdate(eventId)
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESOURCE_NOT_FOUND,
                        "Không tìm thấy sự kiện provider đang xử lý"));
    }

    /** Shared allocation state machine used by automatic processing and review match. */
    private String applyIncomingToTransaction(
            PaymentProviderEvent event,
            PaymentTransaction transaction,
            String providerTransactionId,
            String durableReference,
            Long receivedAmount,
            String gateway,
            String transactionDate,
            String source) {
        PaymentTransaction duplicate = findAlreadyRecorded(providerTransactionId, durableReference);
        if (duplicate != null) {
            if (!duplicate.getId().equals(transaction.getId())) {
                log.error("Giao dịch SePay trùng provider id/reference với payment khác: incoming={}, existing={}",
                        transaction.getId(), duplicate.getId());
            }
            markEvent(event, PaymentProviderEventStatus.IGNORED,
                    "Giao dịch ngân hàng đã được ghi nhận", transaction);
            return "already_processed";
        }
        if (List.of(PaymentStatus.SUCCESS, PaymentStatus.REFUND_PENDING, PaymentStatus.REFUNDED)
                .contains(transaction.getStatus())) {
            PaymentTransaction additionalTransfer = recordAdditionalTransfer(
                    transaction,
                    providerTransactionId,
                    durableReference,
                    receivedAmount,
                    gateway,
                    transactionDate);
            financialJournalService.postSePayPayment(event, additionalTransfer);
            paymentRefundService.requestCapturedPaymentRefund(
                    additionalTransfer,
                    receivedAmount,
                    RefundSourceType.ADDITIONAL_TRANSFER,
                    "additional:" + event.getId(),
                    event,
                    "Hoàn toàn bộ khoản chuyển thêm ngoài nghĩa vụ reservation",
                    source);
            reservationAuditService.record(transaction.getReservation(),
                    ReservationAuditAction.PAYMENT_RECEIVED,
                    "Nhận thêm " + receivedAmount + " VND qua SePay; đã tạo nghĩa vụ hoàn");
            markEvent(event, PaymentProviderEventStatus.PROCESSED,
                    "Giao dịch chuyển thêm đã vào hàng đợi hoàn tiền", additionalTransfer);
            return "additional_transfer_refund_pending";
        }

        // Use the same expiry transition whether the job or the delayed webhook wins the lock.
        if (transaction.getPurpose() == PaymentPurpose.DEPOSIT
                && transaction.getStatus() == PaymentStatus.PENDING
                && transaction.effectiveExpiryUtc() != null && !transaction.hasLiveExpiry()) {
            expiryService.timeout(transaction.getId());
        }
        long expected = transaction.getExpectedAmount() != null
                ? transaction.getExpectedAmount() : transaction.getAmount();
        transaction.setExpectedAmount(expected);
        transaction.setReceivedAmount(receivedAmount);
        // `amount` is a legacy request amount and must not be overwritten by
        // the bank receipt.  Settlement uses expected/received/accepted fields.
        transaction.setProviderTxnId(providerTransactionId);
        transaction.setProviderReference(durableReference);
        transaction.setBankCode(gateway);
        transaction.setCardType("VIETQR");
        transaction.setProviderPayDate(transactionDate);
        transaction.setResponseCode("00");
        transaction.setPaidAt(LocalDateTime.now());
        transaction.setPaidAtUtc(event.getProviderOccurredAtUtc() != null
                ? event.getProviderOccurredAtUtc() : Instant.now());

        boolean recoveredOnTime = receivedAmount >= expected && transaction.getStatus() == PaymentStatus.CANCELLED
                && (transaction.getPurpose() == PaymentPurpose.DEPOSIT ? reservationService.recoverOnTimeDepositPayment(
                transaction.getReservation().getId(), transaction.getId(),
                event.getProviderOccurredAtUtc()) : canResumeTimedOutSettlement(transaction, event.getProviderOccurredAtUtc()));
        boolean latePayment = transaction.getStatus() == PaymentStatus.FAILED
                || (!recoveredOnTime && transaction.getStatus() == PaymentStatus.CANCELLED)
                || (!recoveredOnTime && !canAcceptSuccessfulPayment(
                transaction, event.getProviderOccurredAtUtc()));
        if (!latePayment && transaction.getStayTender() != null) {
            latePayment = !settlements.acceptInstruction(transaction, receivedAmount < expected);
        }
        if (latePayment || receivedAmount < expected) {
            boolean underpayment = !latePayment && receivedAmount < expected;
            transaction.setStatus(PaymentStatus.SUCCESS);
            transaction.setAcceptedAmount(0L);
            transaction.setRefundRequiredAmount(receivedAmount);
            transaction.setMessage(latePayment
                    ? "Tiền đến sau khi giao dịch hoặc reservation hết hiệu lực; phải hoàn toàn bộ"
                    : "Số tiền chuyển khoản nhỏ hơn số tiền yêu cầu; phải hoàn toàn bộ");
            transactionRepository.save(transaction);
            financialJournalService.postSePayPayment(event, transaction);
            if (underpayment) {
                reservationService.cancelForPaymentFailure(
                        transaction.getReservation().getId(),
                        "UNDERPAYMENT",
                        "Số tiền nhận được nhỏ hơn số tiền yêu cầu");
            } else if (transaction.getReservation().getStatus() == ReservationStatus.PAYMENT_PENDING) {
                reservationService.cancelForPaymentFailure(
                        transaction.getReservation().getId(),
                        "LATE_PAYMENT",
                        "Timestamp provider nằm ngoài cửa sổ thanh toán");
            }
            paymentRefundService.requestCapturedPaymentRefund(
                    transaction,
                    receivedAmount,
                    RefundSourceType.UNACCEPTED_PAYMENT,
                    "unaccepted:" + event.getId(),
                    event,
                    transaction.getMessage(),
                    source);
            reservationAuditService.record(transaction.getReservation(),
                    ReservationAuditAction.PAYMENT_RECEIVED,
                    "Nhận " + receivedAmount + " VND qua SePay nhưng không phân bổ; đã tạo nghĩa vụ hoàn");
            eventPublisher.publishEvent(new CheckoutReconciliationChangedEvent(
                    transaction.getReservation().getId(), "SEPAY_PAYMENT_RECORDED"));
            markEvent(event, PaymentProviderEventStatus.PROCESSED,
                    transaction.getMessage(), transaction);
            return latePayment ? "late_payment_refund_pending" : "underpayment_refund_pending";
        }

        long paidBefore = paymentRefundService.getNetPaidAmount(transaction.getReservation().getId());
        Reservation reservation = transaction.getReservation();
        long reservationTotal = reservation.getStatus() == ReservationStatus.CHECKED_IN
                && transaction.getPurpose() == PaymentPurpose.FINAL_PAYMENT
                ? reservationService.getProjectedCheckoutTotal(reservation.getId())
                : reservation.getTotalAmount().longValue();
        long acceptedCapacity = Math.max(0L, reservationTotal - paidBefore);
        // An advance is authorized only by the original order. A lower bill cannot enlarge
        // it and a transfer above the QR still goes through the existing excess workflow.
        long acceptedAmount = transaction.getStayTender() == null
                ? Math.min(expected, acceptedCapacity + transaction.authorizedAdvance()) : expected;

        transaction.setStatus(PaymentStatus.SUCCESS);
        transaction.setAcceptedAmount(acceptedAmount);
        transaction.setRefundRequiredAmount(Math.max(0L, receivedAmount - acceptedAmount));
        transaction.setMessage(Boolean.FALSE.equals(transaction.wholeStayQrMatched())
                ? "Đã nhận tiền nhưng chưa khớp lệnh QR. Hãy kiểm tra khoản chênh lệch."
                : "SePay đã xác nhận tiền vào tài khoản khách sạn");
        transactionRepository.save(transaction);
        financialJournalService.postSePayPayment(event, transaction);
        if (transaction.getPurpose() == PaymentPurpose.DEPOSIT) {
            reservationService.convertHoldsAfterPayment(transaction.getReservation().getId());
        }
        reservationAuditService.record(transaction.getReservation(),
                ReservationAuditAction.PAYMENT_RECEIVED,
                "Nhận " + receivedAmount + " VND qua SePay, phân bổ " + acceptedAmount + " VND");
        eventPublisher.publishEvent(new CheckoutReconciliationChangedEvent(
                transaction.getReservation().getId(), "SEPAY_PAYMENT_SUCCEEDED"));

        long excess = Math.max(0L, receivedAmount - acceptedAmount);
        if (excess > 0L) {
            paymentRefundService.requestCapturedPaymentRefund(
                    transaction,
                    excess,
                    RefundSourceType.CHECKOUT_OVERPAYMENT,
                    "overpayment:" + event.getId(),
                    event,
                    "Hoàn phần chuyển khoản SePay vượt quá số tiền còn phải thu",
                    source);
            markEvent(event, PaymentProviderEventStatus.PROCESSED,
                    "Đã ghi nhận tiền vào và tạo hoàn phần thừa", transaction);
            return "payment_success_excess_refund_pending";
        }
        markEvent(event, PaymentProviderEventStatus.PROCESSED,
                "Đã ghi nhận thanh toán thành công", transaction);
        return "payment_success";
    }

    private String existingEventOutcome(PaymentProviderEvent event) {
        if (event == null) return null;
        if (event.getStatus() == PaymentProviderEventStatus.REVIEW_REQUIRED) {
            return "review_already_queued";
        }
        if (event.getStatus() == PaymentProviderEventStatus.PROCESSED) {
            // Older versions recorded the bank debit before the desk completed the refund.
            // On redelivery, only the original stored event can finish that pending ledger row.
            if ("out".equalsIgnoreCase(event.getTransferType()) && event.getAmount() != null) {
                refundRepository.findRefundIdByCompletionEventAndStatus(event.getId(), RefundStatus.PROCESSING)
                        .ifPresent(id -> paymentRefundService.recordSePayOutgoing(id, event, event.getAmount()));
            }
            return "already_processed";
        }
        if (event.getStatus() == PaymentProviderEventStatus.IGNORED) {
            return "already_processed";
        }
        if (event.getStatus() == PaymentProviderEventStatus.PROCESSING) {
            return "processing_in_progress";
        }
        if (event.getStatus() == PaymentProviderEventStatus.FAILED_RETRYABLE
                && event.getNextRetryAtUtc() != null
                && event.getNextRetryAtUtc().isAfter(Instant.now())) {
            return "retry_scheduled";
        }
        return null;
    }

    private PaymentProviderEvent findExistingEvent(
            String dedupKey,
            String eventId,
            String providerReference) {
        // Contract order: provider event id, then the canonical merchant/
        // transaction (or fingerprint) key, then the legacy reference alias.
        if (hasText(eventId) && !eventId.startsWith("missing-")) {
            PaymentProviderEvent byEventId = providerEventRepository
                    .findByProviderAndProviderEventId(PaymentProvider.SEPAY, eventId)
                    .orElse(null);
            if (byEventId != null) return byEventId;
        }
        if (hasText(dedupKey)) {
            PaymentProviderEvent byDedupKey = providerEventRepository
                    .findByProviderAndDedupKey(PaymentProvider.SEPAY, dedupKey)
                    .orElse(null);
            if (byDedupKey != null) return byDedupKey;
        }
        if (hasText(providerReference)) {
            PaymentProviderEvent byReference = providerEventRepository
                    .findByProviderAndProviderReference(PaymentProvider.SEPAY, providerReference)
                    .orElse(null);
            if (byReference != null) return byReference;
        }
        return null;
    }

    private void markEvent(
            PaymentProviderEvent event,
            PaymentProviderEventStatus status,
            String message,
            PaymentTransaction transaction) {
        event.setStatus(status);
        event.setMessage(message);
        event.setPaymentTransaction(transaction);
        if (List.of(
                PaymentProviderEventStatus.PROCESSED,
                PaymentProviderEventStatus.IGNORED,
                PaymentProviderEventStatus.REVIEW_REQUIRED).contains(status)) {
            event.setProcessedAtUtc(Instant.now());
            event.setNextRetryAtUtc(null);
        }
        providerEventRepository.save(event);
        if (status == PaymentProviderEventStatus.REVIEW_REQUIRED) {
            if (!needsOriginalDebit(event)) financialJournalService.postUnmatchedProviderMovement(event);
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("providerEventId", event.getProviderEventId());
            detail.put("transferType", event.getTransferType());
            detail.put("amount", event.getAmount());
            detail.put("reason", message);
            reservationAuditService.recordSystem(
                    transaction != null ? transaction.getReservation() : null,
                    "PAYMENT_PROVIDER_EVENT",
                    event.getId(),
                    ReservationAuditAction.PROVIDER_EVENT_REVIEW_REQUIRED,
                    "Sự kiện SePay cần đối soát thủ công",
                    null,
                    Map.of("status", PaymentProviderEventStatus.REVIEW_REQUIRED.name()),
                    detail,
                    null,
                    "PROVIDER_EVENT_REVIEW_REQUIRED:" + event.getId());
        }
    }

    private PaymentTransaction findPayment(String extractedCode, String content) {
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        String code = normalizeCode(extractedCode);
        if (hasText(code)) {
            candidates.add(code);
        }
        Matcher matcher = PAYMENT_CODE.matcher(value(content).toUpperCase(Locale.ROOT));
        while (matcher.find()) {
            candidates.add(matcher.group().toUpperCase(Locale.ROOT));
        }
        for (String candidate : candidates) {
            PaymentTransaction match = transactionRepository.findByTxnRef(candidate).orElse(null);
            if (match != null) return match;
        }
        return null;
    }

    private String resolvePaymentCode(String extractedCode, String content) {
        String normalized = normalizeCode(extractedCode);
        if (hasText(normalized) && PAYMENT_CODE.matcher(normalized).matches()) {
            return normalized;
        }
        Matcher matcher = PAYMENT_CODE.matcher(value(content).toUpperCase(Locale.ROOT));
        return matcher.find() ? matcher.group().toUpperCase(Locale.ROOT) : null;
    }

    private PaymentTransaction findAlreadyRecorded(String providerTransactionId, String providerReference) {
        if (hasText(providerTransactionId)) {
            PaymentTransaction byTransaction = transactionRepository
                    .findByProviderAndProviderTxnId(PaymentProvider.SEPAY, providerTransactionId)
                    .orElse(null);
            if (byTransaction != null) return byTransaction;
        }
        if (hasText(providerReference)) {
            return transactionRepository
                    .findByProviderAndProviderReference(PaymentProvider.SEPAY, providerReference)
                    .orElse(null);
        }
        return null;
    }

    private boolean isConfiguredMerchantAccount(String accountNumber) {
        String configuredAccount = configuredMerchantAccountNumber();
        return hasText(accountNumber)
                && hasText(configuredAccount)
                && eventIdentity.normalizeAccount(configuredAccount)
                .equals(eventIdentity.normalizeAccount(accountNumber));
    }

    private String configuredMerchantAccountNumber() {
        return hasText(config.getMerchantBankAccount())
                ? config.getMerchantBankAccount()
                : config.getQrBankAccount();
    }

    private boolean isProviderTestWebhook(SePayWebhookRequest payload) {
        if (payload == null || payload.getId() == null || payload.getId() != 0L) {
            return false;
        }
        return "SEPAYTEST".equalsIgnoreCase(value(payload.getCode()).trim())
                && "SEPAY TEST WEBHOOK".equalsIgnoreCase(value(payload.getContent()).trim())
                && "SEPAY".equalsIgnoreCase(value(payload.getGateway()).trim())
                && "in".equalsIgnoreCase(value(payload.getTransferType()).trim())
                && value(payload.getReferenceCode()).trim().toUpperCase(Locale.ROOT)
                .startsWith("TEST")
                && value(payload.getDescription()).trim().toLowerCase(Locale.ROOT)
                .contains("sepay test webhook");
    }

    /**
     * Mỗi giao dịch ngân hàng là một lần tiền thật vào tài khoản. Nếu
     * khách quét/chuyển lần nữa sau khi payment code đã được xử lý,
     * không được coi đó là webhook trùng. Ghi một payment riêng để
     * ledger hoàn tiền không làm mất khoản thu thêm này.
     */
    private PaymentTransaction recordAdditionalTransfer(
            PaymentTransaction original,
            String providerTransactionId,
            String providerReference,
            long receivedAmount,
            String gateway,
            String transactionDate) {
        String suffix = UUID.randomUUID().toString().replace("-", "")
                .substring(0, 10).toUpperCase(Locale.ROOT);
        PaymentTransaction captured = PaymentTransaction.builder()
                .reservation(original.getReservation())
                .txnRef(original.getTxnRef() + "X" + suffix)
                .providerTxnId(providerTransactionId)
                .providerReference(providerReference)
                .provider(PaymentProvider.SEPAY)
                .purpose(PaymentPurpose.ADDITIONAL_TRANSFER)
                .status(PaymentStatus.SUCCESS)
                .amount(receivedAmount)
                .expectedAmount(0L)
                .receivedAmount(receivedAmount)
                .acceptedAmount(0L)
                .refundRequiredAmount(receivedAmount)
                .currency("VND")
                .orderInfo("Khoản chuyển thêm cho mã SePay " + original.getTxnRef())
                .bankCode(gateway)
                .cardType("VIETQR")
                .providerPayDate(transactionDate)
                .responseCode("00")
                .paidAt(LocalDateTime.now())
                .paidAtUtc(eventIdentity.parseProviderOccurredAt(transactionDate) != null
                        ? eventIdentity.parseProviderOccurredAt(transactionDate) : Instant.now())
                .message("Khách chuyển thêm sau khi mã thanh toán đã được xử lý; phải hoàn toàn bộ")
                .build();
        return transactionRepository.save(captured);
    }

    private boolean canResumeTimedOutSettlement(PaymentTransaction transaction, Instant occurredAt) {
        if (transaction.getPurpose() != PaymentPurpose.FINAL_PAYMENT || transaction.getCreatedAt() == null
                || !PaymentSessionExpiryService.TIMEOUT_MESSAGE.equals(transaction.getMessage())
                || !canAcceptSuccessfulPayment(transaction, occurredAt)) return false;
        // The reservation lock also serializes opening a new folio, cancelling a QR and posting cash.
        Long reservationId = transaction.getReservation().getId();
        Long openFolio = folioCollections.findByReservationIdAndClosedAtIsNull(reservationId)
                .map(com.hotel.backend.entity.RoomFolioCollection::getId).orElse(null);
        if (!java.util.Objects.equals(openFolio, transaction.getRoomFolioCollectionId())) return false;
        var tender = transaction.getStayTender();
        if (tender == null || tender.slotId() == null) {
            return !transactionRepository.hasOtherSettlementSince(reservationId, PaymentPurpose.FINAL_PAYMENT,
                    transaction.getId(), transaction.getCreatedAt());
        }
        // Only another explicitly scoped room is independent. A whole-stay receipt or
        // new attempt for this room supersedes the QR. acceptInstruction rechecks holds.
        return transactionRepository.findByReservationId(reservationId).stream()
                .filter(other -> other.getPurpose() == PaymentPurpose.FINAL_PAYMENT
                        && !transaction.getId().equals(other.getId())
                        && (other.getCreatedAt() == null || !other.getCreatedAt().isBefore(transaction.getCreatedAt())))
                .noneMatch(other -> other.getStayTender() == null || other.getStayTender().slotId() == null
                        || tender.slotId().equals(other.getStayTender().slotId()));
    }

    private boolean canAcceptSuccessfulPayment(
            PaymentTransaction transaction,
            Instant providerOccurredAtUtc) {
        if (providerOccurredAtUtc == null) {
            return false;
        }
        if (transaction.getCreatedAt() != null) {
            // SePay transactionDate is normally precise only to whole seconds,
            // while PostgreSQL/JPA keeps payment.created_at at microsecond precision.
            // Compare against the start of the creation second so a real transfer
            // stamped "10:30:00" is not rejected merely because the QR row was
            // persisted at "10:30:00.026".
            Instant acceptanceStartsAt = toProviderInstant(transaction.getCreatedAt())
                    .truncatedTo(ChronoUnit.SECONDS);
            if (providerOccurredAtUtc.isBefore(acceptanceStartsAt)) {
                return false;
            }
        }
        Instant expiresAt = transaction.getExpiresAtUtc() != null
                ? transaction.getExpiresAtUtc()
                : transaction.getExpiresAt() != null
                ? toProviderInstant(transaction.getExpiresAt()) : null;
        if (expiresAt != null && !providerOccurredAtUtc.isBefore(expiresAt)) {
            return false;
        }
        ReservationStatus status = transaction.getReservation().getStatus();
        if (transaction.getPurpose() == PaymentPurpose.DEPOSIT) {
            return status == ReservationStatus.PAYMENT_PENDING;
        }
        return status == ReservationStatus.CHECKED_IN;
    }

    private Instant toProviderInstant(LocalDateTime localDateTime) {
        return localDateTime.atZone(HOTEL_ZONE).toInstant();
    }

    private String safeTemplate(String template) {
        String normalized = value(template).trim().toLowerCase(Locale.ROOT);
        return java.util.Set.of("compact", "qronly", "standee").contains(normalized)
                ? normalized : "compact";
    }

    private java.util.Optional<String> optional(String value) {
        return hasText(value) ? java.util.Optional.of(value.trim()) : java.util.Optional.empty();
    }

    private String normalizeCode(String value) {
        return value(value).replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
    }

    private String maskAccount(String value) {
        String normalized = eventIdentity.normalizeAccount(value);
        if (normalized.length() <= 4) return normalized;
        return "****" + normalized.substring(normalized.length() - 4);
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private String value(String value) {
        return value != null ? value : "";
    }
}
