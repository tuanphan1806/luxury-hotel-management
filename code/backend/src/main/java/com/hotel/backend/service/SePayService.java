package com.hotel.backend.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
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

import static com.hotel.backend.util.PaymentUtil.HOTEL_ZONE;
import static com.hotel.backend.constant.SePayEvidence.*;

@Slf4j(topic = "SEPAY-SERVICE")
@Service
@RequiredArgsConstructor
public class SePayService {
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.hotel.backend.service.StaySettlementService settlements;

    private static final Pattern PAYMENT_CODE = Pattern.compile("(?i)LP[0-9A-Z]{8,38}");
    private static final Pattern MEMO_PAYMENT_TOKEN = Pattern.compile("LP[0-9A-Z]{8,}+");
    private static final Pattern GENERATED_PAYMENT_CODE = Pattern.compile("LP[1-9][0-9]{0,18}[A-Z0-9]{8}[A-F0-9]{6}");
    private static final Pattern BANK_TRACE_SUFFIX = Pattern.compile("FT[0-9]{4,20}");
    private static final Pattern REFUND_CODE = Pattern.compile(
            "(?i)(?<![0-9A-Z])RF[0-9A-Z]{16}(?=$|[^0-9A-Z]|TK[0-9]+(?![0-9A-Z]))");
    private static final Pattern REFUND_WITH_REVISION = Pattern.compile(
            "(" + REFUND_CODE.pattern() + ")(?:[^0-9A-Z]*(TK[0-9]{1,19})(?![0-9A-Z]))?");
    private static final EnumSet<RefundStatus> DEBIT_MATCH_STATUSES = EnumSet.of(
            RefundStatus.AWAITING_CUSTOMER_INFO,
            RefundStatus.REQUESTED,
            RefundStatus.PROCESSING,
            RefundStatus.READY_FOR_MANUAL_TRANSFER,
            RefundStatus.SUCCEEDED);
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
        return LocalDateTime.now(HOTEL_ZONE).plusMinutes(config.getPaymentTimeoutMinutes());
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
            SePayWebhookRequest payload = objectMapper.readerFor(SePayWebhookRequest.class)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(rawBody);
            if (payload == null) throw new AppException(ErrorCode.INVALID_REQUEST, "Webhook SePay trống");
            // The Dashboard's "Test send" is a signed connectivity probe, not a
            // bank transaction.  It deliberately uses a synthetic merchant
            // account (currently 0000000000), so acknowledge only the provider's
            // explicit test markers and never ingest it into the financial ledger.
            // Real events with a mismatched account still fail in processIncoming.
            if (isProviderTestWebhook(payload)) {
                return Map.of("success", true, "message", "provider_test_acknowledged");
            }
            if (value(payload.getTransferType()).length() > 10 || value(payload.getTransactionDate()).length() > 40
                    || value(payload.getReferenceCode()).length() > 255) {
                throw new AppException(ErrorCode.INVALID_REQUEST, "Dữ liệu webhook SePay vượt độ dài cho phép");
            }
            Long id = payload.transactionId();
            String outcome = processIncoming(
                    id != null ? id.toString() : null,
                    payload.getReferenceCode(),
                    payload.getAccountNumber(),
                    payload.getTransferType(),
                    payload.amountVnd(),
                    payload.getAccumulated(),
                    payload.getCode(),
                    payload.getContent(),
                    payload.getGateway(),
                    payload.getTransactionDate(),
                    "sepay_webhook",
                    eventIdentity.sha256(rawBody), eventIdentity.compactHash(rawBody));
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
                        String.valueOf(transferAmount))), null);
    }

    private boolean cancellationDebit(PaymentProviderEvent e) {
        String code = e.getPaymentCode();
        String attempt = e.getRefundAttempt();
        String attemptCode = attempt != null && attempt.contains(" TK") ? attempt.substring(0, attempt.indexOf(" TK")) : null;
        if ("in".equalsIgnoreCase(e.getTransferType())) return code == null && isCancellationRefund(attemptCode);
        return "out".equalsIgnoreCase(e.getTransferType()) && (isCancellationRefund(code)
                || (!java.util.Objects.equals(code, attemptCode) && isCancellationRefund(attemptCode)));
    }

    private boolean isCancellationRefund(String code) {
        return hasText(code) && refundRepository.findByRefundCode(code)
                .filter(r -> r.cancellationAllocation() && !r.requiresCashClaim()).isPresent();
    }

    @Transactional(readOnly = true)
    public List<SePayReviewEventResponse> getReviewQueue() {
        return providerEventRepository.reviewQueue(PaymentProvider.SEPAY)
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
        var rows = providerEventRepository.reviewPage(PaymentProvider.SEPAY, term.trim(), PageRequest.of(page, size));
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
                && event.getDisputedRefundCodes().isEmpty() && !withheld(event.getLastError())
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
        PaymentProviderEvent event = requireFinancialReviewEvent(eventId);
        if (cancellationDebit(event)) throw new AppException(ErrorCode.INVALID_REQUEST,
                "Đối chiếu tiền về trên đúng phiếu hoàn.");
        if (!"in".equalsIgnoreCase(value(event.getTransferType()))) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ giao dịch tiền vào mới được match với payment");
        }
        // The bank clock determines whether this transfer predates the QR.
        Instant occurredAt = event.getProviderOccurredAtUtc();
        if (occurredAt != null && request.getProviderOccurredAtUtc() != null
                && !occurredAt.equals(request.getProviderOccurredAtUtc())) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Không được thay đổi thời điểm ngân hàng đã ghi nhận.");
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

        if (occurredAt == null) occurredAt = request.getProviderOccurredAtUtc();
        if (occurredAt == null) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Event thiếu providerOccurredAt; cần cung cấp providerOccurredAtUtc đã đối soát");
        }
        if (event.getAmount() == null || event.getAmount() <= 0L) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Event không có số tiền vào hợp lệ để match");
        }

        if (event.getProviderOccurredAtUtc() == null) {
            if (occurredAt.isAfter(Instant.now()))
                throw new AppException(ErrorCode.INVALID_REQUEST, "Thời điểm ngân hàng không thể ở tương lai.");
            event.setProviderOccurredAtUtc(occurredAt);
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
        PaymentProviderEvent event = requireFinancialReviewEvent(eventId);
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
        if (PENDING_COMPLETION.equals(event.getLastError()) ||
                (!"in".equalsIgnoreCase(event.getTransferType()) && withheld(event.getLastError()))) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Giao dịch có thể là tiền ra, cần xác minh chứng từ gốc trước khi xử lý.");
        }
        if (cancellationDebit(event)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Báo nợ hoàn cọc phải được quản lý đối soát trên đúng phiếu hoàn.");
        }
        if (request.getEventVersion() == null || !request.getEventVersion().equals(event.getVersion()))
            throw new AppException(ErrorCode.SEPAY_REVIEW_CHANGED);
        event.setStatus(PaymentProviderEventStatus.IGNORED);
        event.setReviewedBy(reviewerName(reviewer));
        event.setReviewedAtUtc(Instant.now());
        event.setReviewNote(request.getReason().trim());
        event.setMessage("Staff/Admin ignore review event: " + request.getReason().trim());
        event.setProcessedAtUtc(Instant.now());
        event.setNextRetryAtUtc(null);
        // Preserve an incomplete delivery's reason. A later signed original is new evidence.
        if (!withheld(event.getLastError())) event.setLastError(null);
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
        PaymentProviderEvent event = requireFinancialReviewEvent(eventId);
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

    private PaymentProviderEvent requireFinancialReviewEvent(String eventId) {
        var event = requireReviewEventForUpdate(eventId);
        if (withheld(event.getLastError())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chứng từ SePay không hợp lệ. Đối chiếu giao dịch gốc trước khi ghi nhận tiền.");
        }
        return event;
    }

    private PaymentProviderEvent requireReviewEventForUpdate(String eventId) {
        PaymentProviderEvent event = providerEventRepository.findByIdForUpdate(eventId)
                .filter(item -> item.getProvider() == PaymentProvider.SEPAY)
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy sự kiện SePay"));
        if (!event.getDisputedRefundCodes().isEmpty()) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chứng từ mâu thuẫn với phiếu hoàn. Không bỏ qua, ghép hoặc chi lại.");
        }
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
        return findExistingEvent(dedupKey, eventId, durableReference, transaction.transferType()) != null;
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
            String payloadHash,
            String compactHash) {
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
        // An exact RF on a directionless notice is sufficient to hold this QR.
        // Only a verified transfer direction can ever authorize a posting.
        var debitCodes = "in".equalsIgnoreCase(transferType) ? new LinkedHashSet<String>() : resolveRefundCodes(content);
        if (!"in".equalsIgnoreCase(transferType)) {
            if (debitCodes.size() == 1) paymentCode = debitCodes.iterator().next();
            else if (debitCodes.size() > 1 || "out".equalsIgnoreCase(transferType)) paymentCode = null;
        }
        var attempt = refundAttempt(transferType, paymentCode, content);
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
        var original = PaymentProviderEvent.builder()
                .provider(PaymentProvider.SEPAY)
                .providerEventId(eventId)
                .providerReference(durableReference)
                .bankReferenceCode(providerReference)
                .providerTxnId(providerTransactionId)
                .merchantAccountId(merchantAccountId)
                .dedupKey(dedupKey)
                .status(PaymentProviderEventStatus.RECEIVED)
                .payloadHash(payloadHash)
                .compactPayloadHash(compactHash)
                .transferType(transferType)
                .accountNumberMasked(maskAccount(accountNumber))
                .amount(receivedAmount)
                .paymentCode(paymentCode)
                .providerOccurredAt(transactionDate)
                .providerOccurredAtUtc(providerOccurredAtUtc)
                .receivedAtUtc(Instant.now())
                .refundAttempt(attempt.value())
                .message(receiptMessage(source, transferType, attempt.value()))
                .build();
        // Persist every exact candidate at intake, before the independent claim.
        // Never choose the first RF or recreate a second financial receipt.
        if (debitCodes.size() > 1 || attempt.conflict()) original.getDisputedRefundCodes().addAll(debitCodes);
        if (debitCodes.size() > 1 && hasText(compactHash)
                && (!hasText(transferType) || "out".equalsIgnoreCase(transferType))) {
            original.setMixedRefundHash(mixedRefundHash(content));
        }

        if (attempt.conflict()) {
            return queueUnverifiedWebhook(original, CONFLICT, "Có nhiều phiên bản tài khoản cho cùng mã hoàn.");
        }
        if ("sepay_webhook".equals(source)) {
            String issue = webhookIssue(original);
            if (issue != null) return queueUnverifiedWebhook(original, INVALID_WEBHOOK, issue);
            original.setVerifiedReceiptHash(eventIdentity.receiptHash(original));
        }

        PaymentProviderEvent duplicateEvent = findExistingEvent(dedupKey, eventId, durableReference, transferType);
        if (duplicateEvent == null && eventIdentity.verified(original) && "out".equalsIgnoreCase(transferType)
                && hasText(providerReference)) {
            duplicateEvent = scopedCounterpart(original, null)
                    .filter(this::directionlessNotice)
                    .filter(e -> eventIdentity.canSupplement(e, original) || incompatiblePayee(e, original, content))
                    .orElse(null);
        }
        if (separateWebhook(duplicateEvent, original, content)) duplicateEvent = null;
        if (duplicateEvent != null && "out".equalsIgnoreCase(transferType) && hasText(paymentCode)
                && eventIdentity.samePayload(duplicateEvent, original) && missingLegacyCode(duplicateEvent)
                && awaitingLegacyRecovery(duplicateEvent)) {
            // The original memo may arrive while another worker owns the claim or during backoff.
            var held = reloadProcessingEvent(duplicateEvent);
            if (missingLegacyCode(held) && eventIdentity.samePayload(held, original)) {
                if (!eventIdentity.consistentDebit(held, original)) {
                    if (needsOriginalDebit(held)) return holdLegacyDebit(held, true);
                } else if (needsOriginalDebit(held)) {
                    acceptOriginalFields(held, original);
                    held.setLastError(null);
                    held.setStatus(PaymentProviderEventStatus.PROCESSING);
                    return applyOutgoingToRefund(held, content, held.getAmount());
                } else if (held.getStatus() == PaymentProviderEventStatus.PROCESSING
                        || held.getStatus() == PaymentProviderEventStatus.FAILED_RETRYABLE) {
                    acceptOriginalFields(held, original);
                    providerEventRepository.save(held);
                }
            }
            String outcome = existingEventOutcome(held, original, content);
            return outcome != null ? outcome : "retry_scheduled";
        }
        String duplicateOutcome = existingEventOutcome(duplicateEvent, original, content);
        if (duplicateOutcome != null) return duplicateOutcome;

        return ingestAndProcess(duplicateEvent != null ? duplicateEvent : original, original, content, gateway, source);
    }

    private String ingestAndProcess(PaymentProviderEvent candidate, PaymentProviderEvent original,
                                    String content, String gateway, String source) {
        var event = ingest(candidate);
        // ingest runs independently. A concurrent first delivery may just have
        // won the reference that was free at the earlier lookup.
        if (separateWebhook(event, original, content)) event = ingest(original);
        if (CONFLICT.equals(original.getLastError()) && CONFLICT.equals(event.getLastError())
                && eventIdentity.samePayload(event, original)) recordReview(event, null);
        String racedOutcome = existingEventOutcome(event, original, content);
        if (racedOutcome != null) return racedOutcome;

        return processClaim(providerEventService.startProcessing(event), original, content, gateway, source);
    }

    private boolean separateWebhook(PaymentProviderEvent existing, PaymentProviderEvent incoming, String content) {
        if (existing == null || !eventIdentity.verified(incoming)
                || incoming.getProviderEventId().equals(existing.getProviderEventId())) return false;
        // UUIDs from the transaction API may be aliases of the same webhook.
        // Two different positive webhook IDs are never a replay of each other.
        // A positive ID on a historical row predates the optional receipt digest.
        boolean otherWebhook = value(existing.getProviderEventId()).matches("[1-9][0-9]*");
        boolean oppositeDirection = hasText(existing.getTransferType())
                && !existing.getTransferType().equalsIgnoreCase(incoming.getTransferType());
        boolean conflictingPartial = !hasText(existing.getProviderTxnId())
                && (INVALID_WEBHOOK.equals(existing.getLastError()) || eventIdentity.dismissedIncomplete(existing))
                && !eventIdentity.canSupplement(existing, incoming);
        if (!otherWebhook && !conflictingPartial && !oppositeDirection) return false;
        // Keep both identities. An ID-less notice and the subsequent signed
        // debit can share the scoped bank key but disagree about the payee.
        // Persist the hold with the incoming row, before any independent claim.
        if (conflictingPartial && incompatiblePayee(existing, incoming, content)) {
            incoming.getDisputedRefundCodes().add(existing.getPaymentCode());
            if (debitCode(incoming)) incoming.getDisputedRefundCodes().add(incoming.getPaymentCode());
            incoming.setLastError(CONFLICT);
            incoming.setStatus(PaymentProviderEventStatus.REVIEW_REQUIRED);
            incoming.setProcessedAtUtc(incoming.getReceivedAtUtc());
            incoming.setMessage("Mã hoàn hoặc phiên bản tài khoản trên báo nợ không khớp. Giữ phiếu chờ kiểm tra chứng từ gốc.");
        }
        incoming.setProviderReference(eventIdentity.reviewReference(incoming));
        incoming.setVerifiedReceiptHash(eventIdentity.receiptHash(incoming));
        return true;
    }

    private boolean incompatiblePayee(PaymentProviderEvent notice, PaymentProviderEvent debit, String content) {
        if (hasText(notice.getProviderTxnId()) || !debitCode(notice)
                || !"out".equalsIgnoreCase(debit.getTransferType())
                || !hasText(notice.getBankReferenceCode()) || !hasText(debit.getBankReferenceCode())
                || !hasText(notice.getProviderReference())) return false;
        // The key covers the hotel account, reference, amount and time. When the notice
        // omitted direction, compare that exact scope without inferring a debit from it.
        String scope = scopedReference(debit, notice.getTransferType());
        if (!notice.getProviderReference().equals(scope)) return false;
        if (CONFLICT.equals(notice.getLastError())) return true;
        if (debit.getMixedRefundHash() != null) {
            // Membership alone cannot distinguish RF-A TK1 from RF-A TK3.
            // Use only the pairs in this authenticated memo, never a growing hold set.
            if (!hasText(content) || !debit.getMixedRefundHash().equals(mixedRefundHash(content))) return true;
            String code = notice.getPaymentCode();
            // A bare RF supplies no TK. It can corroborate an unallocated movement,
            // never select a recipient or authorize a payout.
            String attempt = "NO_REVISION".equals(notice.getRefundAttempt()) ? null : notice.getRefundAttempt();
            var matcher = REFUND_WITH_REVISION.matcher(content.toUpperCase(Locale.ROOT));
            boolean found = false;
            while (matcher.find()) {
                if (!code.equals(matcher.group(1))) continue;
                found = true;
                String revision = matcher.group(2) == null ? "NO_REVISION" : code + " " + matcher.group(2);
                if (hasText(attempt) && !attempt.equals(revision)) return true;
                attempt = revision;
            }
            return !found;
        }
        return !notice.getPaymentCode().equals(debit.getPaymentCode())
                || eventIdentity.contradictoryFacts(notice, debit);
    }

    // An ID owner, a scoped debit and a directionless notice can occupy three rows.
    // A compatible row must never mask a second, contradictory one. Lock in ID order.
    private List<PaymentProviderEvent> lockDebitScope(PaymentProviderEvent snapshot, PaymentProviderEvent receipt) {
        entityManager.clear();
        return providerEventRepository.lockCorrectionCandidates(PaymentProvider.SEPAY, snapshot.getId(),
                snapshot.getProviderEventId(), scopedReference(receipt, "out"), scopedReference(receipt, null));
    }

    private PaymentProviderEvent lockedEvent(List<PaymentProviderEvent> rows, PaymentProviderEvent snapshot) {
        return rows.stream().filter(e -> snapshot.getId().equals(e.getId())).findFirst()
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    private boolean holdIncompatibleNotices(List<PaymentProviderEvent> rows, PaymentProviderEvent event,
                                            PaymentProviderEvent incoming, String content) {
        if (!"out".equalsIgnoreCase(incoming.getTransferType())) return false;
        var codes = new java.util.TreeSet<String>();
        for (var notice : rows) {
            if (incompatiblePayee(notice, incoming, content)) {
                codes.add(notice.getPaymentCode());
                codes.addAll(notice.getDisputedRefundCodes());
            }
        }
        if (codes.isEmpty()) return false;
        if (debitCode(event)) codes.add(event.getPaymentCode());
        if (debitCode(incoming)) codes.add(incoming.getPaymentCode());
        codes.addAll(incoming.getDisputedRefundCodes());
        return recordDispute(event, incoming, codes, true);
    }

    private PaymentProviderEvent ingest(PaymentProviderEvent event) {
        try {
            return providerEventService.ingest(event);
        } catch (DataIntegrityViolationException race) {
            return providerEventService.findExisting(event).orElseThrow(() -> race);
        }
    }

    private String webhookIssue(PaymentProviderEvent event) {
        if (!hasText(event.getProviderTxnId())) return "Thiếu ID giao dịch SePay hợp lệ.";
        if (event.getAmount() == null) return "Số tiền SePay phải là số nguyên dương theo đồng.";
        if (!"in".equalsIgnoreCase(event.getTransferType()) && !"out".equalsIgnoreCase(event.getTransferType()))
            return "Không xác định được chiều chuyển tiền.";
        if (event.getProviderOccurredAtUtc() == null) return "Thiếu hoặc sai thời điểm giao dịch SePay.";
        if (event.getProviderOccurredAtUtc().isAfter(event.getReceivedAtUtc()))
            return "Thời điểm giao dịch SePay ở tương lai.";
        return null;
    }

    private String scopedReference(PaymentProviderEvent receipt, String direction) {
        return eventIdentity.stableProviderReference(receipt.getBankReferenceCode(),
                configuredMerchantAccountNumber(), direction, receipt.getAmount(), null, receipt.getProviderOccurredAt(), null);
    }

    private java.util.Optional<PaymentProviderEvent> scopedCounterpart(PaymentProviderEvent receipt, String direction) {
        return providerEventRepository.findByProviderAndProviderReference(PaymentProvider.SEPAY, scopedReference(receipt, direction));
    }

    private String queueUnverifiedWebhook(PaymentProviderEvent receipt, String error, String reason) {
        // Persist as non-claimable from the first commit. A crash or retry must never turn
        // a malformed notification into a real bank movement (including suspense postings).
        receipt.setStatus(PaymentProviderEventStatus.REVIEW_REQUIRED);
        receipt.setLastError(error);
        receipt.setProcessedAtUtc(receipt.getReceivedAtUtc());
        receipt.setMessage(reason + " Chưa ghi sổ. Cần kiểm tra chứng từ gốc trước khi xử lý.");
        boolean missingId = !hasText(receipt.getProviderTxnId());
        if (missingId) receipt.setDedupKey("invalid:" + receipt.getCompactPayloadHash());
        // Only a scoped bank reference can join an ID-less delivery to its later original.
        // Do not reserve a real transfer's reference for a bad amount or date.
        if (!missingId || !hasText(receipt.getBankReferenceCode()) || receipt.getAmount() == null
                || receipt.getProviderOccurredAtUtc() == null
                || receipt.getProviderOccurredAtUtc().isAfter(receipt.getReceivedAtUtc())) {
            receipt.setProviderReference(null);
        }
        var saved = ingest(receipt);
        PaymentProviderEvent locked;
        if (missingId && hasText(receipt.getProviderReference()) && debitCode(receipt)
                && (!hasText(receipt.getTransferType()) || "out".equalsIgnoreCase(receipt.getTransferType()))) {
            var rows = lockDebitScope(saved, receipt);
            locked = lockedEvent(rows, saved);
            if (!hasText(receipt.getTransferType())) {
                for (var debit : rows) {
                    if (!"out".equalsIgnoreCase(debit.getTransferType())) continue;
                    if (incompatiblePayee(receipt, debit, null)) {
                        var codes = new java.util.TreeSet<>(debit.getDisputedRefundCodes());
                        codes.add(receipt.getPaymentCode());
                        if (debitCode(debit)) codes.add(debit.getPaymentCode());
                        recordDispute(locked, receipt, codes, true);
                        return "payment_review_required";
                    }
                    if (eventIdentity.samePayload(locked, receipt) && retireLockedNotice(locked, debit))
                        return "already_processed";
                }
            } else if (holdIncompatibleNotices(rows, locked, receipt, null)) {
                return "payment_review_required";
            }
        } else {
            locked = reloadProcessingEvent(saved);
        }
        // A new partial can constrain an unknown field but must never be
        // merged into a receipt that could itself be posted on recovery.
        if (INVALID_WEBHOOK.equals(locked.getLastError()) && INVALID_WEBHOOK.equals(error)
                && eventIdentity.samePendingDebit(locked, receipt)
                && !eventIdentity.samePayload(locked, receipt)
                && !eventIdentity.contradictoryFacts(locked, receipt)
                && eventIdentity.rememberSupplement(locked, receipt)) {
            reservationAuditService.recordSystem(null, "PAYMENT_PROVIDER_EVENT", locked.getId(),
                    ReservationAuditAction.PROVIDER_EVENT_REVIEW_REQUIRED,
                    "Lưu thêm thông tin kiểm tra báo nợ. Chưa ghi sổ.",
                    Map.of("payloadHash", locked.getPayloadHash()), Map.of("payloadHash", receipt.getPayloadHash()),
                    null, null, "sepay-constraint:" + locked.getId() + ":" + receipt.getCompactPayloadHash());
        }
        // Only an exact redelivery can restore missing RF/TK evidence on a pre-upgrade notice.
        if (receipt.getMixedRefundHash() != null && locked.getMixedRefundHash() == null
                && INVALID_WEBHOOK.equals(locked.getLastError()) && eventIdentity.samePayload(locked, receipt)
                && locked.getDisputedRefundCodes().equals(receipt.getDisputedRefundCodes())) {
            locked.setMixedRefundHash(receipt.getMixedRefundHash());
        }
        if (INVALID_WEBHOOK.equals(error) && INVALID_WEBHOOK.equals(locked.getLastError())
                && locked.getStatus() == PaymentProviderEventStatus.REVIEW_REQUIRED
                && (debitCode(receipt) || receipt.getMixedRefundHash() != null)
                && locked.getDisputedRefundCodes().isEmpty() && locked.getMixedRefundHash() == null
                && eventIdentity.sameIncompleteDebit(locked, receipt)) {
            // Index the first signed RF/TK evidence, including a set of pairs.
            // Leave the original bank fields and payload digest untouched.
            if (receipt.getMixedRefundHash() != null) {
                locked.setMixedRefundHash(receipt.getMixedRefundHash());
                locked.getDisputedRefundCodes().addAll(receipt.getDisputedRefundCodes());
            } else {
                locked.setPaymentCode(receipt.getPaymentCode());
                locked.setRefundAttempt(receipt.getRefundAttempt());
            }
            reservationAuditService.recordSystem(null, "PAYMENT_PROVIDER_EVENT", locked.getId(),
                    ReservationAuditAction.PROVIDER_EVENT_REVIEW_REQUIRED,
                    "Đã nhận thêm mã hoàn. Chưa ghi sổ, chờ chứng từ đầy đủ.",
                    Map.of("payloadHash", locked.getPayloadHash()),
                    Map.of("payloadHash", receipt.getPayloadHash(), "refundCodes",
                            debitCode(receipt) ? List.of(receipt.getPaymentCode()) : receipt.getDisputedRefundCodes()),
                    null, null, "sepay-partial-code:" + locked.getId());
        }
        if (registerDispute(locked, receipt)) return "payment_review_required";
        if (error.equals(locked.getLastError())) {
            recordReview(locked, null);
        } else if (unfinished(locked) && eventIdentity.samePayload(locked, receipt)) {
            // An older decoder could have truncated this very payload. Do not let its
            // already scheduled claim settle the truncated amount after this transaction.
            return quarantine(locked, CONFLICT, "Chứng từ gốc không hợp lệ. Chưa ghi sổ, cần xác minh giao dịch.");
        }
        return "payment_review_required";
    }

    @Transactional(rollbackFor = Exception.class)
    public void recoverInterrupted(PaymentProviderEvent snapshot) {
        processClaim(snapshot, null, null, null, "sepay_recovery");
    }

    private String processClaim(PaymentProviderEvent event, PaymentProviderEvent original, String content,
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
            var scope = "out".equalsIgnoreCase(event.getTransferType()) && hasText(event.getBankReferenceCode())
                    ? lockDebitScope(event, event) : List.<PaymentProviderEvent>of();
            event = scope.isEmpty() ? reloadProcessingEvent(event) : lockedEvent(scope, event);
            if (event.getStatus() != PaymentProviderEventStatus.PROCESSING
                    || event.getProcessingAttempts() != attempt) {
                String outcome = existingEventOutcome(event, original, content);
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
            boolean sameBody = eventIdentity.samePayload(event, original);
            if (missingLegacyCode(event)) {
                if (!sameBody || !eventIdentity.consistentDebit(event, original))
                    return holdLegacyDebit(event, sameBody);
                event.setRefundAttempt(original.getRefundAttempt());
            } else if (!"sepay_reconciliation".equals(source) || !sameBody || event.getCompactPayloadHash() != null) {
                if (!eventIdentity.consistentStoredReceipt(event, configuredMerchantAccountNumber())
                        || (event.getVerifiedReceiptHash() != null && !eventIdentity.verified(event))
                        || (sameBody && !eventIdentity.consistentReplay(event, original))) {
                    return quarantine(event, CONFLICT,
                            "Dữ liệu đã lưu mâu thuẫn với chứng từ. Chưa ghi sổ, cần đối soát.");
                }
                if (!eventIdentity.verified(event)) {
                    if (!sameBody) return waitForOriginal(event);
                    acceptOriginalFields(event, original);
                    paymentCode = event.getPaymentCode();
                }
            }
            if (!sameBody) {
                gateway = null;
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
            if (holdIncompatibleNotices(scope, event, event, content)) return "outgoing_refund_review_required";
            if (hasText(durableReference) && durableReference.startsWith("SEPAY-CHECK-")) {
                markEvent(event, PaymentProviderEventStatus.REVIEW_REQUIRED,
                        "Trùng thông tin với chứng từ khác. Đối chiếu từng ID SePay trước khi xử lý.", null);
                return "payment_review_required";
            }
            if (!event.getDisputedRefundCodes().isEmpty()) return reviewMixedDebit(event);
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
            PaymentTransaction transaction = hasText(paymentCode)
                    ? transactionRepository.findByTxnRef(paymentCode).orElse(null) : null;
            if (transaction == null || transaction.getProvider() != PaymentProvider.SEPAY) {
                markEvent(event, PaymentProviderEventStatus.REVIEW_REQUIRED,
                        transaction == null
                                ? "Không xác định được một mã thanh toán SePay duy nhất. Kiểm tra trước khi ghép."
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

    private String reviewMixedDebit(PaymentProviderEvent event) {
        markEvent(event, PaymentProviderEventStatus.REVIEW_REQUIRED,
                "Giao dịch có nhiều mã hoàn. Đối chiếu chứng từ gốc trước khi chi tiếp.", null);
        return "outgoing_refund_review_required";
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

    private String holdLegacyDebit(PaymentProviderEvent event, boolean conflict) {
        String message = conflict
                ? "Báo nợ cũ mâu thuẫn với chứng từ gốc. Cần đối soát trước khi chi tiếp."
                : "Giao dịch tiền ra cũ thiếu mã hoàn. Cần đối soát với chứng từ gốc trước khi chi tiếp.";
        if (!needsOriginalDebit(event) || !message.equals(event.getMessage())) {
            event.setLastError(LEGACY_DEBIT);
            markEvent(event, PaymentProviderEventStatus.REVIEW_REQUIRED, message, null);
        }
        return "outgoing_refund_review_required";
    }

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
    private record RefundAttempt(String value, boolean conflict) {
        private static final RefundAttempt NONE = new RefundAttempt(null, false);
        private static final RefundAttempt AMBIGUOUS = new RefundAttempt(null, true);
    }

    private RefundAttempt refundAttempt(String direction, String paymentCode, String content) {
        if ("in".equalsIgnoreCase(direction) &&
                (hasText(paymentCode) || PAYMENT_CODE.matcher(value(content)).find())) return RefundAttempt.NONE;
        var codes = resolveRefundCodes(content);
        if (codes.size() != 1) return RefundAttempt.NONE;
        String code = codes.iterator().next();
        var matcher = Pattern.compile("(?i)(?<![A-Z0-9])" + Pattern.quote(code)
                + "[^A-Z0-9]*(TK[0-9]{1,19})(?![A-Z0-9])").matcher(value(content));
        String attempt = null;
        while (matcher.find()) {
            String next = code + " " + matcher.group(1).toUpperCase(Locale.ROOT);
            if (attempt != null && !attempt.equals(next)) return RefundAttempt.AMBIGUOUS;
            attempt = next;
        }
        if (attempt == null && "out".equalsIgnoreCase(direction)) attempt = "NO_REVISION";
        return new RefundAttempt(attempt, false);
    }

    private String receiptMessage(String source, String direction, String attempt) {
        return "out".equalsIgnoreCase(direction)
                ? DEBIT_RECEIPT + (attempt == null ? "NO_REVISION" : attempt)
                : "Đã nhận sự kiện từ " + source;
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

    // Compare the original pairs independently of display order or punctuation.
    // A TK moved to a different RF must not match, even when both sets of RFs agree.
    private String mixedRefundHash(String content) {
        var pairs = new java.util.TreeSet<String>();
        var matcher = REFUND_WITH_REVISION.matcher(value(content).toUpperCase(Locale.ROOT));
        while (matcher.find()) pairs.add(matcher.group(1) + ":" + value(matcher.group(2)));
        return eventIdentity.sha256(String.join("|", pairs));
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

    private boolean unfinished(PaymentProviderEvent event) {
        return event.getStatus() == PaymentProviderEventStatus.PROCESSING
                || event.getStatus() == PaymentProviderEventStatus.RECEIVED
                || event.getStatus() == PaymentProviderEventStatus.FAILED_RETRYABLE;
    }

    private String quarantine(PaymentProviderEvent event, String reason, String message) {
        event.setLastError(reason);
        markEvent(event, PaymentProviderEventStatus.REVIEW_REQUIRED, message, null);
        return "out".equalsIgnoreCase(event.getTransferType())
                ? "outgoing_refund_review_required" : "payment_review_required";
    }

    private String waitForOriginal(PaymentProviderEvent event) {
        return quarantine(event, NEEDS_ORIGINAL,
                "Giao dịch cũ chưa có đủ bằng chứng. Chờ bản tin gốc từ SePay, không thu hoặc chi lại.");
    }

    private void acceptOriginalFields(PaymentProviderEvent event, PaymentProviderEvent original) {
        event.setPaymentCode(original.getPaymentCode());
        event.setRefundAttempt(original.getRefundAttempt());
        event.setMixedRefundHash(original.getMixedRefundHash());
        event.setMessage(original.getMessage());
        event.setCompactPayloadHash(original.getCompactPayloadHash());
        event.setVerifiedReceiptHash(eventIdentity.receiptHash(event));
    }

    // This is a new authenticated delivery, never data entered at the desk. Preserve
    // both digests and the original arrival time in the audit trail before promotion.
    private String resumeReview(PaymentProviderEvent snapshot, PaymentProviderEvent original, String content) {
        if (original == null || !eventIdentity.verified(original)) return "review_already_queued";
        entityManager.clear();
        String directionless = "out".equalsIgnoreCase(original.getTransferType()) && hasText(original.getBankReferenceCode())
                ? scopedReference(original, null) : null;
        var locked = providerEventRepository.lockCorrectionCandidates(PaymentProvider.SEPAY,
                snapshot.getId(), original.getProviderEventId(), original.getProviderReference(), directionless);
        var event = locked.stream().filter(e -> original.getProviderEventId().equals(e.getProviderEventId()))
                .findFirst().orElseGet(() -> locked.stream().filter(e -> snapshot.getId().equals(e.getId()))
                        .findFirst().orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND)));
        // Another transaction may have filled the missing ID while we waited
        // for the lock. Never acknowledge a different ID as its replay.
        if (separateWebhook(event, original, content))
            return ingestAndProcess(original, original, content, null, "sepay_webhook");
        boolean dismissed = eventIdentity.dismissedIncomplete(event);
        if (!dismissed && event.getStatus() != PaymentProviderEventStatus.REVIEW_REQUIRED) return "already_processed";
        if (NEEDS_ORIGINAL.equals(event.getLastError())) {
            if (!eventIdentity.consistentReplay(event, original)) return "review_already_queued";
            acceptOriginalFields(event, original);
            event.setLastError(null);
            event.setStatus(PaymentProviderEventStatus.PROCESSING);
            providerEventRepository.saveAndFlush(event);
            return processClaim(event, original, debitMemo(event), null, "sepay_recovery");
        }
        if (!dismissed && !INVALID_WEBHOOK.equals(event.getLastError())) return "review_already_queued";
        if (holdIncompatibleNotices(locked, event, original, content)) return "review_already_queued";
        boolean mixed = matchingMixedDebit(event, original);
        if (!mixed && (registerDispute(event, original) || !event.getDisputedRefundCodes().isEmpty()
                || !eventIdentity.canSupplement(event, original))) return "review_already_queued";
        var owner = locked.stream().filter(e -> !e.getId().equals(event.getId())
                && original.getProviderReference().equals(e.getProviderReference())).findFirst().orElse(null);
        boolean occupied = owner != null;
        boolean priorDismissal = dismissed;
        if (occupied && !separateWebhook(owner, original, content)) {
            // Both signed partials must independently agree with the complete receipt.
            // Never merge two provider IDs or reconstruct a transfer from partials alone.
            if (!isSupportingNotice(owner, event, original)) return "review_already_queued";
            priorDismissal |= eventIdentity.dismissedIncomplete(owner);
            retireSupportingNotice(owner, event);
            occupied = false;
        }
        var before = new LinkedHashMap<String, Object>();
        before.put("payloadHash", event.getPayloadHash());
        before.put("providerEventId", event.getProviderEventId());
        before.put("receivedAtUtc", event.getReceivedAtUtc());
        before.put("providerOccurredAt", event.getProviderOccurredAt());
        before.put("amount", event.getAmount());
        before.put("transferType", event.getTransferType());
        before.put("status", event.getStatus());
        if (dismissed) {
            before.put("reviewer", event.getReviewedBy());
            before.put("reviewedAt", event.getReviewedAtUtc());
            before.put("reviewNote", event.getReviewNote());
            event.setReviewedAtUtc(null);
            event.setReviewedBy(null);
            event.setReviewNote(null);
        }
        reservationAuditService.recordSystem(null, "PAYMENT_PROVIDER_EVENT", event.getId(),
                ReservationAuditAction.PROVIDER_EVENT_REVIEW_REQUIRED,
                "Đã nhận lại chứng từ SePay hợp lệ trên cùng giao dịch.", before,
                Map.of("payloadHash", original.getPayloadHash(), "providerEventId", original.getProviderEventId(),
                        "amount", original.getAmount(), "occurredAtUtc", original.getProviderOccurredAtUtc()),
                null, null, "sepay-supplement:" + event.getId());
        event.setProviderEventId(original.getProviderEventId());
        event.setProviderTxnId(original.getProviderTxnId());
        event.setDedupKey(original.getDedupKey());
        event.setProviderReference(original.getProviderReference());
        event.setBankReferenceCode(original.getBankReferenceCode());
        event.setAmount(original.getAmount());
        event.setTransferType(original.getTransferType());
        event.setReceivedAtUtc(original.getReceivedAtUtc());
        event.setProviderOccurredAt(original.getProviderOccurredAt());
        event.setProviderOccurredAtUtc(original.getProviderOccurredAtUtc());
        event.setPayloadHash(original.getPayloadHash());
        event.setLastError(null);
        acceptOriginalFields(event, original);
        if (mixed) event.getDisputedRefundCodes().addAll(original.getDisputedRefundCodes());
        if (occupied && CONFLICT.equals(original.getLastError())) {
            event.getDisputedRefundCodes().addAll(original.getDisputedRefundCodes());
            event.setLastError(CONFLICT);
        }
        if (priorDismissal || occupied) {
            markEvent(event, PaymentProviderEventStatus.REVIEW_REQUIRED,
                    occupied ? "Trùng thông tin với chứng từ khác. Đối chiếu từng ID SePay trước khi xử lý."
                            : "Có chứng từ mới sau lần bỏ qua. Kiểm tra lại trước khi thu hoặc chi tiếp.", null);
            return "review_reopened";
        }
        if (mixed) return reviewMixedDebit(event);
        if ("out".equalsIgnoreCase(event.getTransferType())) {
            event.setStatus(PaymentProviderEventStatus.PROCESSING);
            String outcome = applyOutgoingToRefund(event, debitMemo(event), event.getAmount());
            if (directionless != null && event.getStatus() == PaymentProviderEventStatus.PROCESSED) {
                locked.stream().filter(n -> directionless.equals(n.getProviderReference()))
                        .findFirst().ifPresent(n -> retireLockedNotice(n, event));
            }
            return outcome;
        }
        // Preserve the original staff match workflow. A repaired event alone does
        // not identify a booking, authorize a refund or change an expired stay.
        markEvent(event, PaymentProviderEventStatus.REVIEW_REQUIRED,
                "Đã có chứng từ SePay hợp lệ. Kiểm tra giao dịch trước khi ghép.", null);
        return "payment_review_required";
    }

    // Under the candidate locks, distinguish the very same mixed debit from a
    // growing set of holds. This can book a movement, never settle a refund.
    private boolean matchingMixedDebit(PaymentProviderEvent held, PaymentProviderEvent original) {
        if (original.getMixedRefundHash() == null) return false;
        boolean firstCodes = held.getMixedRefundHash() == null && held.getDisputedRefundCodes().isEmpty()
                && !hasText(held.getRefundAttempt()) && eventIdentity.samePendingDebit(held, original);
        boolean samePairs = original.getMixedRefundHash().equals(held.getMixedRefundHash())
                && held.getDisputedRefundCodes().equals(original.getDisputedRefundCodes());
        return (firstCodes || samePairs)
                && held.getStatus() == PaymentProviderEventStatus.REVIEW_REQUIRED && INVALID_WEBHOOK.equals(held.getLastError())
                && hasText(held.getCompactPayloadHash()) && "out".equalsIgnoreCase(original.getTransferType())
                && ("out".equalsIgnoreCase(held.getTransferType()) || !hasText(held.getTransferType()))
                && !hasText(held.getPaymentCode()) && !hasText(original.getPaymentCode())
                && original.getDisputedRefundCodes().size() > 1
                && (!hasText(held.getProviderOccurredAt()) || (held.getProviderOccurredAtUtc() != null
                    && held.getReceivedAtUtc() != null && !held.getProviderOccurredAtUtc().isAfter(held.getReceivedAtUtc())))
                && eventIdentity.canSupplement(held, original)
                && financialJournalService.observedMovement(held) == null;
    }

    // All deliveries, including incomplete ones and replays of completed receipts,
    // use the same comparison. Only a named RF can create a hold.
    private boolean disputedDelivery(PaymentProviderEvent held, PaymentProviderEvent fresh) {
        if (fresh == null || !hasText(fresh.getCompactPayloadHash())
                || !fresh.getMerchantAccountId().equals(held.getMerchantAccountId())) return false;
        // An ID-less notice can collide on the same bank key at ingest. That
        // key includes account, direction, amount and time, not just a memo.
        boolean sameBankKey = (!hasText(fresh.getProviderTxnId())
                || ((held.getMixedRefundHash() != null || CONFLICT.equals(held.getLastError()))
                    && !hasText(held.getProviderTxnId())))
                && hasText(fresh.getProviderReference())
                && fresh.getProviderReference().equals(held.getProviderReference());
        if (!sameBankKey && !fresh.getProviderEventId().equals(held.getProviderEventId())) return false;
        if (SUPERSEDED_PARTIAL.equals(held.getLastError()) && eventIdentity.samePayload(held, fresh)) return false;
        // A conflict may have been recorded before either notice named an RF.
        if (CONFLICT.equals(held.getLastError()) && debitCode(fresh)) return true;
        if (conflictingBankFacts(held, fresh)) return true;
        if (held.getMixedRefundHash() != null && debitCode(fresh)) return true;
        // A new mixed memo already owns its holds, but still needs its first
        // claim to record the one real, unallocated bank movement.
        if (!fresh.getDisputedRefundCodes().isEmpty())
            return !unfinished(held) || !eventIdentity.samePayload(held, fresh);
        if (eventIdentity.samePayload(held, fresh)) return false;
        boolean priorDebit = debitCode(held);
        boolean nextDebit = debitCode(fresh);
        if (priorDebit && nextDebit) {
            return !held.getPaymentCode().equals(fresh.getPaymentCode())
                    || (hasText(held.getRefundAttempt()) && hasText(fresh.getRefundAttempt())
                        && !held.getRefundAttempt().equals(fresh.getRefundAttempt()));
        }
        if (priorDebit && "in".equalsIgnoreCase(fresh.getTransferType()))
            return hasText(held.getTransferType()) || !eventIdentity.canSupplement(held, fresh);
        if (!nextDebit) return false;
        if ("in".equalsIgnoreCase(held.getTransferType())) return true;
        if (missingLegacyCode(held) && !hasText(held.getCompactPayloadHash())) return false;
        return !eventIdentity.canSupplement(held, fresh);
    }

    private boolean conflictingBankFacts(PaymentProviderEvent held, PaymentProviderEvent fresh) {
        return (debitCode(held) || held.getMixedRefundHash() != null
                || (INVALID_WEBHOOK.equals(held.getLastError()) && eventIdentity.samePendingDebit(held, fresh)))
                && hasText(held.getCompactPayloadHash()) && !eventIdentity.samePayload(held, fresh)
                && eventIdentity.contradictoryFacts(held, fresh);
    }

    private boolean debitCode(PaymentProviderEvent event) {
        return !"in".equalsIgnoreCase(event.getTransferType())
                && REFUND_CODE.matcher(value(event.getPaymentCode())).matches();
    }

    private boolean registerDispute(PaymentProviderEvent event, PaymentProviderEvent fresh) {
        if (!disputedDelivery(event, fresh)) return false;
        var codes = new java.util.TreeSet<>(fresh.getDisputedRefundCodes());
        if (debitCode(event)) codes.add(event.getPaymentCode());
        if (debitCode(fresh)) codes.add(fresh.getPaymentCode());
        // A changed TK on the same RF set must keep this receipt quarantined
        // even if the sender later repeats the original version.
        boolean changedMixedEvidence = INVALID_WEBHOOK.equals(event.getLastError()) && event.getMixedRefundHash() != null
                && ((fresh.getMixedRefundHash() != null && !event.getMixedRefundHash().equals(fresh.getMixedRefundHash()))
                    || debitCode(fresh) || (eventIdentity.verified(fresh) && !eventIdentity.canSupplement(event, fresh)));
        boolean bankConflict = INVALID_WEBHOOK.equals(event.getLastError()) && conflictingBankFacts(event, fresh);
        return recordDispute(event, fresh, codes, changedMixedEvidence || bankConflict);
    }

    private boolean recordDispute(PaymentProviderEvent event, PaymentProviderEvent fresh,
                                  java.util.Set<String> codes, boolean withhold) {
        if (!event.getDisputedRefundCodes().addAll(codes) && !withhold) return true;
        // The event row is locked. Extend the hold set atomically without moving
        // a completed payment back to REVIEW_REQUIRED or clearing its allocation.
        if (unfinished(event) || INVALID_WEBHOOK.equals(event.getLastError()) || eventIdentity.dismissedIncomplete(event)) {
            boolean observed = !withhold && eventIdentity.verified(event) && eventIdentity.consistentStoredReceipt(
                    event, configuredMerchantAccountNumber());
            event.setLastError(observed ? null : CONFLICT);
            markEvent(event, PaymentProviderEventStatus.REVIEW_REQUIRED,
                    "Các bản tin của giao dịch SePay mâu thuẫn. Đối chiếu chứng từ gốc trước khi chi tiếp.",
                    event.getPaymentTransaction());
        }
        reservationAuditService.recordSystem(null, "PAYMENT_PROVIDER_EVENT", event.getId(),
                ReservationAuditAction.PROVIDER_EVENT_REVIEW_REQUIRED,
                "Tạm dừng các phiếu hoàn có chứng từ mâu thuẫn.",
                Map.of("payloadHash", event.getPayloadHash()),
                Map.of("payloadHash", fresh.getPayloadHash(), "refundCodes", codes),
                null, null, "sepay-conflict:" + event.getId() + ":" + fresh.getCompactPayloadHash());
        return true;
    }

    private boolean isSupportingNotice(PaymentProviderEvent notice, PaymentProviderEvent identified,
                                       PaymentProviderEvent original) {
        return original.getProviderEventId().equals(identified.getProviderEventId())
                && ((notice.getDisputedRefundCodes().isEmpty() && identified.getDisputedRefundCodes().isEmpty())
                    || (matchingMixedDebit(notice, original) && matchingMixedDebit(identified, original)))
                && hasText(identified.getProviderTxnId())
                && !hasText(notice.getProviderTxnId()) && notice.getProviderEventId().startsWith("missing-")
                && hasText(notice.getCompactPayloadHash())
                && ((notice.getStatus() == PaymentProviderEventStatus.REVIEW_REQUIRED
                        && INVALID_WEBHOOK.equals(notice.getLastError())) || eventIdentity.dismissedIncomplete(notice))
                && eventIdentity.canSupplement(notice, original)
                && financialJournalService.observedMovement(notice) == null
                && financialJournalService.observedMovement(identified) == null;
    }

    private void retireSupportingNotice(PaymentProviderEvent notice, PaymentProviderEvent identified) {
        reservationAuditService.recordSystem(null, "PAYMENT_PROVIDER_EVENT", notice.getId(),
                ReservationAuditAction.PROVIDER_EVENT_IGNORED,
                "Thông báo thiếu ID đã được xác minh cùng chứng từ SePay đầy đủ.",
                Map.of("payloadHash", notice.getPayloadHash(), "providerReference", notice.getProviderReference(),
                        "status", notice.getStatus()),
                Map.of("canonicalEventId", identified.getId(), "providerEventId", identified.getProviderEventId()),
                null, null, "sepay-superseded:" + notice.getId());
        // Retain the original hash, bank reference, review history and dedup key for
        // replays. Release the unique reference first, in the same transaction.
        // Both partials independently matched the same original. Keep exactly
        // one set of holds on the canonical event, or both would stay in review.
        if (!notice.getDisputedRefundCodes().isEmpty()
                && identified.getDisputedRefundCodes().equals(notice.getDisputedRefundCodes())) {
            notice.getDisputedRefundCodes().clear();
        }
        notice.setProviderReference(null);
        notice.setLastError(SUPERSEDED_PARTIAL);
        markEvent(notice, PaymentProviderEventStatus.IGNORED,
                "Thông báo bổ sung cho giao dịch SePay " + identified.getProviderEventId(), null);
        providerEventRepository.flush();
    }

    private boolean directionlessNotice(PaymentProviderEvent event) {
        return event.getStatus() == PaymentProviderEventStatus.REVIEW_REQUIRED
                && INVALID_WEBHOOK.equals(event.getLastError()) && !hasText(event.getProviderTxnId())
                && !hasText(event.getTransferType()) && debitCode(event)
                && hasText(event.getProviderReference()) && hasText(event.getBankReferenceCode());
    }

    // Either side can be delivered again after the refund settled. Lock in ID order
    // and close only a corroborating, unposted notice. Never edit the paid receipt.
    private boolean retireIfSettled(PaymentProviderEvent notice, PaymentProviderEvent settled) {
        if (settled.getStatus() != PaymentProviderEventStatus.PROCESSED || !directionlessNotice(notice)
                || !eventIdentity.canSupplement(notice, settled)) return false;
        entityManager.clear();
        var candidates = providerEventRepository.lockCorrectionCandidates(PaymentProvider.SEPAY,
                notice.getId(), settled.getProviderEventId(), settled.getProviderReference(), null);
        var pending = candidates.stream().filter(e -> e.getId().equals(notice.getId())).findFirst().orElse(null);
        var full = candidates.stream().filter(e -> e.getId().equals(settled.getId())).findFirst().orElse(null);
        return retireLockedNotice(pending, full);
    }

    private boolean retireLockedNotice(PaymentProviderEvent pending, PaymentProviderEvent full) {
        if (pending == null || full == null || !directionlessNotice(pending)
                || full.getStatus() != PaymentProviderEventStatus.PROCESSED
                || !pending.getDisputedRefundCodes().isEmpty() || !full.getDisputedRefundCodes().isEmpty()
                || !eventIdentity.canSupplement(pending, full)
                || financialJournalService.observedMovement(pending) != null
                || refundRepository.findRefundIdByCompletionEventAndStatus(full.getId(), RefundStatus.SUCCEEDED).isEmpty())
            return false;
        retireSupportingNotice(pending, full);
        return true;
    }

    private String finishLinkedRefund(PaymentProviderEvent snapshot, PaymentProviderEvent original) {
        if (snapshot.getStatus() == PaymentProviderEventStatus.PROCESSED && debitCode(snapshot)
                && hasText(snapshot.getBankReferenceCode()) && eventIdentity.samePayload(snapshot, original)
                && eventIdentity.verified(original)) {
            var notice = scopedCounterpart(snapshot, null);
            if (notice.isPresent() && retireIfSettled(notice.get(), snapshot)) return "already_processed";
        }
        if (!"out".equalsIgnoreCase(snapshot.getTransferType())
                || refundRepository.findRefundIdByCompletionEventAndStatus(snapshot.getId(), RefundStatus.PROCESSING).isEmpty())
            return "already_processed";
        var event = reloadProcessingEvent(snapshot);
        if (event.getStatus() != PaymentProviderEventStatus.PROCESSED
                && !PENDING_COMPLETION.equals(event.getLastError())) return "already_processed";
        var pending = refundRepository.findRefundIdByCompletionEventAndStatus(event.getId(), RefundStatus.PROCESSING);
        if (pending.isEmpty()) return "already_processed";
        if (eventIdentity.consistentDebit(event, original)
                && paymentRefundService.recordSePayOutgoing(pending.get(), event, event.getAmount()) != null) {
            if (PENDING_COMPLETION.equals(event.getLastError())) {
                event.setLastError(null);
                markEvent(event, PaymentProviderEventStatus.PROCESSED, "Đã xác minh và hoàn tất khoản hoàn liên kết.", null);
            }
            return "already_processed";
        }
        if (!PENDING_COMPLETION.equals(event.getLastError()))
            return quarantine(event, PENDING_COMPLETION,
                    "Phiếu hoàn liên kết đang chờ chứng từ gốc khớp. Không chuyển tiền lần nữa.");
        return "review_already_queued";
    }

    private String existingEventOutcome(PaymentProviderEvent event, PaymentProviderEvent original, String content) {
        if (event == null) return null;
        if (original != null && original.getMixedRefundHash() != null && INVALID_WEBHOOK.equals(event.getLastError())
                && event.getStatus() == PaymentProviderEventStatus.REVIEW_REQUIRED) {
            return resumeReview(event, original, content);
        }
        if (disputedDelivery(event, original)) {
            event = reloadProcessingEvent(event);
            if (registerDispute(event, original)) return "review_already_queued";
        }
        if (event.getStatus() == PaymentProviderEventStatus.REVIEW_REQUIRED) {
            if (PENDING_COMPLETION.equals(event.getLastError())) return finishLinkedRefund(event, original);
            if (INVALID_WEBHOOK.equals(event.getLastError()) || NEEDS_ORIGINAL.equals(event.getLastError()))
                return resumeReview(event, original, content);
            return "review_already_queued";
        }
        if (event.getStatus() == PaymentProviderEventStatus.PROCESSED) {
            return finishLinkedRefund(event, original);
        }
        if (event.getStatus() == PaymentProviderEventStatus.IGNORED) {
            if (eventIdentity.dismissedIncomplete(event)) return resumeReview(event, original, content);
            return "already_processed";
        }
        boolean busy = event.getStatus() == PaymentProviderEventStatus.PROCESSING;
        if (busy || (event.getStatus() == PaymentProviderEventStatus.FAILED_RETRYABLE
                && event.getNextRetryAtUtc() != null && event.getNextRetryAtUtc().isAfter(Instant.now()))) {
            // Validate an interrupted legacy receipt without stealing the other worker's lease.
            if (event.getVerifiedReceiptHash() == null && !missingLegacyCode(event)
                    && original != null && eventIdentity.verified(original) && eventIdentity.samePayload(event, original)) {
                var locked = reloadProcessingEvent(event);
                if (unfinished(locked) && locked.getVerifiedReceiptHash() == null
                        && eventIdentity.consistentReplay(locked, original)) {
                    acceptOriginalFields(locked, original);
                    providerEventRepository.save(locked);
                } else if (NEEDS_ORIGINAL.equals(locked.getLastError())) {
                    return resumeReview(locked, original, content);
                }
            }
            return busy ? "processing_in_progress" : "retry_scheduled";
        }
        return null;
    }

    private PaymentProviderEvent findExistingEvent(
            String dedupKey,
            String eventId,
            String providerReference,
            String direction) {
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
            if (byReference != null && (!providerReference.startsWith("SEPAY-FP-")
                    || value(direction).equalsIgnoreCase(byReference.getTransferType()))) return byReference;
            String legacy = SePayEventIdentity.legacyOutboundReference(providerReference);
            if (legacy != null) {
                return providerEventRepository.findByProviderAndProviderReference(
                        PaymentProvider.SEPAY, legacy)
                        .filter(e -> "out".equalsIgnoreCase(e.getTransferType())).orElse(null);
            }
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
            if (!withheld(event.getLastError())) {
                financialJournalService.postUnmatchedProviderMovement(event);
            }
            recordReview(event, transaction);
        }
    }

    private void recordReview(PaymentProviderEvent event, PaymentTransaction transaction) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("providerEventId", event.getProviderEventId());
        detail.put("transferType", event.getTransferType());
        detail.put("amount", event.getAmount());
        detail.put("reason", event.getMessage());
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

    // Persist only an unambiguous intent. Recovery must not select the first
    // code from a memo that named several orders, even after losing the body.
    private String resolvePaymentCode(String extractedCode, String content) {
        String code = normalizeCode(extractedCode);
        if (!hasText(code) || !PAYMENT_CODE.matcher(code).matches()) code = null;
        String memo = value(content).toUpperCase(Locale.ROOT);
        Matcher matcher = MEMO_PAYMENT_TOKEN.matcher(memo);
        // Only an explicit, complete code in the format we issue may disambiguate an
        // adjacent FT trace. A longer known reference or a second LP still needs review.
        boolean explicit = code != null && code.equalsIgnoreCase(extractedCode.trim())
                && GENERATED_PAYMENT_CODE.matcher(code).matches();
        while (matcher.find()) {
            if (code != null && !code.equals(matcher.group())) {
                String token = matcher.group();
                if (explicit && token.startsWith(code)
                        && BANK_TRACE_SUFFIX.matcher(token.substring(code.length())).matches()
                        && (matcher.end() == memo.length() || !Character.isLetterOrDigit(memo.charAt(matcher.end())))
                        && transactionRepository.findByTxnRef(token).isEmpty()) continue;
                return null;
            }
            if (matcher.group().length() > 40) return null;
            code = matcher.group();
        }
        return code;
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
        if (payload == null || payload.getId() == null || payload.getId().signum() != 0) {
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
