package com.hotel.backend.service;

import com.hotel.backend.repository.PaymentProviderEventRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hotel.backend.config.SePayConfig;
import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.PaymentProviderEventStatus;
import com.hotel.backend.constant.PaymentStatus;
import com.hotel.backend.constant.HoldStatus;
import com.hotel.backend.constant.MediaAssetStatus;
import com.hotel.backend.constant.RefundChannel;
import com.hotel.backend.constant.RefundCompletionMethod;
import com.hotel.backend.constant.RefundRecipientStatus;
import com.hotel.backend.constant.ReservationAuditAction;
import com.hotel.backend.constant.ReservationCancellationReasonCode;
import com.hotel.backend.constant.RefundStatus;
import com.hotel.backend.constant.RefundSourceType;
import com.hotel.backend.constant.ReservationStatus;
import com.hotel.backend.constant.UploadFolder;
import com.hotel.backend.dto.request.ReviewBankDebitRequest;
import static com.hotel.backend.dto.request.ReviewBankDebitRequest.Finding.*;
import com.hotel.backend.dto.request.CashDeskRequest;
import com.hotel.backend.constant.UserType;
import com.hotel.backend.dto.request.BankRefundConfirmationRequest;
import com.hotel.backend.dto.request.ManualRefundCompleteRequest;
import com.hotel.backend.dto.request.ManualRefundFallbackOpenRequest;
import com.hotel.backend.dto.request.RefundQrReturnRequest;
import com.hotel.backend.dto.request.CashReviewRequest;
import com.hotel.backend.dto.request.CashRefundCompleteRequest;
import com.hotel.backend.dto.request.CancelRefundRequest;
import com.hotel.backend.dto.request.RefundRequest;
import com.hotel.backend.dto.response.ManualRefundDetailsResponse;
import com.hotel.backend.dto.response.PaymentRefundResponse;
import com.hotel.backend.dto.response.ReservationResponse;
import com.hotel.backend.entity.PaymentRefund;
import com.hotel.backend.entity.MediaAsset;
import com.hotel.backend.entity.PaymentProviderEvent;
import com.hotel.backend.entity.PaymentTransaction;
import com.hotel.backend.entity.RefundRecipient;
import com.hotel.backend.entity.Reservation;
import com.hotel.backend.entity.User;
import com.hotel.backend.event.CheckoutReconciliationChangedEvent;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.repository.PaymentRefundRepository;
import com.hotel.backend.repository.PaymentTransactionRepository;
import com.hotel.backend.repository.RefundRecipientRepository;
import com.hotel.backend.repository.ReservationRepository;
import com.hotel.backend.repository.RoomHoldRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.LocalDateTime;
import java.time.Instant;
import java.time.ZoneId;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentRefundService {

    private static final ZoneId HOTEL_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final String CANCELLATION_SOURCE_PREFIX = "reservation-cancellation:";

    /**
     * Tóm tắt ledger hoàn tiền công khai cho một payment. Không suy
     * diễn kết quả hoàn từ PaymentStatus vì một payment có thể chỉ
     * được hoàn một phần hoặc còn một khoản đang chờ xử lý.
     */
    public record PaymentRefundSummary(
            long completedAmount,
            long outstandingAmount,
            RefundChannel latestChannel,
            RefundStatus latestStatus) {

        public static PaymentRefundSummary empty() {
            return new PaymentRefundSummary(0L, 0L, null, null);
        }
    }

    // FAILED vẫn giữ hạn mức: thao tác tiếp theo phải retry cùng bản ghi hoàn tiền,
    // không được tạo một khoản hoàn mới cho cùng số tiền.
    private static final EnumSet<RefundStatus> RESERVED_STATUSES =
            EnumSet.of(RefundStatus.AWAITING_CUSTOMER_INFO,
                    RefundStatus.READY_FOR_MANUAL_TRANSFER,
                    RefundStatus.REQUESTED, RefundStatus.PROCESSING,
                    RefundStatus.SUCCEEDED, RefundStatus.FAILED,
                    RefundStatus.MANUAL_REVIEW);
    // Tiền đã được dành cho một refund không được tiếp tục dùng
    // để xác nhận cọc, tính số còn phải thu hoặc checkout, kể cả
    // khi Staff/nhà cung cấp chưa hoàn tất chuyển tiền.
    private static final EnumSet<RefundStatus> NET_DEDUCTED_STATUSES =
            EnumSet.copyOf(RESERVED_STATUSES);
    private static final List<RefundSourceType> REQUIRED_OBLIGATION_SOURCES = List.of(
            RefundSourceType.UNACCEPTED_PAYMENT,
            RefundSourceType.ADDITIONAL_TRANSFER,
            RefundSourceType.CHECKOUT_OVERPAYMENT);

    private final PaymentRefundRepository refundRepository;
    private final BookingNoticeResends noticeResends;
    private final CancellationDebitReview debitReview;
    private final PaymentProviderEventRepository bankEvents;
    private final SePayEventIdentity eventIdentity;

    private boolean requiresBankReconciliation(PaymentRefund refund) {
        return refund.isPayoutReconciliationRequired()
                || ((refund.isAwaitingBankConfirmation() || (refund.cancellationAllocation() &&
                    refund.getStatus()==RefundStatus.FAILED && !refund.requiresCashClaim())) && hasOutgoingEvidence(refund));
    }

    boolean hasOutgoingEvidence(PaymentRefund refund) {
        // Replay can add RF between READ COMMITTED queries. Check the old
        // (unidentified) form first so the transition cannot hide both.
        return bankEvents.legacyPayoutHold(refund) || bankEvents.blocksPayout(refund);
    }

    private boolean disputedReceipt(PaymentRefund refund, PaymentProviderEvent allocating) {
        if (bankEvents.hasDisputedRefund(refund.getRefundCode())) return true;
        // Cancellation payouts already use the debit-decision ledger, including confirmed returns.
        if (refund.cancellationAllocation()) return false;
        String own = allocating == null ? "" : allocating.getId();
        // Opening or completing a manual payout never supplies an independent bank receipt.
        return bankEvents.unallocatedDebits(refund.getRefundCode(), own).stream()
                .anyMatch(prior -> !eventIdentity.independentDebit(prior, allocating));
    }

    private void requireUndisputedReceipt(PaymentRefund refund) {
        if (disputedReceipt(refund, refund.getCompletionProviderEvent())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chứng từ SePay mâu thuẫn. Cần kiểm tra giao dịch gốc trước khi xác nhận hoàn tiền.");
        }
    }
    private final RefundRecipientRepository recipientRepository;
    private final PaymentTransactionRepository transactionRepository;
    private final ReservationRepository reservationRepository;
    private final RoomHoldRepository roomHoldRepository;
    private final SePayConfig sePayConfig;
    private final ApplicationEventPublisher eventPublisher;
    private final RefundDataCipher refundDataCipher;
    private final ReservationAuditService reservationAuditService;
    private final MediaAssetService mediaAssetService;
    private final ReservationRefundSummaryEnricher refundSummaryEnricher;
    private final RefundLedgerCalculator ledgerCalculator;
    private final CashierShiftService cashierShiftService;
    private final RefundRecipientService recipients;
    private final FinancialJournalService financialJournalService;
    private final org.springframework.beans.factory.ObjectProvider<CheckoutProjectionPort> checkoutProjection;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.hotel.backend.service.StaySettlementService settlements;

    @Value("${app.refund.cancellation-policy-code:CURRENT_CANCELLATION_POLICY}")
    private String cancellationPolicyCode;

    @Value("${app.refund.cancellation-policy-version:2026-07-19}")
    private String cancellationPolicyVersion;

    @Transactional
    public PaymentRefundResponse requestTransactionRefund(RefundRequest request, String requestedBy) {
        PaymentTransaction snapshot = transactionRepository.findById(request.getTransactionId())
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                        "Không tìm thấy giao dịch: " + request.getTransactionId()));
        reservationRepository.findByIdForUpdate(snapshot.getReservation().getId())
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        PaymentTransaction payment = transactionRepository.findByIdForUpdate(request.getTransactionId())
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                        "Không tìm thấy giao dịch: " + request.getTransactionId()));
        if (payment.getReservation().getStatus() != ReservationStatus.CANCELLED) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Endpoint hoàn theo giao dịch chỉ dùng cho reservation đã hủy");
        }
        List<PaymentRefund> created = allocate(List.of(payment), request.getAmount(),
                normalizeRefundChannel(request.getRefundChannel()), request.getReason(), requestedBy,
                RefundSourceType.ACCEPTED_ALLOCATION, null, null);
        if (created.size() != 1) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Không thể tạo yêu cầu hoàn cho giao dịch");
        }
        return PaymentRefundResponse.from(created.get(0));
    }

    /**
     * Tạo hoàn toàn bộ cho khoản tiền online đã vào tài khoản/capture nhưng callback đến sau khi
     * reservation không còn được phép nhận thanh toán. Gọi ngay trong transaction
     * callback để trạng thái nhận tiền và yêu cầu hoàn luôn commit cùng nhau.
     */
    @Transactional
    public PaymentRefundResponse requestLateCapturedPaymentRefund(
            PaymentTransaction payment,
            String requestedBy) {
        if (payment == null || payment.getId() == null
                || payment.getProvider() != PaymentProvider.SEPAY
                || payment.getAmount() == null || payment.getAmount() <= 0L) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Giao dịch online đến trễ không đủ dữ liệu để tạo yêu cầu hoàn");
        }
        long amount = payment.getReceivedAmount() != null
                ? payment.getReceivedAmount() : payment.getAmount();
        return requestCapturedPaymentRefund(
                payment,
                amount,
                RefundSourceType.UNACCEPTED_PAYMENT,
                "unaccepted:" + payment.getId(),
                null,
                "Hoàn toàn bộ giao dịch online đến sau khi reservation hết hiệu lực "
                        + payment.getTxnRef(),
                requestedBy);
    }

    /** Creates an idempotent refund tied to one captured payment/event source. */
    @Transactional
    public PaymentRefundResponse requestCapturedPaymentRefund(
            PaymentTransaction payment,
            long amount,
            RefundSourceType sourceType,
            String sourceKey,
            PaymentProviderEvent providerEvent,
            String reason,
            String requestedBy) {
        if (payment == null || payment.getId() == null || amount <= 0L) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Nguồn tiền hoàn không hợp lệ");
        }
        if (payment.getReservation() != null) {
            reservationRepository.findByIdForUpdate(payment.getReservation().getId())
                    .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        }
        if (hasText(sourceKey)) {
            PaymentRefund existing = refundRepository.findBySourceKey(sourceKey).orElse(null);
            if (existing != null) return PaymentRefundResponse.from(existing);
        }
        List<PaymentRefund> created = allocate(
                List.of(payment), amount, RefundChannel.MANUAL_BANK_TRANSFER,
                reason, requestedBy, sourceType, sourceKey, providerEvent);
        if (created.size() != 1) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Không thể tạo yêu cầu hoàn cho giao dịch");
        }
        PaymentRefund refund = created.get(0);
        if (payment.getReservation() != null && payment.getReservation().getStatus() == ReservationStatus.CANCELLED) {
            eventPublisher.publishEvent(new com.hotel.backend.event.CapturedRefundOnClosedBooking(
                    payment.getReservation().getId(), refund.getId()));
        }
        return PaymentRefundResponse.from(refund);
    }

    /**
     * Creates a refund obligation directly from an unmatched provider event.
     * No synthetic reservation or payment transaction is introduced.
     */
    @Transactional
    public PaymentRefundResponse requestUnmatchedEventRefund(
            PaymentProviderEvent providerEvent,
            RefundChannel channel,
            String reason,
            String requestedBy) {
        if (providerEvent == null || providerEvent.getId() == null
                || providerEvent.getProvider() != PaymentProvider.SEPAY
                || providerEvent.getAmount() == null || providerEvent.getAmount() <= 0L) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Sự kiện SePay không đủ dữ liệu để tạo hoàn tiền");
        }
        if (!List.of(RefundChannel.MANUAL_BANK_TRANSFER, RefundChannel.CASH_AT_COUNTER)
                .contains(channel)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Unmatched transfer chỉ hoàn bằng chuyển khoản thủ công hoặc tiền mặt");
        }

        String sourceKey = "unmatched:" + providerEvent.getId();
        PaymentRefund existing = refundRepository.findBySourceKey(sourceKey).orElse(null);
        if (existing != null) return PaymentRefundResponse.from(existing);

        RefundStatus status = channel == RefundChannel.CASH_AT_COUNTER
                ? RefundStatus.REQUESTED
                : RefundStatus.AWAITING_CUSTOMER_INFO;
        PaymentRefund refund = refundRepository.save(PaymentRefund.builder()
                .paymentTransaction(null)
                .reservation(null)
                .providerEvent(providerEvent)
                .sourceType(RefundSourceType.UNMATCHED_TRANSFER)
                .sourceKey(sourceKey)
                .provider(PaymentProvider.SEPAY)
                .channel(channel)
                .status(status)
                .amount(providerEvent.getAmount())
                .requestedAmount(providerEvent.getAmount())
                .requestId(newRequestId())
                .refundCode(newRefundCode())
                .reason(reason)
                .message(channel == RefundChannel.CASH_AT_COUNTER
                        ? "Chờ Staff/Admin hoàn tiền mặt cho unmatched transfer"
                        : "Chờ nhập tài khoản nhận hoàn cho unmatched transfer")
                .requestedBy(hasText(requestedBy) ? requestedBy : "hotel_system")
                .requestedAt(LocalDateTime.now(HOTEL_ZONE))
                .requestedAtUtc(Instant.now())
                .build());
        return PaymentRefundResponse.from(refund);
    }

    /** Phân bổ khoản hoàn vào ledger thu gốc nhưng dùng kênh chi do Staff/Admin chọn. */
    @Transactional
    public List<PaymentRefundResponse> requestReservationRefund(
            Long reservationId,
            long amount,
            String reason,
            String requestedBy) {
        return requestReservationRefund(reservationId, amount,
                RefundChannel.MANUAL_BANK_TRANSFER, reason, requestedBy);
    }

    @Transactional
    public List<PaymentRefundResponse> requestReservationRefund(
            Long reservationId,
            long amount,
            RefundChannel refundChannel,
            String reason,
            String requestedBy) {
        if (amount <= 0L) return List.of();
        reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        List<PaymentTransaction> payments = transactionRepository.findByReservationId(reservationId).stream()
                .sorted(Comparator.comparing(PaymentTransaction::getCreatedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        return allocate(payments, amount, normalizeRefundChannel(refundChannel), reason, requestedBy,
                RefundSourceType.ACCEPTED_ALLOCATION, null, null).stream()
                .map(PaymentRefundResponse::from)
                .toList();
    }

    /**
     * Creates the refund obligation that gates a reservation cancellation.
     * The source key is deterministic per reservation/payment so retries cannot
     * silently create a second cancellation obligation.
     */
    @Transactional
    public List<PaymentRefundResponse> requestCancellationRefund(
            Long reservationId,
            long amount,
            RefundChannel refundChannel,
            String reason,
            String requestedBy) {
        return requestCancellationRefund(
                reservationId,
                amount,
                refundChannel,
                reason,
                requestedBy,
                amount,
                0L,
                "NO_PENALTY",
                null);
    }

    /**
     * Creates a cancellation refund with an immutable policy snapshot. The
     * caller provides only the already validated penalty decision; allocation
     * still happens against canonical captured-payment ledger rows.
     */
    @Transactional
    public List<PaymentRefundResponse> requestCancellationRefund(
            Long reservationId,
            long amount,
            RefundChannel refundChannel,
            String reason,
            String requestedBy,
            long originalAmount,
            long penaltyAmount,
            String policyApplied,
            String policyNote) {
        return requestCancellationRefund(reservationId, amount, refundChannel, reason, requestedBy,
                originalAmount, penaltyAmount, policyApplied, policyNote, null);
    }

    @Transactional
    public List<PaymentRefundResponse> requestCancellationRefund(Long reservationId, long amount,
            RefundChannel refundChannel, String reason, String requestedBy, long originalAmount,
            long penaltyAmount, String policyApplied, String policyNote, Long cancellationId) {
        if (amount <= 0L) return List.of();
        if (originalAmount <= 0L || penaltyAmount < 0L
                || penaltyAmount > originalAmount
                || amount != originalAmount - penaltyAmount) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Snapshot phí hủy không khớp số tiền hoàn từ ledger");
        }
        reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        List<PaymentTransaction> payments = transactionRepository.findByReservationId(reservationId).stream()
                .sorted(Comparator.comparing(PaymentTransaction::getCreatedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        String source = cancellationSourcePrefix(reservationId) + (cancellationId == null ? "" : cancellationId + ":");
        List<PaymentRefund> created = allocate(
                payments, amount, normalizeRefundChannel(refundChannel), reason, requestedBy,
                RefundSourceType.ACCEPTED_ALLOCATION,
                source, null);
        created.forEach(refund -> refund.setCancellationId(cancellationId));
        created.forEach(refund -> refund.setRefundDetailJson(cancellationRefundDetail(
                cancellationSourcePrefix(reservationId),
                value(refund.getAmount()),
                originalAmount,
                penaltyAmount,
                amount,
                policyApplied,
                policyNote)));
        refundRepository.saveAll(created);
        return created.stream()
                .map(PaymentRefundResponse::from)
                .toList();
    }

    PaymentRefund requestStayRefund(PaymentTransaction payment, long amount, RefundChannel channel, String actor,
                                    String key, String reason) {
        return allocate(List.of(payment), amount, normalizeRefundChannel(channel), reason, actor,
                RefundSourceType.ACCEPTED_ALLOCATION, key, null).get(0);
    }

    private List<PaymentRefund> allocate(
            List<PaymentTransaction> payments,
            long amount,
            RefundChannel selectedChannel,
            String reason,
            String requestedBy) {
        return allocate(payments, amount, selectedChannel, reason, requestedBy,
                RefundSourceType.ACCEPTED_ALLOCATION, null, null);
    }

    private List<PaymentRefund> allocate(
            List<PaymentTransaction> payments,
            long amount,
            RefundChannel selectedChannel,
            String reason,
            String requestedBy,
            RefundSourceType sourceType,
            String sourceKey,
            PaymentProviderEvent providerEvent) {
        long remaining = amount;
        List<PaymentRefund> created = new ArrayList<>();

        // Only an unused, pre-submitted account can cover the booking's own
        // allocation. An excess/late transfer must supply its own recipient.
        RefundRecipient bookingRecipient = payments.stream()
                .map(PaymentTransaction::getReservation)
                .filter(java.util.Objects::nonNull)
                .map(reservation -> recipientRepository
                        .findFirstByReservationIdAndStatusInOrderByCreatedAtDesc(
                                reservation.getId(),
                                EnumSet.of(RefundRecipientStatus.SUBMITTED,
                                        RefundRecipientStatus.VERIFIED))
                        .orElse(null))
                .filter(java.util.Objects::nonNull)
                .filter(account -> account.getPaymentRefund() == null
                        && !refundRepository.existsByRecipientId(account.getId()))
                .findFirst()
                .orElse(null);

        for (PaymentTransaction payment : payments) {
            if (remaining <= 0L) break;
            if (!List.of(PaymentStatus.SUCCESS, PaymentStatus.REFUND_PENDING, PaymentStatus.REFUNDED)
                    .contains(payment.getStatus())) continue;
            long legacyGap = legacyCompletedGap(payment);
            if (legacyGap > 0L) {
                throw new AppException(ErrorCode.INVALID_REQUEST,
                        String.format("Giao dịch %s còn %,d VND hoàn cũ chưa có sổ đối soát; "
                                        + "đã chặn hoàn mới để tránh hoàn trùng",
                                payment.getTxnRef(), legacyGap));
            }

            RefundSourceType effectiveSourceType = sourceType != null
                    ? sourceType : RefundSourceType.LEGACY;
            long reserved = refundRepository.findByPaymentTransactionId(payment.getId()).stream()
                    .filter(refund -> RESERVED_STATUSES.contains(refund.getStatus()))
                    .filter(refund -> sameRefundPool(refund.getSourceType(), effectiveSourceType))
                    .mapToLong(refund -> value(refund.getAmount()))
                    .sum();
            long available = Math.max(0L,
                    refundableBase(payment, effectiveSourceType) - reserved);
            long refundAmount = Math.min(remaining, available);
            if (refundAmount <= 0L) continue;

            RefundChannel channel = selectedChannel;
            RefundRecipient currentRecipient = effectiveSourceType == RefundSourceType.ACCEPTED_ALLOCATION
                    && payment.getRoomFolioCollectionId() == null && payment.getStayTender() == null
                    && (sourceKey == null || !sourceKey.startsWith("stay-")) ? bookingRecipient : null;
            RefundStatus initialStatus = channel == RefundChannel.CASH_AT_COUNTER
                    ? RefundStatus.REQUESTED
                    : currentRecipient == null
                    ? RefundStatus.AWAITING_CUSTOMER_INFO
                    : RefundStatus.REQUESTED;

            PaymentRefund refund = PaymentRefund.builder()
                    .paymentTransaction(payment)
                    .reservation(payment.getReservation())
                    .providerEvent(providerEvent)
                    .provider(payment.getProvider())
                    .channel(channel)
                    .status(initialStatus)
                    .sourceType(effectiveSourceType)
                    .sourceKey(rowSourceKey(sourceKey, payment))
                    .recipient(channel == RefundChannel.MANUAL_BANK_TRANSFER
                            ? currentRecipient : null)
                    .amount(refundAmount)
                    .requestedAmount(refundAmount)
                    .refundCode(newRefundCode())
                    .requestId(newRequestId())
                    .reason(reason)
                    .message(channel == RefundChannel.CASH_AT_COUNTER
                            ? "Chờ Staff/Admin giao tiền mặt và xác nhận đã giao tiền"
                            : initialStatus == RefundStatus.AWAITING_CUSTOMER_INFO
                            ? "Chờ khách hàng cung cấp thông tin ngân hàng để hoàn bằng QR"
                            : "Đã có thông tin ngân hàng; chờ SePay xác nhận tự động giao dịch tiền ra")
                    .requestedBy(hasText(requestedBy) ? requestedBy : "hotel_system")
                    .requestedAt(LocalDateTime.now(HOTEL_ZONE))
                    .requestedAtUtc(Instant.now())
                    .manualFallbackAvailableAtUtc(
                            channel == RefundChannel.MANUAL_BANK_TRANSFER
                                    && currentRecipient != null
                                    ? newManualFallbackAvailableAt() : null)
                    .refundDetailJson(cancellationRefundDetail(sourceKey, refundAmount))
                    .build();
            refund = refundRepository.save(refund);
            created.add(refund);
            syncLegacyPaymentState(payment);
            remaining -= refundAmount;
        }

        if (remaining > 0L) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    String.format("Không đủ giao dịch hợp lệ để hoàn còn thiếu %,d VND", remaining));
        }
        return created;
    }

    private JsonNode cancellationRefundDetail(String sourceKey, long refundAmount) {
        return cancellationRefundDetail(
                sourceKey,
                refundAmount,
                refundAmount,
                0L,
                refundAmount,
                "NO_PENALTY",
                null);
    }

    private JsonNode cancellationRefundDetail(
            String sourceKey,
            long allocatedRefundAmount,
            long originalAmount,
            long penaltyAmount,
            long totalRefundAmount,
            String policyApplied,
            String policyNote) {
        if (!hasText(sourceKey) || !sourceKey.startsWith(CANCELLATION_SOURCE_PREFIX)) return null;
        ObjectNode detail = JsonNodeFactory.instance.objectNode();
        detail.put("currency", "VND");
        detail.put("originalAmount", originalAmount);
        BigDecimal penaltyPercent = originalAmount > 0L
                ? BigDecimal.valueOf(penaltyAmount)
                .multiply(BigDecimal.valueOf(100L))
                .divide(BigDecimal.valueOf(originalAmount), 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;
        detail.put("penaltyPercent", penaltyPercent);
        detail.put("penaltyAmount", penaltyAmount);
        detail.put("refundAmount", totalRefundAmount);
        detail.put("allocatedRefundAmount", allocatedRefundAmount);
        detail.put("policyApplied", hasText(policyApplied)
                ? policyApplied.trim() : "MANUAL_PENALTY");
        if (hasText(policyNote)) detail.put("policyNote", policyNote.trim());
        detail.put("policyCode", hasText(cancellationPolicyCode)
                ? cancellationPolicyCode : "CURRENT_CANCELLATION_POLICY");
        detail.put("policyVersion", hasText(cancellationPolicyVersion)
                ? cancellationPolicyVersion : "2026-07-19");
        return detail;
    }

    private long refundableBase(PaymentTransaction payment, RefundSourceType sourceType) {
        if (payment.getAcceptedAmount() == null) {
            return value(payment.getAmount());
        }
        if (List.of(
                RefundSourceType.UNACCEPTED_PAYMENT,
                RefundSourceType.ADDITIONAL_TRANSFER,
                RefundSourceType.CHECKOUT_OVERPAYMENT).contains(sourceType)) {
            return value(payment.getRefundRequiredAmount());
        }
        return value(payment.getAcceptedAmount());
    }

    private boolean sameRefundPool(RefundSourceType existing, RefundSourceType requested) {
        if (existing == null || existing == RefundSourceType.LEGACY) return true;
        if (requested == null) return true;
        if (List.of(
                RefundSourceType.UNACCEPTED_PAYMENT,
                RefundSourceType.ADDITIONAL_TRANSFER,
                RefundSourceType.CHECKOUT_OVERPAYMENT).contains(requested)) {
            return List.of(
                    RefundSourceType.UNACCEPTED_PAYMENT,
                    RefundSourceType.ADDITIONAL_TRANSFER,
                    RefundSourceType.CHECKOUT_OVERPAYMENT).contains(existing);
        }
        return !List.of(
                RefundSourceType.UNACCEPTED_PAYMENT,
                RefundSourceType.ADDITIONAL_TRANSFER,
                RefundSourceType.CHECKOUT_OVERPAYMENT).contains(existing);
    }

    private String newRefundCode() {
        return "RF" + java.util.UUID.randomUUID().toString().replace("-", "")
                .substring(0, 16).toUpperCase(java.util.Locale.ROOT);
    }

    private Instant newManualFallbackAvailableAt() {
        int minutes = Math.max(1, sePayConfig.getRefundWebhookTimeoutMinutes());
        return Instant.now().plusSeconds(minutes * 60L);
    }

    private String cancellationSourcePrefix(Long reservationId) {
        return CANCELLATION_SOURCE_PREFIX + reservationId + ":";
    }

    private String rowSourceKey(String sourceKey, PaymentTransaction payment) {
        if (!hasText(sourceKey)) return sourceKey;
        return sourceKey.endsWith(":") && payment != null && payment.getId() != null
                ? sourceKey + payment.getId()
                : sourceKey;
    }

    @Transactional
    public PaymentRefundResponse retry(String refundId) {
        lockRefundAggregate(refundId);
        PaymentRefund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                        "Không tìm thấy yêu cầu hoàn tiền: " + refundId));
        if (refund.cancellationAllocation() && refund.getDebitReviewSequence()!=null)
            throw new AppException(ErrorCode.INVALID_REQUEST, "Đối soát và mở lại trên đúng phiếu hoàn cọc.");
        if (refund.getStatus() != RefundStatus.CANCELLED) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ nghĩa vụ hoàn tiền đã hủy mới được kích hoạt lại");
        }
        if (refund.isVoidedByRestoration()) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Khoản hoàn đã hết hiệu lực sau khi khôi phục đặt phòng");
        }
        // A stay proposal only authorizes the source and recipient on that statement.
        // After withdrawal the credit may have been consumed or reassigned.
        if (refund.getSourceType() == RefundSourceType.ACCEPTED_ALLOCATION
                && (refund.getSourceKey() != null && refund.getSourceKey().startsWith("stay-")
                    || refund.getReservation() != null && refund.getReservation().getStatus() == ReservationStatus.CHECKED_OUT)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Đề nghị hoàn đã hủy. Hãy đối soát lại nguồn tiền trên phiếu hiện tại.");
        }
        String cancelledReason = refund.getCancellationReason();
        RefundStatus reactivated = refund.getChannel() == RefundChannel.CASH_AT_COUNTER
                ? RefundStatus.REQUESTED
                : refund.getRecipient() == null
                ? RefundStatus.AWAITING_CUSTOMER_INFO
                : RefundStatus.REQUESTED;
        refund.setStatus(reactivated);
        refund.setCancelledAtUtc(null);
        refund.setCancelledBy(null);
        refund.setCancellationReason(null);
        refund.setActualRefundAmount(null);
        refund.setCompletedAt(null);
        refund.setCompletedAtUtc(null);
        refund.setResponseCode(null);
        refund.setTransactionStatus(null);
        refund.setCompletionMethod(null);
        refund.setCompletionProviderEvent(null);
        refund.setManualFallbackAvailableAtUtc(
                refund.getChannel() == RefundChannel.MANUAL_BANK_TRANSFER
                        && refund.getRecipient() != null
                        ? newManualFallbackAvailableAt() : null);
        refund.setManualFallbackOpenedAtUtc(null);
        refund.setManualFallbackOpenedBy(null);
        refund.setManualFallbackReason(null);
        refund.setMessage("Đã kích hoạt lại nghĩa vụ hoàn tiền sau khi refund trước bị hủy");
        refund = refundRepository.save(refund);
        syncLegacyPaymentStateIfPresent(refund.getPaymentTransaction());
        auditRefund(refund, ReservationAuditAction.REFUND,
                "Kích hoạt lại refund sau khi hủy: "
                        + (cancelledReason == null ? "" : cancelledReason));
        return PaymentRefundResponse.from(refund);
    }

    /**
     * Cancels a refund row without deleting it.  Cancellation is intentionally
     * conservative: a provider request in PROCESSING (or a non-cash REQUESTED
     * request that may already have crossed the network) cannot be cancelled
     * locally.  A cancelled obligation is excluded from active reservations but
     * remains visible and can be reactivated with the retry endpoint.
     */
    @Transactional
    public PaymentRefundResponse cancel(
            String refundId,
            CancelRefundRequest request,
            User currentUser) {
        String reason = request != null && request.getReason() != null
                ? request.getReason().trim() : "";
        if (reason.isBlank()) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Lý do hủy refund không được để trống");
        }
        lockRefundAggregate(refundId);
        PaymentRefund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                        "Không tìm thấy yêu cầu hoàn tiền: " + refundId));
        if (refund.getStatus() == RefundStatus.CANCELLED) {
            return PaymentRefundResponse.from(refund);
        }
        if (refund.cancellationAllocation() && refund.getDebitReviewSequence()!=null)
            throw new AppException(ErrorCode.INVALID_REQUEST, "Đối soát và mở lại trên đúng phiếu hoàn cọc.");
        if (refund.isRecipientContactPaused()) throw new AppException(ErrorCode.INVALID_REQUEST,
                "Khoản còn phải hoàn đang tạm đóng. Hãy mở Hồ sơ hủy để tiếp tục xử lý.");
        boolean recheck = Boolean.TRUE.equals(request.getRecheckCheckout());
        if (recheck && (!checkoutAmountChanged(refund) || !canWithdrawProposal(refund))) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                    "Khoản hoàn đã thay đổi. Hãy đối soát lại trước khi tiếp tục.");
        }
        if (refund.getPayoutStartedAt() != null || requiresBankReconciliation(refund)
                || ((refund.getStatus() == RefundStatus.MANUAL_REVIEW || refund.getStatus() == RefundStatus.FAILED)
                    && refund.getNoPayoutVerifiedAt() == null)
                || refund.isManualFallbackOpen() || refund.getCompletionProviderEvent() != null
                || refund.getStatus() == RefundStatus.SUCCEEDED
                || refund.getStatus() == RefundStatus.PROCESSING
                || (refund.getStatus() == RefundStatus.REQUESTED
                && refund.getChannel() != RefundChannel.CASH_AT_COUNTER && !recheck)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Refund đã gửi hoặc đang xử lý; cần đối soát thay vì hủy cục bộ");
        }
        if (!List.of(RefundStatus.AWAITING_CUSTOMER_INFO,
                RefundStatus.READY_FOR_MANUAL_TRANSFER,
                RefundStatus.REQUESTED,
                RefundStatus.FAILED,
                RefundStatus.MANUAL_REVIEW).contains(refund.getStatus())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Refund hiện không thể hủy ở trạng thái " + refund.getStatus());
        }
        String operator = currentUser != null && hasText(currentUser.getUsername())
                ? currentUser.getUsername() : "hotel_system";
        refund.setStatus(RefundStatus.CANCELLED);
        refund.setCancelledAtUtc(Instant.now());
        refund.setCancelledBy(operator);
        refund.setCancellationReason(reason);
        refund.setMessage("Refund đã bị hủy: " + reason);
        refund = refundRepository.save(refund);
        syncLegacyPaymentStateIfPresent(refund.getPaymentTransaction());
        auditRefund(refund, ReservationAuditAction.REFUND,
                "Hủy refund " + refund.getAmount() + " VND: " + reason);
        return PaymentRefundResponse.from(refund);
    }

    /**
     * Returns mandatory overpayment/unaccepted money that is no longer covered
     * by an active or succeeded ledger row.  This is the guard that prevents a
     * CANCELLED refund from silently making checkout appear balanced.
     */
    @Transactional(readOnly = true)
    public long getUncoveredRequiredRefundAmount(Long reservationId) {
        if (reservationId == null) return 0L;
        List<PaymentTransaction> payments = transactionRepository.findByReservationId(reservationId);
        List<PaymentRefund> refunds = refundRepository.findByReservationId(reservationId);
        return uncovered(payments, refunds);
    }

    private long uncovered(List<PaymentTransaction> payments, List<PaymentRefund> refunds) {
        long uncovered = 0L;
        for (PaymentTransaction payment : payments) {
            long required = value(payment.getRefundRequiredAmount());
            if (required <= 0L) continue;
            long covered = refunds.stream()
                    .filter(refund -> refund.getPaymentTransaction() != null
                            && java.util.Objects.equals(
                            refund.getPaymentTransaction().getId(), payment.getId()))
                    .filter(refund -> REQUIRED_OBLIGATION_SOURCES.contains(refund.getSourceType()))
                    .filter(refund -> RESERVED_STATUSES.contains(refund.getStatus()))
                    .mapToLong(refund -> value(refund.getAmount()))
                    .sum();
            uncovered += Math.max(0L, required - covered);
        }
        return uncovered;
    }

    public List<RefundChannel> previousChannels(Long booking) {
        return refundRepository.findByReservationId(booking).stream()
                .filter(r -> r.getStatus() == RefundStatus.CANCELLED && REQUIRED_OBLIGATION_SOURCES.contains(r.getSourceType()))
                .map(PaymentRefund::getChannel).filter(Objects::nonNull).distinct().toList();
    }

    /**
     * Re-activates cancelled mandatory refund rows (or creates a replacement
     * row if a legacy database has no row at all).  The caller must already hold
     * the reservation lock when this is used during checkout reconciliation.
     */
    @Transactional
    public List<PaymentRefundResponse> requestRequiredRefundReplacement(
            Long reservationId,
            RefundChannel channel,
            String reason,
            String requestedBy, boolean channelChangeConfirmed) {
        reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        RefundChannel selected = normalizeRefundChannel(channel);
        List<PaymentTransaction> payments = transactionRepository.findByReservationId(reservationId).stream()
                .sorted(Comparator.comparing(PaymentTransaction::getCreatedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        List<PaymentRefund> refunds = refundRepository.findByReservationId(reservationId);
        List<PaymentRefundResponse> result = new ArrayList<>();
        long remaining = 0L;
        for (PaymentTransaction payment : payments) {
            long required = value(payment.getRefundRequiredAmount());
            if (required <= 0L) continue;
            long covered = refunds.stream()
                    .filter(refund -> refund.getPaymentTransaction() != null
                            && java.util.Objects.equals(
                            refund.getPaymentTransaction().getId(), payment.getId()))
                    .filter(refund -> REQUIRED_OBLIGATION_SOURCES.contains(refund.getSourceType()))
                    .filter(refund -> RESERVED_STATUSES.contains(refund.getStatus()))
                    .mapToLong(refund -> value(refund.getAmount()))
                    .sum();
            long gap = Math.max(0L, required - covered);
            if (gap <= 0L) continue;

            List<PaymentRefund> cancelled = refunds.stream()
                    .filter(refund -> refund.getPaymentTransaction() != null
                            && java.util.Objects.equals(
                            refund.getPaymentTransaction().getId(), payment.getId()))
                    .filter(refund -> REQUIRED_OBLIGATION_SOURCES.contains(refund.getSourceType()))
                    .filter(refund -> refund.getStatus() == RefundStatus.CANCELLED)
                    .sorted(Comparator.comparing(PaymentRefund::getUpdatedAt,
                            Comparator.nullsLast(Comparator.reverseOrder())))
                    .toList();
            for (PaymentRefund refund : cancelled) {
                if (gap <= 0L) break;
                long amount = Math.min(gap, value(refund.getAmount()));
                if (amount <= 0L) continue;
                var oldChannel = refund.getChannel();
                if (amount != refund.getAmount() || refund.getPayoutStartedAt() != null
                        || refund.getCashClaimShiftId() != null || refund.getCashClaimUserId() != null
                        || refund.getBankPayoutUserId() != null || refund.getCashReportedAt() != null
                        || refund.getActualRefundAmount() != null || refund.getCompletionProviderEvent() != null
                        || refund.getProofAsset() != null || refund.isManualFallbackOpen()
                        || refund.getManualTransferredAtUtc() != null || refund.getProviderRefundTxnId() != null
                        || refund.isPayoutReconciliationRequired() || hasOutgoingEvidence(refund))
                    throw changed("Khoản cũ cần đối soát. Không lập lại hoặc đổi phương thức hoàn.");
                if (oldChannel != selected && !channelChangeConfirmed)
                    throw PayoutAuthority.invalid("Cần xác nhận khách đồng ý đổi phương thức hoàn.");
                refund.setCashScreenHash(null);
                refund.setCashReadyAt(null);
                refund.setCashSource(null);
                refund.setStatus(selected == RefundChannel.CASH_AT_COUNTER
                        ? RefundStatus.REQUESTED
                        : refund.getRecipient() == null
                        ? RefundStatus.AWAITING_CUSTOMER_INFO
                        : RefundStatus.REQUESTED);
                if (refund.getPayoutEvidence() != null) refund.setPayoutEvidence(refund.getPayoutEvidence().invalidate());
                refund.setChannel(selected);
                refund.setCancelledAtUtc(null);
                refund.setCancelledBy(null);
                refund.setCancellationReason(null);
                refund.setCompletionMethod(null);
                refund.setCompletionProviderEvent(null);
                refund.setManualFallbackAvailableAtUtc(
                        selected == RefundChannel.MANUAL_BANK_TRANSFER
                                && refund.getRecipient() != null
                                ? newManualFallbackAvailableAt() : null);
                refund.setManualFallbackOpenedAtUtc(null);
                refund.setManualFallbackOpenedBy(null);
                refund.setManualFallbackReason(null);
                refund.setMessage("Đã tạo lại nghĩa vụ hoàn sau khi refund trước bị hủy");
                refundRepository.save(refund);
                syncLegacyPaymentStateIfPresent(payment);
                auditRefund(refund, ReservationAuditAction.REFUND,
                        "Tạo lại nghĩa vụ hoàn bắt buộc " + amount + " VND"
                                + (oldChannel == selected ? "" : " · khách đồng ý đổi " + oldChannel + " → " + selected));
                result.add(PaymentRefundResponse.from(refund));
                gap -= amount;
            }
            if (gap > 0L) {
                PaymentRefund created = allocate(
                        List.of(payment), gap, selected, reason, requestedBy,
                        RefundSourceType.CHECKOUT_OVERPAYMENT,
                        "required-replacement:" + payment.getId(), null)
                        .stream().findFirst().orElse(null);
                if (created != null) result.add(PaymentRefundResponse.from(created));
                gap = 0L;
            }
            remaining += gap;
        }
        if (remaining > 0L) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    String.format("Không thể tạo lại nghĩa vụ hoàn còn thiếu %,d VND", remaining));
        }
        return result;
    }

    // The ledger already deducts outstanding proposals. If it no longer covers
    // the current stay, the proposal cannot authorize another handover.
    private boolean checkoutProposal(PaymentRefund refund) {
        return refund.getSourceType() == RefundSourceType.ACCEPTED_ALLOCATION
                && refund.getReservation() != null
                && refund.getReservation().getStatus() == ReservationStatus.CHECKED_IN
                && RESERVED_STATUSES.contains(refund.getStatus()) && refund.getStatus() != RefundStatus.SUCCEEDED
                && !refund.isVoidedByRestoration();
    }

    boolean independentRoomQr(PaymentTransaction payment) {
        var tender = payment.getStayTender();
        return tender != null && tender.slotId() != null
                && settlements.independentQr(payment.getReservation(), tender.slotId(), payment.getId());
    }

    private boolean checkoutAmountChanged(PaymentRefund refund) {
        if (refund.getSourceType() == RefundSourceType.ACCEPTED_ALLOCATION
                && refund.getReservation() != null && refund.getReservation().getStatus() == ReservationStatus.CHECKED_OUT
                && RESERVED_STATUSES.contains(refund.getStatus()) && refund.getStatus() != RefundStatus.SUCCEEDED) {
            // A withdrawn proposal could have been revived by an earlier client after invoicing.
            return true;
        }
        if (!checkoutProposal(refund)) return false;
        Long id = refund.getReservation().getId();
        if (refund.getSourceKey() != null && refund.getSourceKey().startsWith("stay-")) {
            // The first request can be funded entirely by pre-existing walk-in receipts.
            // It has a stay source key even if no room terms or stay tenders exist yet.
            var view = settlements.beforeProposal(refund);
            String receipt = refund.getPaymentTransaction().getId();
            long proposed = refund.getAmount();
            if (refund.getSourceKey().startsWith("stay-group:")) {
                boolean assigned = view.settlerSources().contains(refund.getPaymentTransaction().getId());
                return view.refundable().getOrDefault(receipt, 0L) != proposed
                        || assigned != StayRefundRights.assigned(refund)
                        || assigned && !StayRefundRights.matches(refund, view);
            }
            var tender = refund.getPaymentTransaction().getStayTender();
            return tender == null || view.rooms().stream().noneMatch(room ->
                    room.slotId().equals(tender.slotId()) && "OPEN".equals(room.status())
                            && room.refundable().getOrDefault(receipt, 0L) == proposed);
        }
        // An old aggregate proposal cannot identify whose room credit it would consume.
        if (settlements != null && settlements.managed(id)) return true;
        return getNetPaidAmount(id) < checkoutProjection.getObject().getProjectedCheckoutTotal(id);
    }

    private boolean canWithdrawProposal(PaymentRefund refund) {
        return checkoutProposal(refund)
                && (refund.getStatus() == RefundStatus.REQUESTED || refund.getStatus() == RefundStatus.READY_FOR_MANUAL_TRANSFER
                    || refund.getStatus() == RefundStatus.AWAITING_CUSTOMER_INFO
                    || refund.getStatus() == RefundStatus.FAILED && refund.getNoPayoutVerifiedAt() != null)
                && refund.getPayoutStartedAt() == null && !refund.isPayoutReconciliationRequired()
                && refund.getCashClaimUserId() == null && refund.getBankPayoutUserId() == null
                && !refund.isManualFallbackOpen() && !refund.isRecipientContactPaused()
                && refund.getCompletionProviderEvent() == null && refund.getProviderRefundTxnId() == null
                && refund.getManualTransferredAt() == null && refund.getManualTransferredAtUtc() == null
                && refund.getActualRefundAmount() == null && refund.getProofAsset() == null
                && !hasOutgoingEvidence(refund);
    }

    public record CheckoutReview(String proposalId, boolean inProgress) {}

    public CheckoutReview checkoutReview(Long reservationId) {
        var active = refundRepository.findByReservationId(reservationId).stream()
                .filter(this::checkoutProposal).toList();
        var outdated = active.stream().filter(this::checkoutAmountChanged).findFirst();
        if (outdated.isEmpty()) return new CheckoutReview(null, false);
        // Leave the entire batch in place until any started payout has been reconciled.
        if (active.stream().anyMatch(row -> !canWithdrawProposal(row))) return new CheckoutReview(null, true);
        return new CheckoutReview(outdated.get().getId(), false);
    }

    private void requireCurrentCheckoutAmount(PaymentRefund refund) {
        if (checkoutAmountChanged(refund)) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE, refund.getPayoutStartedAt() == null
                    ? "Chi phí đã thay đổi. Hãy mở Đối soát và trả phòng để tính lại khoản hoàn trước khi chi."
                    : "Chi phí đã thay đổi. Không chi thêm. Hãy đối chiếu kết quả giao tiền trước khi tiếp tục.");
        }
    }

    private String receiptKey(PaymentRefund r) {
        var p = r.getPaymentTransaction();
        if (p == null) return null;
        if (CancellationPayee.applies(r)) return CancellationPayee.key(r);
        // The payer remains the original receipt owner even under HT01b.
        if (p.getCashOrigin() != null) return p.getCashOrigin().key();
        if (p.getStayTender() != null && !PayoutAuthority.ordinary(r)) return "guest-" + p.getStayTender().payerId();
        return "source-" + p.getId();
    }

    // A revoked desk assertion cannot substitute for a payer on a missing receipt.
    static String documentedPayer(PaymentRefund refund) {
        var e = refund.getPayoutEvidence();
        return e == null || e.revoked() ? null : e.payer();
    }

    private static Map<String, Object> verificationTrace(com.hotel.backend.entity.PayoutEvidence e) {
        if (e == null) return null;
        var row = new LinkedHashMap<String,Object>();
        if (e.cancellation() != null) {
            row.put("decision", e.cancellation().decision());
            row.put("checkedVersion", e.cancellation().version());
            row.put("originalReceipt", e.cancellation().receipt());
            if (CancellationPayee.roleUnconfirmed(e)) row.put("roleUnconfirmed", true);
            else row.put("rightHolder", e.cancellation().holder());
        }
        row.put("verifiedAt", e.verifiedAt());
        row.put("verifiedBy", e.verifier());
        row.put("payer", e.payerKey());
        row.put("receiver", e.receiverKey());
        row.put("payerName", e.payer());
        row.put("receiverName", e.receiver());
        row.put("receipt", e.basis());
        row.put("recipientId", e.account());
        row.put("mandate", e.mandate());
        row.put("expires", e.expires());
        row.put("revokedAt", e.revokedAt());
        row.values().removeIf(Objects::isNull);
        return row;
    }

    private String receiptPayer(PaymentRefund r) {
        if (CancellationPayee.applies(r)) return CancellationPayee.knownPayer(r);
        var p = r.getPaymentTransaction();
        if (p == null) return null;
        if (p.getCashOrigin() != null) return p.getCashOrigin().name();
        if (p.getStayTender() != null && !PayoutAuthority.ordinary(r) && p.getReservation() != null) {
            var payer = settlements.originalPayer(p.getReservation().getId(), p.getStayTender().payerId());
            return payer == null ? null : payer.name();
        }
        return documentedPayer(r);
    }

    @Transactional
    public PaymentRefundResponse verifyPayout(String id, com.hotel.backend.dto.request.VerifyPayoutRequest v, User user) {
        requireRefundOperator(user);
        lockRefundAggregate(id);
        var r = refundRepository.findByIdForUpdate(id).orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
        var actor = cashierShiftService.lockCashOperator(user);
        var p = r.getPaymentTransaction();
        if (!Objects.equals(r.getVersion(),v.version()) || p == null || !Objects.equals(p.getId(),v.paymentId())
                || p.getReservation() == null || !Objects.equals(v.amount(),r.getAmount())
                || !r.getChannel().name().equals(v.channel()))
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE, "Phiếu đã thay đổi. Mở lại đúng khoản hoàn.");
        boolean claimed = r.requiresCashClaim() && r.getCashClaimUserId() != null && r.getPayoutStartedAt() != null;
        if (claimed) {
            requireRefundAdmin(actor);
            if (!v.revoke() && (!v.verifiedUnpaid() || !hasText(v.reason())))
                throw changed("Cần xác minh đã dừng giao và khách chưa nhận tiền.");
        }
        if ((r.getStatus() != RefundStatus.REQUESTED && r.getStatus() != RefundStatus.READY_FOR_MANUAL_TRANSFER)
                || r.isVoidedByRestoration() || (!claimed && r.isRecipientLocked())
                || r.isPayoutReconciliationRequired() || r.getCompletionProviderEvent() != null
                || r.getProofAsset() != null || r.getCashReportedAt() != null
                || r.getActualRefundAmount() != null || r.getManualTransferredAtUtc() != null
                || r.getProviderRefundTxnId() != null || r.getRecipientCorrectionRequestedAt() != null
                || (!claimed && (r.getCashClaimUserId() != null || r.getCashClaimShiftId() != null)) || hasOutgoingEvidence(r))
            throw PayoutAuthority.invalid("Khoản hoàn đang xử lý hoặc cần đối soát. Không đổi người hay đổi kênh.");
        var prior = verificationTrace(r.getPayoutEvidence());
        if (v.revoke()) {
            requireRefundAdmin(actor);
            if (r.getPayoutEvidence() == null || !hasText(v.reason()))
                throw PayoutAuthority.invalid("Chọn đúng xác minh cần thu hồi và ghi lý do.");
            r.setPayoutEvidence(r.getPayoutEvidence().invalidate());
            if (claimed) r.setCashScreenHash(null);
            refundRepository.saveAndFlush(r);
            auditRefund(r, ReservationAuditAction.REFUND, "Thu hồi xác minh trước chi · " + v.reason(),
                    prior, verificationTrace(r.getPayoutEvidence()), Map.of("operator",actor.getId(), "amount",r.getAmount()));
            return operationalRefund(r);
        }
        if (!PayoutAuthority.required(r))
            throw PayoutAuthority.invalid("Giữ quyền nhận theo thỏa thuận trên phiếu.");
        requireCurrentCheckoutAmount(r);
        checkRefundCapacity(r);
        String owner = receiptPayer(r);
        boolean cancellation = CancellationPayee.applies(r);
        if (cancellation) {
            if (owner == null) {
                requireRefundAdmin(actor);
                owner = v.payer();
            }
            if (!r.requiresCashClaim()) snapshotCancellationAccount(r);
        } else if (p.getCashOrigin() == null && PayoutAuthority.ordinary(r)) {
            requireRefundAdmin(actor);
            if (owner == null) owner = v.payer();
        }
        if (!r.requiresCashClaim()) requireRecipient(r);
        var evidence = PayoutAuthority.verify(r, v, actor, receiptKey(r), owner,
                (cancellation || PayoutAuthority.ordinary(r)) && !StayRefundRights.assigned(r), refundDataCipher);
        if (claimed) {
            // Responsibility remains with the cashier, only the display permit is revoked.
            r.setCashScreenHash(null);
            r.setCashReadyAt(Instant.now().plusSeconds(4));
            auditRefund(r, ReservationAuditAction.REFUND, "Xác minh chưa giao, giữ trách nhiệm · " + v.reason());
        }
        r.setPayoutEvidence(evidence);
        if (!r.requiresCashClaim()) r.setRecipientQrVersion(r.getVersion() + 1);
        PayoutAuthority.require(r);
        refundRepository.saveAndFlush(r);
        String decision = "Đối chiếu quyền nhận theo nguồn";
        auditRefund(r, ReservationAuditAction.REFUND, decision, prior, verificationTrace(evidence),
                Map.of("payment", p.getId(), "amount", r.getAmount(), "payer", evidence.payerKey(),
                    "receiver", evidence.receiverKey(), "basis", evidence.basis(), "operator", actor.getId(),
                    "proxy", Objects.toString(evidence.mandate(), ""), "channel", r.getChannel().name()));
        return operationalRefund(r);
    }

    @Transactional
    public ManualRefundDetailsResponse beginBankPayout(String refundId, Long version, User requestedBy) {
        return beginBankPayout(refundId, version, requestedBy, null);
    }

    @Transactional
    public ManualRefundDetailsResponse beginBankPayout(String refundId, Long version, User requestedBy, String screen) {
        return beginBankPayout(refundId, version, requestedBy, screen, null);
    }

    private Long verifyOnStart(PaymentRefund r, Long version, User actor,
                               com.hotel.backend.dto.request.VerifyPayoutRequest check) {
        if (check == null) return version;
        if (!CancellationPayee.applies(r) || !Objects.equals(version,r.getVersion())
                || check.revoke() || check.verifiedUnpaid() || r.getPayoutStartedAt() != null)
            throw changed("Phiếu đã thay đổi. Kiểm tra trước khi chi.");
        // Same transaction and locks as the claim. Any subsequent refusal rolls back this attestation.
        return verifyPayout(r.getId(),check,actor).getRefundVersion();
    }

    @Transactional
    public ManualRefundDetailsResponse beginBankPayout(String refundId, Long version, User requestedBy, String screen,
            com.hotel.backend.dto.request.VerifyPayoutRequest verification) {
        lockRefundAggregate(refundId);
        var refund = refundRepository.findByIdForUpdate(refundId).orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
        if (refund.isWaitingForRecipientCorrection()) throw new AppException(ErrorCode.INVALID_REQUEST,
                "Đang chờ khách sửa tài khoản. Chưa thể mở mã QR.");
        checkRecipientBinding(refund);
        if (!refund.isAwaitingBankConfirmation() || refund.isManualFallbackOpen() || refund.isVoidedByRestoration()
                || requiresBankReconciliation(refund)) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Khoản hoàn không còn sẵn sàng để mở QR chuyển khoản");
        }
        User actor = cashierShiftService.lockCashOperator(requestedBy);
        version = verifyOnStart(refund, version, actor, verification);
        requireCurrentCheckoutAmount(refund);
        PayoutAuthority.require(refund);
        if (PayoutAuthority.required(refund)) {
            if (!Objects.equals(version, refund.getVersion()))
                throw new AppException(ErrorCode.DUPLICATE_RESOURCE, "Mở lại đúng phiên bản xác minh.");
            requireRecipient(refund);
            checkRefundCapacity(refund);
            // Both channels are mutually exclusive. Bind an executable ordinary QR to this page too.
            if (refund.getPayoutStartedAt() == null) refund.setCashScreenHash(pageDigest(screen));
            else if (!pageDigest(screen).equals(refund.getCashScreenHash()))
                throw changed("Mã chuyển khoản đã mở tại nơi khác. Chỉ đối chiếu lệnh đang xử lý.");
        }
        if (refund.getPayoutStartedAt() == null) {
            if (!Objects.equals(version, refund.getVersion())) throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                    "Tài khoản hoặc khoản hoàn đã thay đổi. Hãy kiểm tra lại người nhận.");
            refund.setPayoutStartedAt(PayoutAuthority.payoutTime(refund));
            refund.setPayoutStartedBy(actor.getUsername());
            refund.setBankPayoutUserId(actor.getId());
            if (bankEvents.legacyPayoutHold(refund)) throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Cần đối soát giao dịch tiền ra cũ trước khi mở mã chuyển khoản.");
            refundRepository.saveAndFlush(refund);
            auditRefund(refund, ReservationAuditAction.REFUND, "Đã bắt đầu chuyển khoản qua QR, khóa người nhận để đối chiếu");
        }
        if (!ownsPayout(refund, actor)) throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                "Một nhân viên khác đang thực hiện khoản chi này");
        return manualDetails(refundId, actor, screen);
    }

    private void checkRefundCapacity(PaymentRefund refund) {
        var payment = refund.getPaymentTransaction();
        if (payment == null) return;
        var pool = refund.getSourceType() == null ? RefundSourceType.LEGACY : refund.getSourceType();
        long used = refundRepository.findByPaymentTransactionId(payment.getId()).stream()
                .filter(other -> !Objects.equals(other.getId(), refund.getId()))
                .filter(other -> RESERVED_STATUSES.contains(other.getStatus()) && sameRefundPool(other.getSourceType(), pool))
                .mapToLong(other -> value(other.getAmount())).sum();
        if (legacyCompletedGap(payment) > 0 || value(refund.getAmount()) <= 0
                || value(refund.getAmount()) > refundableBase(payment, pool) - used) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Hạn mức hoàn của biên nhận đã thay đổi. Hãy đối soát lại.");
        }
    }

    private static AppException changed(String message) {
        return new AppException(ErrorCode.DUPLICATE_RESOURCE, message);
    }

    private PaymentRefund lockedCash(String id, User actor) {
        requireRefundOperator(actor);
        lockRefundAggregate(id);
        var r = refundRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!r.requiresCashClaim()) throw changed("Phương thức đã thay đổi. Không giao tiền.");
        return r;
    }

    private void readyForCash(PaymentRefund r) {
        checkCashObligation(r);
        PayoutAuthority.require(r);
    }

    private void checkCashObligation(PaymentRefund r) {
        if (r.getStatus() != RefundStatus.REQUESTED || r.isVoidedByRestoration()
                || r.isPayoutReconciliationRequired() || r.getCompletionProviderEvent() != null
                || r.getCashReportedAt() != null || r.getActualRefundAmount() != null
                || r.getManualTransferredAtUtc() != null || r.getProofAsset() != null
                || hasOutgoingEvidence(r))
            throw changed("Kiểm tra kết quả trên hồ sơ. Không giao thêm tiền.");
        requireCurrentCheckoutAmount(r);
        checkRefundCapacity(r);
    }

    // Only a digest is persisted. Never put a page capability in a URL or a response.
    private static String pageDigest(String page) {
        if (page == null || !page.matches("[a-zA-Z0-9_-]{32,64}"))
            throw changed("Hãy mở lại phiếu hoàn trên màn hình hiện tại.");
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(page.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean samePage(PaymentRefund r, User actor, String page) {
        return Objects.equals(actor.getId(), r.getCashClaimUserId()) && r.getCashScreenHash() != null
                && r.getCashScreenHash().equals(pageDigest(page));
    }

    private void checkPosition(PaymentRefund r, CashierShiftService.Position at) {
        if (at.choose()) throw PayoutAuthority.invalid("Chọn nguồn thực chi trước khi giao.");
        if (at.available() != null && at.available() < r.getAmount())
            throw PayoutAuthority.invalid(CashierShiftService.shortage(r.getAmount(), at.available()));
    }

    private static void showPosition(PaymentRefundResponse out, CashierShiftService.Position position) {
        out.setSourceChoice(position.choose());
        out.setCashDrawer(position.drawer());
        out.setProposedDrawer(position.drawer());
        if (!position.choose()) out.setCashSource(position.drawer() == null ? "OFF_SHIFT" : "DRAWER");
        out.setAvailableCash(position.available());
        if (position.available() != null && position.available() >= out.getAmount())
            out.setCashAfter(position.available() - out.getAmount());
    }

    /** Status reads do not acquire responsibility, change the version or renew a hold. */
    @Transactional
    public PaymentRefundResponse cashStatus(String id, String page, User actor) {
        var r = lockedCash(id, actor);
        return deskView(r, page, cashierShiftService.lockCashOperator(actor));
    }

    private PaymentRefundResponse deskView(PaymentRefund r, String page, User actor) {
        var out = operationalRefund(r);
        if (r.getStatus() != RefundStatus.REQUESTED) return out;
        boolean claimed = r.getPayoutStartedAt() != null;
        boolean mine = claimed && actor.getId().equals(r.getCashClaimUserId());
        boolean owns = mine && samePage(r, actor, page);
        out.setMine(mine);
        out.setScreenOwner(owns);
        if (claimed && actor.getType() == UserType.ADMIN && r.getCashReportedAt() == null
                && checkoutProposal(r) && canReleaseCash(r) && !hasOutgoingEvidence(r) && checkoutAmountChanged(r))
            out.setMayRecalculate(true);
        if (claimed && !mine) {
            if (actor.getType() == UserType.ADMIN && out.isCashReleaseAllowed()) {
                var choice = cashierShiftService.cashPosition(actor, r, null);
                out.setSourceChoice(choice.choose());
                out.setProposedDrawer(choice.drawer());
            }
            out.setCashBlock("Đang có người phụ trách. Không giao tiền.");
            return out;
        }
        try {
            if (r.getCashReportedAt() != null) throw changed("Đã báo cần đối soát. Không giao lại.");
            var position = cashierShiftService.cashPosition(actor, r, r.getCashSource());
            if (claimed && !Objects.equals(r.getCashClaimShiftId(), position.drawer()))
                throw changed("Ca thay đổi. Đối soát trước khi tiếp tục.");
            showPosition(out, position);
            if (mine && actor.getType() == UserType.ADMIN && r.getCashSource() != null) {
                var choice = cashierShiftService.cashPosition(actor, r, null);
                out.setCanChangeSource(choice.choose());
                out.setProposedDrawer(choice.drawer());
            }
            if (claimed && !owns) throw changed("Kiểm tra màn hình trước và kết quả giao tiền.");
            checkPosition(r, position);
            if (r.getCashReadyAt() != null && Instant.now().isBefore(r.getCashReadyAt()))
                throw changed("Đang xác minh màn hình cũ đã dừng giao tiền.");
            if (claimed && PayoutAuthority.valid(r) && !r.isPayoutReconciliationRequired() && !hasOutgoingEvidence(r))
                out.setMayRecord(true);
            if (!claimed && CancellationPayee.applies(r) && out.isVerificationRequired()) checkCashObligation(r);
            else readyForCash(r);
            out.setMayHandOver(owns);
        } catch (AppException blocked) {
            out.setCashBlock(blocked.getMessage());
        }
        return out;
    }

    @Transactional
    public PaymentRefundResponse beginCashPayout(String id, CashDeskRequest request, User user) {
        return claim(id, request, user, false);
    }

    @Transactional
    public PaymentRefundResponse releaseCashPayout(String id, CashDeskRequest request, User user) {
        requireRefundAdmin(user);
        return claim(id, request, user, true);
    }

    private PaymentRefundResponse claim(String id, CashDeskRequest request, User actor, boolean takeover) {
        var r = lockedCash(id, actor);
        actor = cashierShiftService.lockCashOperator(actor);
        if (!Objects.equals(request.version(), r.getVersion())) throw changed("Phiếu đã thay đổi. Kiểm tra lại trạng thái.");
        if (takeover && request.verification() != null) throw changed("Không đổi người nhận khi bàn giao.");
        verifyOnStart(r, request.version(), actor, request.verification());
        readyForCash(r);
        boolean existing = r.getPayoutStartedAt() != null;
        boolean mine = actor.getId().equals(r.getCashClaimUserId());
        boolean changeSource = existing && !takeover && mine && request.source() != null
                && !Objects.equals(request.source(), r.getCashSource());
        if (takeover) {
            if (!existing || mine || !canReleaseCash(r) || !request.verifiedStop()
                    || r.getCashClaimShiftId() == null || r.getCashClaimUserId() == null)
                throw changed("Chỉ tiếp nhận khoản của lễ tân khi đã xác minh dừng giao và chưa chi.");
            cashierShiftService.lockHandoverDrawer(r);
        } else if (existing) {
            if (!mine) throw changed("Nhân viên khác đang phụ trách khoản hoàn.");
            if (changeSource) {
                requireRefundAdmin(actor);
                var choice = cashierShiftService.cashPosition(actor, r, null);
                if (!choice.choose() || r.getCashSource() == null || !request.verifiedStop()
                        || r.getCashClaimShiftId() != null && !Objects.equals(choice.drawer(), r.getCashClaimShiftId()))
                    throw changed("Kiểm tra nguồn và xác minh lần giao cũ đã dừng, chưa chi.");
            } else if (samePage(r, actor, request.screen())) return deskView(r, request.screen(), actor);
            if (!request.verifiedStop()) throw changed("Cần xác minh màn hình cũ đã dừng và khách chưa nhận tiền.");
        }
        String source = existing && !takeover && !changeSource ? r.getCashSource() : request.source();
        if (existing && !takeover && source == null)
            source = r.getCashClaimShiftId() == null ? "OFF_SHIFT" : "DRAWER";
        var at = cashierShiftService.cashPosition(actor, r, source);
        checkPosition(r, at);
        if (!Objects.equals(request.expectedDrawer(), at.drawer()))
            throw changed("Ca thu ngân đã thay đổi. Kiểm tra lại đúng nguồn và ca trước khi giao.");
        if (existing && !takeover && !changeSource && !Objects.equals(at.drawer(), r.getCashClaimShiftId()))
            throw changed("Ca đã đổi. Hãy đối soát trước khi tiếp tục.");
        var before = Map.of("user", Objects.toString(r.getCashClaimUserId(), ""),
                "shift", Objects.toString(r.getCashClaimShiftId(), ""), "version", r.getVersion());
        r.setCashClaimUserId(actor.getId());
        r.setCashClaimShiftId(at.drawer());
        r.setCashSource(at.drawer() == null ? "OFF_SHIFT" : "DRAWER");
        r.setCashScreenHash(pageDigest(request.screen()));
        // Allow every prior short-lived display permit to lapse. This never releases responsibility.
        if (existing) r.setCashReadyAt(Instant.now().plusSeconds(4));
        if (!existing || takeover) {
            r.setPayoutStartedAt(PayoutAuthority.payoutStart(Instant.now()));
            r.setPayoutStartedBy(actor.getUsername());
        }
        refundRepository.saveAndFlush(r);
        auditRefund(r, ReservationAuditAction.REFUND, takeover ? "Bàn giao trực tiếp cho quản lý"
                : changeSource ? "Đổi nguồn chi sau xác minh chưa giao"
                : existing ? "Đổi màn hình sau xác minh chưa giao" : "Bắt đầu giao tiền mặt",
                before, Map.of("user", actor.getId(), "source", r.getCashSource(),
                "shift", Objects.toString(at.drawer(), "")), Map.of("amount", r.getAmount(),
                "reason", Objects.toString(request.reason(), ""), "time", Instant.now()));
        return deskView(r, request.screen(), actor);
    }

    /** No cash is issued here. Keep the assignment through a disputed or disconnected handover. */
    @Transactional
    public PaymentRefundResponse reviewCash(String id, CashReviewRequest req, User user) {
        var r = lockedCash(id, user);
        var actor = cashierShiftService.lockCashOperator(user);
        boolean owner = actor.getId().equals(r.getCashClaimUserId());
        if (!owner) requireRefundAdmin(actor);
        if (!Objects.equals(req.version(), r.getVersion()) || r.getStatus() != RefundStatus.REQUESTED
                || r.getPayoutStartedAt() == null || r.getCashClaimUserId() == null || r.isVoidedByRestoration()
                || r.getActualRefundAmount() != null || req.evidence().strip().length() < 5)
            throw changed("Kiểm tra lại trạng thái và căn cứ. Không giao thêm tiền.");
        var now = Instant.now();
        if (req.action() == CashReviewRequest.Action.REPORT) {
            if (r.getCashReportedAt() == null) {
                r.setCashReportedAt(now);
                r.setCashScreenHash(null);
                refundRepository.saveAndFlush(r);
                auditRefund(r, ReservationAuditAction.REFUND, "Ngừng giao, giữ khoản để đối soát · " + req.evidence());
            }
            return operationalRefund(r);
        }
        if (!req.verified() || r.isPayoutReconciliationRequired() || hasOutgoingEvidence(r)
                || r.getManualTransferredAtUtc() != null || r.getProofAsset() != null
                || r.getCompletionProviderEvent() != null || r.getProviderRefundTxnId() != null)
            throw changed("Phải đối chiếu kết quả thực tế của lần giao trước.");
        if (req.action() == CashReviewRequest.Action.RECORD) {
            var at = req.deliveredAt();
            if (!owner || r.getCashReportedAt() == null || at == null || at.isAfter(r.getCashReportedAt())
                    || !PayoutAuthority.occurredUnderAuthority(r, at))
                throw changed("Đối chiếu lại người giao, thời điểm và căn cứ có hiệu lực khi giao. Không giao lại.");
            if (!Objects.equals(cashierShiftService.requireFundedDrawer(actor, r), r.getCashClaimShiftId()))
                throw changed("Ca đã thay đổi. Đã giữ báo cáo để đối chiếu. Không giao lại.");
            checkRefundCapacity(r);
            auditRefund(r, ReservationAuditAction.REFUND, "Đã đối soát lần giao cũ · " + req.evidence());
            return postCash(r, actor, LocalDateTime.ofInstant(at, HOTEL_ZONE));
        }
        requireRefundAdmin(actor);
        if (req.action() == CashReviewRequest.Action.UNPAID) {
            if (r.getCashReportedAt() == null) throw changed("Kiểm tra lại báo cáo bàn giao.");
            r.setCashReportedAt(null);
            r.setCashScreenHash(null);
            refundRepository.saveAndFlush(r);
            auditRefund(r, ReservationAuditAction.REFUND, "Đã đối chiếu chưa chi, giữ người phụ trách · " + req.evidence());
            return operationalRefund(r);
        }
        if (req.action() != CashReviewRequest.Action.REPRICE || !checkoutProposal(r) || !canReleaseCash(r)
                || !checkoutAmountChanged(r)) throw changed("Không thể tính lại phiếu này khi chưa đối soát.");
        // Withdraw only an obsolete checkout proposal, never the incoming payment or a mandatory excess.
        auditRefund(r, ReservationAuditAction.REFUND, "Đã dừng giao, chưa chi. Tính lại do đổi phí · " + req.evidence(),
                Map.of("holder", r.getCashClaimUserId(), "drawer", Objects.toString(r.getCashClaimShiftId(), "")),
                Map.of("amount", r.getAmount()), null);
        r.setCashScreenHash(null);
        r.setCashClaimShiftId(null);
        r.setCashClaimUserId(null);
        r.setPayoutStartedAt(null);
        r.setPayoutStartedBy(null);
        r.setCashSource(null);
        r.setCashReadyAt(null);
        if (r.getPayoutEvidence() != null) r.setPayoutEvidence(r.getPayoutEvidence().invalidate());
        var cancelRequest = new CancelRefundRequest();
        cancelRequest.setReason(req.evidence());
        cancelRequest.setRecheckCheckout(true);
        return cancel(id, cancelRequest, actor);
    }

    private boolean canReleaseCash(PaymentRefund refund) {
        boolean unmatched = refund.getSourceType() == RefundSourceType.UNMATCHED_TRANSFER
                && refund.getReservation() == null && refund.getPaymentTransaction() == null
                && refund.getProviderEvent() != null;
        var stay = refund.getReservation() != null ? refund.getReservation()
                : refund.getPaymentTransaction() == null ? null : refund.getPaymentTransaction().getReservation();
        boolean inStay = stay != null && stay.getStatus() == ReservationStatus.CHECKED_IN;
        boolean cancellation = stay != null && stay.getStatus() == ReservationStatus.CANCELLED
                && refund.getCancellationId() != null;
        return refund.requiresCashClaim() && refund.getStatus() == RefundStatus.REQUESTED
                && refund.getPayoutStartedAt() != null && !refund.isVoidedByRestoration()
                && (inStay || cancellation || unmatched) && refund.getCashReportedAt() == null
                && refund.getActualRefundAmount() == null && refund.getManualTransferredAt() == null
                && refund.getManualTransferredAtUtc() == null && refund.getProofAsset() == null
                && refund.getCompletionProviderEvent() == null && refund.getProviderRefundTxnId() == null
                && !refund.isPayoutReconciliationRequired() && !refund.isManualFallbackOpen();
    }

    private PaymentRefundResponse operationalRefund(PaymentRefund refund) {
        var response = PaymentRefundResponse.from(refund);
        response.setCancellationReceipt(CancellationPayee.view(refund));
        if (refund.getDebitReviewSequence()!=null) response.setDebitHistory(true);
        if (refund.cancellationAllocation() && !refund.requiresCashClaim() && refund.getRecipient()!=null &&
                refund.getStatus()!=RefundStatus.SUCCEEDED && bankEvents.blocksPayout(refund))
            response.setDebitReviewRequired(true);
        if (refund.getPaymentTransaction() != null && (refund.requiresCashClaim() || PayoutAuthority.required(refund))) {
            response.setReceiptPayerKey(receiptKey(refund));
            response.setReceiptPayer(receiptPayer(refund));
        }
        var evidence = refund.getPayoutEvidence();
        boolean eligible = PayoutAuthority.valid(refund);
        response.setManagerVerification(PayoutAuthority.required(refund) &&
                (refund.getPaymentTransaction() == null || refund.getPaymentTransaction().getCashOrigin() == null
                    || refund.getPayoutStartedAt() != null));
        response.setMandate(evidence == null ? null : evidence.mandate());
        response.setValidUntil(evidence == null ? null : evidence.expires());
        if (!eligible) {
            response.setVerificationRequired(refund.getCashReportedAt() == null && (!refund.isRecipientLocked() ||
                    (refund.requiresCashClaim() && !refund.isPayoutReconciliationRequired())));
            response.setCanCompleteCash(false);
            if (refund.getPayoutStartedAt() != null) response.setPayoutReconciliationRequired(true);
        } else if (evidence != null) {
            response.setVerifiedReceiver(evidence.receiver());
            response.setVerifiedReceiverKey(evidence.receiverKey());
            response.setCollectedByProxy(response.getCancellationReceipt() != null
                    ? response.getCancellationReceipt().proxy() : !evidence.receiverKey().equals(evidence.payerKey()));
        }
        if (refund.requiresCashClaim() && refund.getPayoutStartedAt() != null) {
            if (refund.getCashReportedAt() != null && refund.getStatus() == RefundStatus.REQUESTED) response.setPayoutReconciliationRequired(true);
            response.setCashClaimedBy(refund.getPayoutStartedBy());
            response.setCashReleaseAllowed(canReleaseCash(refund) && eligible
                    && refund.getCashClaimUserId() != null && refund.getCashClaimShiftId() != null
                    && !hasOutgoingEvidence(refund));
            response.setMine(false);
            var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
            if (auth == null || !(auth.getPrincipal() instanceof User actor)
                    || !Objects.equals(actor.getId(), refund.getCashClaimUserId())) {
                response.setCanCompleteCash(false);
            } else {
                response.setMine(true);
                if (refund.getPaymentTransaction() == null) return response;
                // Show the cashier the receipt owner, never infer one from the booking contact.
                var tender = refund.getPaymentTransaction().getStayTender();
                if (tender != null && response.getBookingId() != null) {
                    var payer = settlements.originalPayer(response.getBookingId(), tender.payerId());
                    if (payer != null) {
                        response.setOriginalPayerId(payer.id());
                        response.setOriginalPayerName(payer.name());
                    }
                }
            }
        }
        return response;
    }

    @Transactional(readOnly = true)
    public ManualRefundDetailsResponse getManualDetails(String refundId) {
        return getManualDetails(refundId, null);
    }

    @Transactional(readOnly = true)
    public ManualRefundDetailsResponse getManualDetails(String refundId, String screen) {
        return manualDetails(refundId, authenticatedOperator(), screen);
    }

    private ManualRefundDetailsResponse manualDetails(String refundId, User actor, String screen) {
        PaymentRefund refund = refundRepository.findById(refundId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                        "Không tìm thấy yêu cầu hoàn tiền: " + refundId));
        ensureManualBankTransfer(refund);
        RefundRecipient recipient = refund.getStatus() == RefundStatus.SUCCEEDED && refund.getRecipient() == null
                ? null : requireRecipient(refund);
        Reservation refundReservation = refund.getReservation() != null
                ? refund.getReservation()
                : refund.getPaymentTransaction() != null
                ? refund.getPaymentTransaction().getReservation() : null;
        boolean legacyHold = bankEvents.legacyPayoutHold(refund);
        boolean bankReportedDebit = refund.isAwaitingBankConfirmation()
                && bankEvents.blocksPayout(refund);
        boolean disputed = disputedReceipt(refund, refund.getCompletionProviderEvent());
        boolean receiptOnly = CancellationPayee.recordingExistingTransfer(refund)
                && !bankReportedDebit && !legacyHold && !checkoutAmountChanged(refund);
        boolean reconcile = refund.needsRecipientConfirmation() || refund.isPayoutReconciliationRequired() || bankReportedDebit || legacyHold
                || checkoutAmountChanged(refund);
        boolean waitingForCorrection = refund.isWaitingForRecipientCorrection() && !bankReportedDebit;
        boolean entitled = PayoutAuthority.valid(refund);
        var ev = refund.getPayoutEvidence();
        boolean pageAllowed = !PayoutAuthority.required(refund)
                || (screen != null && screen.matches("[a-zA-Z0-9_-]{32,64}")
                    && pageDigest(screen).equals(refund.getCashScreenHash()));
        var receipt = CancellationPayee.view(refund);
        var details = ManualRefundDetailsResponse.builder()
                .cancellationReceipt(receipt)
                .earlierTransferOnly(receiptOnly ? Boolean.TRUE : null)
                .verificationRequired(!entitled && !refund.isRecipientLocked())
                .verifiedReceiver(entitled && ev != null ? ev.receiver() : null)
                .verifiedReceiverKey(entitled && ev != null ? ev.receiverKey() : null)
                .receiptPayer(receiptPayer(refund))
                .receiptPayerKey(receiptKey(refund))
                .transactionId(refund.getPaymentTransaction() == null ? null : refund.getPaymentTransaction().getId())
                .validUntil(ev == null ? null : ev.expires())
                .collectedByProxy(receipt != null ? receipt.proxy() : ev != null && !ev.payerKey().equals(ev.receiverKey()))
                .mandate(ev == null ? null : ev.mandate())
                .refundId(refund.getId())
                .refundVersion(refund.getVersion())
                .reservationId(refundReservation != null ? refundReservation.getId() : null)
                .reservationCode(refundReservation != null ? refundReservation.getReservationCode() : null)
                .amount(refund.getAmount())
                .expectedAmount(refund.getRequestedAmount() != null
                        ? refund.getRequestedAmount() : refund.getAmount())
                .refundCode(refund.getRefundCode())
                .status(refund.getStatus() != null ? refund.getStatus().name() : null)
                .canonicalStatus(refund.getStatus() != null
                        ? refund.getStatus().canonicalName() : null)
                .payoutReconciliationRequired(reconcile || (!entitled && refund.isRecipientLocked()))
                .mayReportUnknown(refund.isAwaitingBankConfirmation() && refund.getPayoutStartedAt() != null
                        && !refund.isManualFallbackOpen() && !bankReportedDebit && !refund.isPayoutReconciliationRequired()
                        && actor != null && (actor.getType() == UserType.ADMIN || ownsPayout(refund, actor)))
                .payoutStartedAt(refund.getPayoutStartedAt())
                .bankDebitReported(bankReportedDebit)
                .receiptDisputed(disputed ? Boolean.TRUE : null)
                .waitingForRecipientCorrection(waitingForCorrection)
                .correctionEmail(waitingForCorrection && refundReservation != null
                        ? noticeResends.currentCorrection(refundReservation.getId(), refund) : null)
                .canRequestRecipientCorrection(refundReservation != null && refund.canRequestRecipientCorrection() && !bankReportedDebit && !legacyHold)
                .recipientCorrectionUnderReview((refund.getRecipientCorrectionRequestedAt() != null && reconcile)
                        || (refund.getRecipientQrVersion() != null && refund.isPayoutReconciliationRequired() && bankReportedDebit))
                .payoutStartRequired(entitled && !refund.isWaitingForRecipientCorrection() && !reconcile && refund.getPayoutStartedAt() == null
                        && refund.isAwaitingBankConfirmation())
                .payoutHandledByAnotherOperator(refund.getPayoutStartedAt() != null && !ownsPayout(refund, actor))
                .otherScreen(refund.getPayoutStartedAt() != null && ownsPayout(refund, actor) && !pageAllowed)
                .refundQrCodeUrl(entitled && pageAllowed && !refund.isWaitingForRecipientCorrection() && !reconcile && refund.isAwaitingBankConfirmation() && !refund.isManualFallbackOpen()
                        && refund.getPayoutStartedAt() != null && ownsPayout(refund, actor)
                        ? buildRefundQrCodeUrl(refund, recipient) : null)
                .proofAssetId(refund.getProofAsset() != null ? refund.getProofAsset().getId() : null)
                .proofImageUrl(refund.getProofAsset() != null ? refund.getProofAsset().receiptPath() : null)
                .proofContentType(refund.getProofAsset() != null
                        ? refund.getProofAsset().getContentType() : null)
                .awaitingBankConfirmation(refund.isAwaitingBankConfirmation())
                .awaitingStaffConfirmation(refund.isAwaitingStaffConfirmation())
                .bankConfirmedAtUtc(refund.getCompletionProviderEvent() != null
                        ? refund.getCompletionProviderEvent().getProviderOccurredAtUtc() : null)
                .fallbackAvailableAtUtc(refund.getManualFallbackAvailableAtUtc())
                .fallbackAvailable(refund.isManualFallbackOpen())
                .fallbackOpened(refund.getManualFallbackOpenedAtUtc() != null)
                .fallbackOpenedBy(refund.getManualFallbackOpenedBy())
                .fallbackOpenedAtUtc(refund.getManualFallbackOpenedAtUtc())
                .fallbackReason(refund.getManualFallbackReason())
                .transferredAt(refund.getManualTransferredAt())
                .confirmedBy(refund.getManualTransferredBy())
                .completedAt(refund.getCompletedAt())
                .completionMethod(refund.getCompletionMethod() != null
                        ? refund.getCompletionMethod().name() : null)
                .bankReferenceCode(refund.getCompletionProviderEvent() != null
                        ? refund.getCompletionProviderEvent().getBankReferenceCode() : null);
        if (recipient != null) {
            details.recipientId(recipient.getId()).recipientVersion(recipient.getVersion())
                    .recipientStatus(recipient.getStatus())
                    .bankCode(VietQrBankCatalog.canonicalCode(recipient.getBankCode(), recipient.getBankName()))
                    .bankName(recipient.getBankName())
                    .accountNumber(refundDataCipher.decrypt(recipient.getAccountNumberCiphertext()))
                    .accountHolderName(refundDataCipher.decrypt(recipient.getAccountHolderCiphertext()))
                    .transferContent(CancellationPayee.applies(refund) && refund.getStatus() != RefundStatus.SUCCEEDED
                            && (!entitled || !pageAllowed || refund.getPayoutStartedAt() == null
                            || !ownsPayout(refund,actor) || reconcile || waitingForCorrection)
                            ? null : buildRefundTransferContent(refund, recipient));
        }
        var review = refund.cancellationAllocation() && !refund.requiresCashClaim()
                ? debitReview.view(refund, actor != null && actor.getType()==UserType.ADMIN) : null;
        if (review != null) details.debitReview(review).debitRevision(refund.getRecipientQrVersion());
        return details.build();
    }

    /**
     * Attaches a receipt to a bank refund. After settlement, a correction updates
     * the evidence and its audit trail in the same transaction.
     */
    @Transactional
    public PaymentRefundResponse attachManualTransferProof(
            String refundId,
            Long proofAssetId,
            User currentUser) {
        return attachManualTransferProof(refundId, proofAssetId, null, null, currentUser);
    }

    @Transactional
    public PaymentRefundResponse attachManualTransferProof(
            String refundId, Long proofAssetId, Long previousProofAssetId, String changeReason, User currentUser) {
        lockBankRefund(refundId);
        PaymentRefund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                        "Không tìm thấy yêu cầu hoàn tiền: " + refundId));
        var previous = refund.getProofAsset();
        requireReceiptStage(refund, currentUser);
        if (previous != null && Objects.equals(previous.getId(), proofAssetId)) {
            return PaymentRefundResponse.from(refund);
        }
        validateReceiptChange(refund, previousProofAssetId, changeReason, currentUser);
        var proofAsset = mediaAssetService.claimFinancialEvidence(
                proofAssetId, UploadFolder.REFUND_PROOFS, currentUser);
        if (!isReceiptImage(proofAsset.getContentType())) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Minh chứng phải là ảnh JPEG, PNG hoặc WebP");
        }
        refund.setProofAsset(proofAsset);
        if (refund.getStatus() == RefundStatus.SUCCEEDED) {
            // Both confirmed assets stay ACTIVE so earlier audit entries can still open their receipts.
            auditRefund(refund, ReservationAuditAction.REFUND,
                    previous == null ? "Bổ sung biên lai sau xác nhận hoàn tiền" : "Thay biên lai sau xác nhận hoàn tiền",
                    receiptSnapshot(previous), receiptSnapshot(proofAsset), Map.of("changeReason", changeReason.trim()));
        } else {
            refund.setMessage("Đã đính kèm biên lai, chờ xác nhận hoàn tất");
            if (previous != null) {
                // A draft receipt belongs to this refund alone. The ordinary cleanup job retires its bytes.
                previous.setStatus(MediaAssetStatus.ORPHANED);
                previous.setOrphanedAt(LocalDateTime.now());
            }
        }
        return PaymentRefundResponse.from(refundRepository.saveAndFlush(refund));
    }

    @Transactional(readOnly = true)
    public void checkProofUploadAllowed(String refundId, Long previousProofAssetId, String changeReason, User operator) {
        PaymentRefund refund = refundRepository.findById(refundId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
        requireReceiptStage(refund, operator);
        validateReceiptChange(refund, previousProofAssetId, changeReason, operator);
    }

    private void requireReceiptStage(PaymentRefund refund, User operator) {
        if (refund.getStatus() != RefundStatus.SUCCEEDED) requireUndisputedReceipt(refund);
        if (refund.isAwaitingBankConfirmation() && CancellationPayee.applies(refund)
                && (hasOutgoingEvidence(refund) || checkoutAmountChanged(refund)
                    || (refund.isPayoutReconciliationRequired() && !CancellationPayee.recordingExistingTransfer(refund))))
            throw changed("Cần đối soát giao dịch ngân hàng trước khi thay biên lai.");
        if (!CancellationPayee.recordingExistingTransfer(refund)) PayoutAuthority.require(refund);
        ensureManualBankTransfer(refund);
        requireRefundOperator(operator);
        if (refund.getStatus() == RefundStatus.SUCCEEDED) {
            requireRefundAdmin(operator);
        } else if (!refund.isAwaitingStaffConfirmation() && !refund.isManualFallbackOpen()) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ nhận ảnh sau khi đối chiếu được tiền ra hoặc quản trị viên mở xử lý sự cố");
        }
    }

    private void validateReceiptChange(PaymentRefund refund, Long previousId, String reason, User operator) {
        Long currentId = refund.getProofAsset() == null ? null : refund.getProofAsset().getId();
        if (currentId != null) requireRefundAdmin(operator);
        if (refund.getStatus() == RefundStatus.SUCCEEDED && (!hasText(reason) || reason.trim().length() > 500)) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Cần nhập lý do cập nhật biên lai sau xác nhận (tối đa 500 ký tự).");
        }
        if (!Objects.equals(previousId, currentId)) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE, "Biên lai đã thay đổi. Hãy mở lại hồ sơ và kiểm tra ảnh hiện tại.");
        }
    }

    private Map<String, ?> receiptSnapshot(MediaAsset asset) {
        return asset == null ? null : Map.of("proofAssetId", asset.getId(), "proofUrl", asset.receiptPath());
    }

    private boolean isReceiptImage(String mimeType) {
        return "image/jpeg".equals(mimeType) || "image/png".equals(mimeType) || "image/webp".equals(mimeType);
    }

    private void requireRefundOperator(User operator) {
        if (operator == null || (operator.getType() != UserType.STAFF && operator.getType() != UserType.ADMIN)) {
            throw new AccessDeniedException("Chỉ nhân viên hoặc quản trị viên được xác nhận hồ sơ hoàn tiền");
        }
    }

    private void requireRefundAdmin(User operator) {
        if (operator == null || operator.getType() != UserType.ADMIN) {
            throw new AccessDeniedException("Thao tác này yêu cầu quyền quản trị viên");
        }
    }

    @Transactional
    public PaymentRefundResponse completeCashAtCounter(
            String refundId,
            CashRefundCompleteRequest request,
            User currentUser) {
        requireRefundOperator(currentUser);
        lockRefundAggregate(refundId);
        PaymentRefund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                        "Không tìm thấy yêu cầu hoàn tiền: " + refundId));
        if (refund.getChannel() != RefundChannel.CASH_AT_COUNTER) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Yêu cầu hoàn này không dùng tiền mặt tại quầy");
        }
        currentUser = cashierShiftService.lockCashOperator(currentUser);
        if (refund.getStatus() == RefundStatus.SUCCEEDED) {
            if (!currentUser.getId().equals(refund.getCashClaimUserId())) {
                throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                        "Khoản hoàn đã được người khác xác nhận. Không giao thêm tiền.");
            }
            return operationalRefund(refund);
        }
        if (refund.getStatus() != RefundStatus.REQUESTED || !request.isConfirmed()
                || refund.isVoidedByRestoration() || refund.isPayoutReconciliationRequired()
                || refund.getCompletionProviderEvent() != null || refund.getActualRefundAmount() != null) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Khoản hoàn tiền mặt chưa được xác nhận hợp lệ");
        }

        if (refund.getPayoutStartedAt() == null) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Hãy nhận xử lý khoản hoàn trước khi giao tiền.");
        }
        if (request.getVersion() == null || !request.getVersion().equals(refund.getVersion()))
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE, "Phiếu giao tiền đã thay đổi. Hãy kiểm tra lại.");
        if (!currentUser.getId().equals(refund.getCashClaimUserId())) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE, "Nhân viên khác đang phụ trách khoản hoàn này.");
        }
        if (!samePage(refund, currentUser, request.getScreen()) ||
                (refund.getCashReadyAt() != null && Instant.now().isBefore(refund.getCashReadyAt()))
                || hasOutgoingEvidence(refund) || refund.getCashReportedAt() != null)
            throw changed("Phiếu đang cần đối soát hoặc đã đổi màn hình. Không giao thêm tiền.");
        PayoutAuthority.require(refund);
        if (!Objects.equals(cashierShiftService.requireFundedDrawer(currentUser, refund), refund.getCashClaimShiftId())) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE, "Ca giao tiền đã thay đổi. Hãy đối chiếu trước khi tiếp tục.");
        }
        checkRefundCapacity(refund);
        LocalDateTime refundedAt = request.getRefundedAt() != null
                ? request.getRefundedAt() : LocalDateTime.now(HOTEL_ZONE);
        if (refundedAt.isAfter(LocalDateTime.now(HOTEL_ZONE))) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Thời điểm giao tiền mặt không được nằm trong tương lai");
        }

        if (!PayoutAuthority.occurredUnderAuthority(refund, refundedAt.atZone(HOTEL_ZONE).toInstant()))
            throw changed("Thời điểm giao không khớp quyền giao. Đối chiếu lại chứng từ.");
        return postCash(refund, currentUser, refundedAt);
    }

    private PaymentRefundResponse postCash(PaymentRefund refund, User currentUser, LocalDateTime refundedAt) {
        refund.setManualTransferredBy(currentUser.getUsername());
        refund.setManualTransferredAt(refundedAt);
        refund.setManualTransferredAtUtc(refundedAt.atZone(HOTEL_ZONE).toInstant());
        refund.setResponseCode("CASH_CONFIRMED");
        refund.setTransactionStatus("00");
        refund = completeRefund(
                refund,
                RefundCompletionMethod.CASH_HANDOVER,
                "Nhân viên đã xác nhận hoàn tiền mặt tại quầy.",
                "Xác nhận đã giao tiền mặt " + refund.getAmount() + " VND trực tiếp cho khách");
        cashierShiftService.recordCashRefund(refund, currentUser);
        refundRepository.flush();
        return operationalRefund(refund);
    }

    boolean ownsPayout(PaymentRefund refund) {
        return ownsPayout(refund, authenticatedOperator());
    }

    private User authenticatedOperator() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof User user ? user : null;
    }

    private boolean ownsPayout(PaymentRefund refund, User actor) {
        return actor != null && actor.getId() != null
                && actor.getStatus() == com.hotel.backend.constant.UserStatus.ACTIVE
                && (actor.getType() == UserType.STAFF || actor.getType() == UserType.ADMIN)
                && actor.getId().equals(refund.getBankPayoutUserId());
    }

    private String buildRefundQrCodeUrl(PaymentRefund refund, RefundRecipient recipient) {
        String holder = VietQrBankCatalog.normalizeHolder(
                refundDataCipher.decrypt(recipient.getAccountHolderCiphertext()));
        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(sePayConfig.getQrBaseUrl())
                .queryParam("acc", refundDataCipher.decrypt(recipient.getAccountNumberCiphertext()))
                .queryParam("bank", VietQrBankCatalog.canonicalCode(recipient.getBankCode(), recipient.getBankName()))
                .queryParam("amount", refund.getAmount())
                .queryParam("des", buildRefundTransferContent(refund, recipient))
                .queryParam("template", safeQrTemplate(sePayConfig.getQrTemplate()))
                .queryParam("showinfo", true)
                .queryParam("fullacc", true);
        if (hasText(holder)) builder.queryParam("holder", holder);
        if (hasText(sePayConfig.getStoreName())) {
            builder.queryParam("store", VietQrBankCatalog.normalizeHolder(sePayConfig.getStoreName()));
        }
        return builder.build().encode().toUriString();
    }

    private String buildRefundTransferContent(PaymentRefund refund, RefundRecipient recipient) {
        String source = hasText(refund.getRefundCode())
                ? refund.getRefundCode() : refund.getId();
        String uniqueCode = source == null ? "REFUND" : source
                .replaceAll("[^A-Za-z0-9]", "")
                .toUpperCase(java.util.Locale.ROOT);
        String refundContent = "HOAN " + uniqueCode;
        if (refund.getRecipientQrVersion() != null) refundContent += " TK" + refund.getRecipientQrVersion();
        return "ICB".equals(VietQrBankCatalog.canonicalCode(recipient.getBankCode(), recipient.getBankName()))
                ? "SEVQR " + refundContent : refundContent;
    }

    private String safeQrTemplate(String value) {
        if (!hasText(value)) return "compact";
        String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
        return List.of("compact", "qronly", "standee").contains(normalized)
                ? normalized : "compact";
    }

    private RefundChannel normalizeRefundChannel(RefundChannel channel) {
        RefundChannel normalized = channel != null ? channel : RefundChannel.MANUAL_BANK_TRANSFER;
        if (!List.of(RefundChannel.MANUAL_BANK_TRANSFER, RefundChannel.CASH_AT_COUNTER)
                .contains(normalized)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ hỗ trợ hoàn tiền mặt tại quầy hoặc QR/chuyển khoản ngân hàng");
        }
        return normalized;
    }

    @Transactional
    public void holdRecipientCorrectionForMismatchedDebit(String refundId) {
        lockRefundAggregate(refundId);
        refundRepository.findByIdForUpdate(refundId).ifPresent(this::holdRecipientCorrectionForDebit);
    }

    void recordCancellationReopen(PaymentRefund refund, Long version, User user) {
        requireRefundAdmin(user);
        User actor = cashierShiftService.lockCashOperator(user);
        requireRefundAdmin(actor);
        checkRecipientBinding(refund);
        requireRecipient(refund);
        checkRefundCapacity(refund);
        debitReview.reopen(refund, version, actor);
    }

    @Transactional
    public PaymentRefundResponse reviewDebit(String id, ReviewBankDebitRequest req, User user) {
        requireRefundAdmin(user);
        // Webhooks already hold the event before locking the reservation.
        var code = refundRepository.findCode(id).orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
        bankEvents.lockMovements(code);
        lockRefundAggregate(id);
        var r = refundRepository.findByIdForUpdate(id).orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
        var actor = cashierShiftService.lockCashOperator(user);
        requireRefundAdmin(actor);
        boolean paid = r.getStatus()==RefundStatus.SUCCEEDED;
        if (req.finding()==BANK_DELAY || req.finding()==NOT_DEBITED || req.finding()==RETURNED) {
            checkRecipientBinding(r);
            requireRecipient(r);
            if (!paid) checkRefundCapacity(r);
        }
        var old = r.getStatus();
        var event = debitReview.apply(r,req,actor);
        if (req.finding()==BANK_DELAY) {
            r.setCompletionProviderEvent(event);
            r.setProviderRefundTxnId(hasText(event.getProviderTxnId()) ? event.getProviderTxnId() : event.getProviderEventId());
            if (!paid) {
                Instant bankTime = event.getProviderOccurredAtUtc();
                r.setManualTransferredAtUtc(bankTime);
                r.setManualTransferredAt(LocalDateTime.ofInstant(bankTime,HOTEL_ZONE));
                r.setManualTransferredBy(r.getPayoutStartedBy());
                r.setTransactionStatus("00");
                r.setResponseCode("SEPAY_OUT_REVIEWED");
                completeRefund(r,RefundCompletionMethod.SEPAY_WEBHOOK,
                        "Quản lý đã xác minh khách nhận đủ tiền qua ngân hàng",
                        "Ghi nhận giao dịch gốc theo kết quả ngân hàng, không chuyển thêm");
            }
        } else if (req.finding()==NOT_DEBITED || req.finding()==RETURNED) {
            r.setStatus(RefundStatus.FAILED);
            r.setNoPayoutVerifiedAt(Instant.now());
            // The decision retains the original start, operator and evidence.
            r.setPayoutStartedAt(null);
            r.setBankPayoutUserId(null);
            if (r.getPayoutEvidence()!=null) r.setPayoutEvidence(r.getPayoutEvidence().withUncertainReport(null));
            r.setCashScreenHash(null);
            r.setPayoutReconciliationRequired(false);
            r.setMessage("Đã xác minh khách chưa nhận tiền. Chỉ quản lý được mở lại.");
        } else if (!paid) {
            r.setPayoutReconciliationRequired(true);
        }
        refundRepository.saveAndFlush(r);
        auditRefund(r, ReservationAuditAction.REFUND, "Đối soát báo nợ cọc hủy · "+req.finding(),
                Map.of("status",old),Map.of("status",r.getStatus(),"paid",r.disbursedAmount()),
                Map.of("event",event.getId(),"operator",actor.getId(),"decision",req.finding(),
                        "amount",r.getAmount(),"version",req.version(),"sequence",r.getDebitReviewSequence()));
        return operationalRefund(r);
    }

    // A late notification can settle the original instruction, never a later transfer.
    // A reconciliation hold without this operator timestamp is not permission to settle.
    private static boolean precedesReport(Instant time, Instant stop) {
        // Provider timestamps persist to microseconds, while the JSON report keeps
        // nanoseconds. Rounding an equal timestamp down must never make it earlier.
        return time != null && stop != null && time.isBefore(stop.truncatedTo(java.time.temporal.ChronoUnit.MICROS));
    }

    private static boolean outsideReportedWindow(PaymentRefund refund, Instant occurredAt) {
        if (!refund.isPayoutReconciliationRequired() || !CancellationPayee.applies(refund)) return false;
        var evidence = refund.getPayoutEvidence();
        var cancellation = evidence == null ? null : evidence.cancellation();
        var stop = cancellation == null ? null : cancellation.uncertainAt();
        return !precedesReport(occurredAt, stop);
    }

    private static boolean ambiguousReportedSecond(PaymentRefund refund, PaymentProviderEvent event) {
        if (!refund.cancellationAllocation() || !refund.isPayoutReconciliationRequired()) return false;
        var evidence = refund.getPayoutEvidence();
        var stop = evidence == null || evidence.cancellation()==null ? null : evidence.cancellation().uncertainAt();
        var occurred = event.getProviderOccurredAtUtc();
        var received = event.getReceivedAtUtc();
        // A whole-second timestamp alone cannot order two actions within that second.
        return stop!=null && occurred!=null && occurred.getNano()==0 &&
                occurred.getEpochSecond()==stop.getEpochSecond() && !precedesReport(received, stop);
    }

    private static void flagPayoutReview(PaymentRefund refund) {
        // A paused request for bank details must return to the desk if a debit is reported.
        if (refund.getStatus() == RefundStatus.AWAITING_CUSTOMER_INFO
                && (refund.getCancellationId() != null || CancellationPayee.applies(refund)))
            refund.setRecipientContactPaused(false);
        // Keep the original cutoff for review. The linked event independently blocks
        // receipt confirmation, issuing another QR and verifying the payment as unpaid.
        refund.setPayoutReconciliationRequired(true);
    }

    private void holdRecipientCorrectionForDebit(PaymentRefund refund) {
        if ((PayoutAuthority.required(refund) && refund.getStatus() != RefundStatus.SUCCEEDED)
                || (refund.getStatus() == RefundStatus.AWAITING_CUSTOMER_INFO && refund.getCancellationId() != null)
                || (refund.isAwaitingBankConfirmation() && (refund.getRecipientCorrectionRequestedAt() != null
                    || refund.getRecipientQrVersion() != null))) {
            flagPayoutReview(refund);
        }
    }

    private boolean needsRecipientDebitReview(PaymentRefund refund, String bankMemo) {
        if (refund.getRecipientCorrectionRequestedAt() != null) return true;
        if (refund.getRecipientQrVersion() == null) return false;
        if (bankEvents.hasDebitEvidence(
                refund.getRefundCode(), List.of(PaymentProviderEventStatus.REVIEW_REQUIRED))) return true;
        String expected = "(?i)(?<![A-Z0-9])" + Pattern.quote(refund.getRefundCode())
                + "[^A-Z0-9]*TK" + refund.getRecipientQrVersion() + "(?![A-Z0-9])";
        return bankMemo == null || !Pattern.compile(expected).matcher(bankMemo).find();
    }

    @Transactional
    public PaymentRefundResponse recordSePayOutgoing(
            String refundId,
            PaymentProviderEvent event,
            long transferredAmount) {
        return recordSePayOutgoing(refundId, event, transferredAmount, null);
    }

    @Transactional
    public PaymentRefundResponse recordSePayOutgoing(
            String refundId, PaymentProviderEvent event, long transferredAmount, String bankMemo) {
        lockRefundAggregate(refundId);
        PaymentRefund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                        "Không tìm thấy yêu cầu hoàn tiền: " + refundId));
        ensureManualBankTransfer(refund);
        if (refund.getCompletionProviderEvent() != null) {
            if (!sameEvent(refund.getCompletionProviderEvent(), event)) return null;
            if (refund.getStatus() == RefundStatus.SUCCEEDED) return PaymentRefundResponse.from(refund);
        }
        if (event == null
                || event.getProvider() != PaymentProvider.SEPAY || !"out".equalsIgnoreCase(event.getTransferType())
                || event.getProviderOccurredAtUtc() == null || !java.util.Objects.equals(event.getAmount(), transferredAmount)) {
            return null;
        }
        long expectedAmount = refund.getRequestedAmount() != null
                ? refund.getRequestedAmount() : refund.getAmount();
        if (transferredAmount != expectedAmount || disputedReceipt(refund, event)
                || !java.util.Objects.equals(refund.getRefundCode(), event.getPaymentCode())) {
            return null;
        }
        if (refund.cancellationAllocation() && refund.getStatus()!=RefundStatus.SUCCEEDED &&
                (!bankEvents.pendingReturns(refund.getRefundCode()).isEmpty() ||
                 bankEvents.cancellationDebits(refund.getRefundCode()).stream()
                         .anyMatch(other -> !other.getId().equals(event.getId())))) {
            flagPayoutReview(refund);
            return null;
        }
        if (refund.cancellationAllocation() && event.getRefundAttempt()!=null &&
                !event.getRefundAttempt().equals(refund.getRefundCode()+" TK"+refund.getRecipientQrVersion())) {
            holdRecipientCorrectionForDebit(refund);
            return null;
        }
        boolean paidAtDesk = refund.getStatus() == RefundStatus.SUCCEEDED
                && refund.getCompletionMethod() == RefundCompletionMethod.MANUAL_FALLBACK
                && refund.getProofAsset() != null && refund.getManualTransferredAtUtc() != null
                && java.util.Objects.equals(refund.getActualRefundAmount(), transferredAmount);
        if (paidAtDesk && CancellationPayee.applies(refund) && refund.getPayoutEvidence() != null
                && (!PayoutAuthority.occurredUnderAuthority(refund,event.getProviderOccurredAtUtc())
                    || refund.getManualTransferredAtUtc().getEpochSecond() != event.getProviderOccurredAtUtc().getEpochSecond()))
            return null; // A delayed notification must match the transfer time on the receipt, to provider precision.
        // The provider event remains in the reconciliation queue, never assume that
        // an outgoing amount alone proves who received an unverified refund.
        if (!paidAtDesk && PayoutAuthority.required(refund)
                && (!PayoutAuthority.occurredUnderAuthority(refund, event.getProviderOccurredAtUtc())
                || refund.getBankPayoutUserId() == null || refund.getRecipientQrVersion() == null
                || outsideReportedWindow(refund, event.getProviderOccurredAtUtc())
                        || ambiguousReportedSecond(refund,event)
                || (refund.isPayoutReconciliationRequired() && !refund.isAwaitingBankConfirmation()))) {
            flagPayoutReview(refund);
            return null;
        }
        if (!paidAtDesk && !refund.isAwaitingBankConfirmation() && !refund.isAwaitingStaffConfirmation()) {
            holdRecipientCorrectionForDebit(refund);
            return null;
        }
        if (refund.getCompletionProviderEvent() == null && needsRecipientDebitReview(refund, bankMemo)) {
            holdRecipientCorrectionForDebit(refund);
            return null;
        }
        refund.setPayoutReconciliationRequired(false);
        refund.setCompletionProviderEvent(event);
        refund.setProviderRefundTxnId(hasText(event.getProviderTxnId())
                ? event.getProviderTxnId() : event.getProviderEventId());
        if (paidAtDesk) {
            // The desk already posted this refund. Keep its receipt, actor, and completion time.
            refund = refundRepository.save(refund);
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("refundCode", refund.getRefundCode());
            detail.put("refundAmount", transferredAmount);
            detail.put("bankConfirmedAt", event.getProviderOccurredAtUtc());
            detail.put("bankReferenceCode", event.getBankReferenceCode());
            auditRefund(refund, ReservationAuditAction.REFUND,
                    "Đã đối chiếu giao dịch SePay " + event.getProviderEventId() + " với khoản đã hoàn theo biên lai",
                    null, null, detail);
            return PaymentRefundResponse.from(refund);
        }
        Instant bankTime = event.getProviderOccurredAtUtc();
        refund.setManualTransferredAtUtc(bankTime);
        refund.setManualTransferredAt(LocalDateTime.ofInstant(bankTime, HOTEL_ZONE));
        refund.setResponseCode("SEPAY_OUT_MATCHED");
        refund.setTransactionStatus("00");
        return operationalRefund(completeRefund(refund, RefundCompletionMethod.SEPAY_WEBHOOK,
                "Đã hoàn tiền qua ngân hàng",
                "SePay xác nhận giao dịch " + event.getProviderEventId() + " đúng mã hoàn và số tiền "
                        + transferredAmount + " VND"));
    }

    @Transactional
    public PaymentRefundResponse openManualFallback(
            String refundId,
            ManualRefundFallbackOpenRequest request,
            User currentUser) {
        requireRefundAdmin(currentUser);
        if (request == null || !hasText(request.getReason())) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Cần ghi lý do mở xác nhận dự phòng");
        }
        lockBankRefund(refundId);
        PaymentRefund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                        "Không tìm thấy yêu cầu hoàn tiền: " + refundId));
        ensureManualBankTransfer(refund);
        requireRecipient(refund);
        // A receipt may surface after expiry. Opening the evidence form grants no transfer permit.
        requireUndisputedReceipt(refund);
        boolean historical = CancellationPayee.recordingExistingTransfer(refund);
        if (!historical) PayoutAuthority.require(refund);
        if (historical && !Objects.equals(request.getRefundVersion(),refund.getVersion()))
            throw changed("Kiểm tra lại phiên bản lệnh chuyển trước khi đối soát biên lai.");
        if (PayoutAuthority.required(refund) && (refund.getPayoutStartedAt() == null
                || (historical ? hasOutgoingEvidence(refund) || checkoutAmountChanged(refund)
                               : requiresBankReconciliation(refund))))
            throw PayoutAuthority.invalid("Kiểm tra lệnh chi đã xác minh trước khi mở dự phòng.");
        if (bankEvents.legacyPayoutHold(refund)) throw new AppException(ErrorCode.INVALID_REQUEST,
                "Cần đối soát giao dịch tiền ra cũ trước khi mở xác nhận dự phòng.");
        if (refund.getRecipientCorrectionRequestedAt() != null
                || (refund.getRecipientQrVersion() != null && refund.isPayoutReconciliationRequired() && hasOutgoingEvidence(refund)))
            throw new AppException(ErrorCode.INVALID_REQUEST,
                "Tài khoản đã được báo sai. Chưa thể xác nhận hoàn tiền.");
        if (!refund.isAwaitingBankConfirmation()) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ refund đang chờ SePay mới được mở fallback thủ công");
        }
        if (refund.isManualFallbackOpen()) {
            return PaymentRefundResponse.from(refund);
        }
        if (request.getRefundVersion() != null && !request.getRefundVersion().equals(refund.getVersion())) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE, "Khoản hoàn đã thay đổi. Hãy kiểm tra lại người nhận.");
        }
        String operator = currentUser.getUsername();
        refund.setManualFallbackOpenedAtUtc(Instant.now());
        refund.setManualFallbackOpenedBy(hasText(operator) ? operator : "admin");
        refund.setManualFallbackReason(request.getReason().trim());
        refund.setMessage("Admin đã mở xác nhận thủ công; refund vẫn chờ hoàn tất");
        // The return-to-QR command checks the version in this response.
        refund = refundRepository.saveAndFlush(refund);
        auditRefund(refund, ReservationAuditAction.REFUND,
                "Mở fallback xác nhận thủ công: " + request.getReason().trim());
        return PaymentRefundResponse.from(refund);
    }

    @Transactional
    public PaymentRefundResponse returnToQr(String refundId, RefundQrReturnRequest request, User operator) {
        requireRefundOperator(operator);
        boolean admin = operator.getType() == UserType.ADMIN;
        if (!admin && request.getTransferState() != RefundQrReturnRequest.TransferState.SENT_OR_UNKNOWN)
            throw new AccessDeniedException("Chỉ admin được mở lại mã QR");
        lockBankRefund(refundId);
        PaymentRefund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
        ensureManualBankTransfer(refund);
        if (refund.getStatus() == RefundStatus.SUCCEEDED) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                    "Khoản hoàn đã hoàn tất. Bạn có thể xem kết quả trong hồ sơ hoàn tiền.");
        }
        boolean leavingFallback = refund.isManualFallbackOpen();
        if (!admin && (leavingFallback || !ownsPayout(refund, operator)))
            throw new AccessDeniedException("Chỉ người thực hiện lệnh chuyển được ghi nhận trạng thái này");
        boolean verifyStandalone = request.getTransferState() == RefundQrReturnRequest.TransferState.VERIFIED_UNPAID;
        if (!refund.isAwaitingBankConfirmation() || (!leavingFallback && !verifyStandalone
                && request.getTransferState() != RefundQrReturnRequest.TransferState.SENT_OR_UNKNOWN)
                || !Objects.equals(refund.getVersion(), request.getRefundVersion())) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                    "Khoản hoàn đã thay đổi. Hãy kiểm tra trạng thái mới nhất.");
        }
        // The fallback-open time may be the only remaining evidence of when
        // this payout started. Check it before any return-to-QR path clears it.
        if (leavingFallback || verifyStandalone) requireUndisputedReceipt(refund);
        if (bankEvents.legacyPayoutHold(refund)) throw new AppException(ErrorCode.INVALID_REQUEST,
                "Cần đối soát giao dịch tiền ra cũ trước khi quay lại mã chuyển khoản.");
        if (request.getTransferState() != RefundQrReturnRequest.TransferState.SENT_OR_UNKNOWN)
            PayoutAuthority.require(refund);
        if (verifyStandalone) {
            if (leavingFallback || !refund.isPayoutReconciliationRequired() || !hasText(request.getEvidence())
                    || refundRepository.findAggregateReservationId(refundId).isPresent()
                    || hasOutgoingEvidence(refund) || refund.getManualTransferredAtUtc() != null
                    || refund.getProviderRefundTxnId() != null || refund.disbursedAmount() > 0)
                throw new AppException(ErrorCode.INVALID_REQUEST, "Cần xác minh khoản chưa chi và đối chiếu các sự kiện ngân hàng.");
            refund.setPayoutReconciliationRequired(false);
            refund.setPayoutStartedAt(null);
            refund.setPayoutStartedBy(null);
            refund.setBankPayoutUserId(null);
            String message = "Đã đối soát khoản chưa gắn đơn và xác minh chưa chi. " + request.getEvidence().trim();
            refund.setMessage("Đã xác minh chưa chi, có thể bắt đầu lại khoản chuyển.");
            refundRepository.saveAndFlush(refund);
            auditRefund(refund, ReservationAuditAction.REFUND, message);
            return PaymentRefundResponse.from(refund);
        }
        refund.setManualFallbackOpenedAtUtc(null);
        refund.setManualFallbackOpenedBy(null);
        refund.setManualFallbackReason(null);
        boolean notSent = request.getTransferState() == RefundQrReturnRequest.TransferState.NOT_SENT;
        boolean anotherOperator = refund.getPayoutStartedAt() != null
                && !ownsPayout(refund, operator);
        boolean reconcile = !notSent || anotherOperator || requiresBankReconciliation(refund);
        // Ingestion commits before matching. A queued debit still needs the operator's
        // cutoff. The debit itself blocks manual confirmation until it is reconciled.
        if (CancellationPayee.applies(refund) && !notSent && !refund.isPayoutReconciliationRequired()
                && refund.getBankPayoutUserId() != null
                && PayoutAuthority.validAt(refund,refund.getPayoutStartedAt()))
            refund.setPayoutEvidence(refund.getPayoutEvidence().withUncertainReport(Instant.now()));
        refund.setPayoutReconciliationRequired(reconcile);
        String message = reconcile ? "Đã về mục QR, đang đối soát lệnh chuyển. Tạm khóa mã chuyển khoản."
                : "Đã xác nhận chưa gửi lệnh chuyển và quay lại mục QR.";
        refund.setMessage(message);
        refundRepository.saveAndFlush(refund);
        var evidence = refund.getPayoutEvidence();
        var stop = evidence == null || evidence.cancellation() == null ? null : evidence.cancellation().uncertainAt();
        if (stop == null) auditRefund(refund, ReservationAuditAction.REFUND, message);
        else auditRefund(refund, ReservationAuditAction.REFUND, message, null, null, Map.of("uncertainAt", stop));
        return PaymentRefundResponse.from(refund);
    }

    @Transactional
    public PaymentRefundResponse completeBankConfirmedRefund(
            String refundId, BankRefundConfirmationRequest request, User operator) {
        requireRefundOperator(operator);
        return finishBankRefund(refundId, request, operator, null);
    }

    @Transactional
    public PaymentRefundResponse completeManualTransfer(
            String refundId, ManualRefundCompleteRequest request, User operator) {
        requireRefundOperator(operator);
        if (!hasText(request.getFallbackReason())) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Cần ghi lý do xác nhận thủ công");
        }
        return finishBankRefund(refundId, request, operator, request.getFallbackReason().trim());
    }

    private PaymentRefundResponse finishBankRefund(
            String refundId, BankRefundConfirmationRequest request, User operator, String fallbackReason) {
        lockBankRefund(refundId);
        PaymentRefund refund = refundRepository.findByIdForUpdate(refundId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
        ensureManualBankTransfer(refund);
        boolean fallback = fallbackReason != null;
        RefundCompletionMethod method = fallback
                ? RefundCompletionMethod.MANUAL_FALLBACK : RefundCompletionMethod.SEPAY_WEBHOOK;
        if (refund.getStatus() == RefundStatus.SUCCEEDED && refund.getCompletionMethod() == method) {
            return PaymentRefundResponse.from(refund);
        }
        // Keep the lock until completion. Only the existing transfer can be recorded.
        requireUndisputedReceipt(refund);
        boolean historical = CancellationPayee.recordingExistingTransfer(refund);
        if (!historical) PayoutAuthority.require(refund);
        if (fallback && CancellationPayee.applies(refund) && (hasOutgoingEvidence(refund) || checkoutAmountChanged(refund)))
            throw changed("Có giao dịch hoặc thay đổi cần đối soát. Không xác nhận lại.");
        if (PayoutAuthority.required(refund) && (refund.getPayoutStartedAt() == null
                || (refund.isPayoutReconciliationRequired() && !historical) || request.getRefundVersion() == null))
            throw PayoutAuthority.invalid("Kiểm tra lệnh chi và phiên bản trước khi xác nhận.");
        if (fallback && bankEvents.legacyPayoutHold(refund)) throw new AppException(ErrorCode.INVALID_REQUEST,
                "Cần đối soát giao dịch tiền ra cũ trước khi xác nhận hoàn thủ công.");
        if (fallback ? !refund.isManualFallbackOpen() : !refund.isAwaitingStaffConfirmation()) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                    "Trạng thái khoản hoàn đã thay đổi hoặc chưa đủ điều kiện xác nhận. Vui lòng tải lại.");
        }
        if (request.getRefundVersion() != null && !request.getRefundVersion().equals(refund.getVersion())) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE, "Khoản hoàn đã thay đổi. Hãy đối chiếu lại biên lai.");
        }
        RefundRecipient recipient = requireRecipient(refund);
        if (!recipient.getId().equals(request.getRecipientId())
                || !java.util.Objects.equals(recipient.getVersion(), request.getRecipientVersion())) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE,
                    "Thông tin tài khoản nhận hoàn đã thay đổi. Vui lòng đối chiếu lại.");
        }
        LocalDateTime transferredAt = request.getTransferredAt();
        if (transferredAt == null || transferredAt.isAfter(LocalDateTime.now(HOTEL_ZONE))) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Cần nhập thời điểm chuyển hợp lệ theo giờ Việt Nam");
        }
        if (PayoutAuthority.required(refund)
                && !PayoutAuthority.occurredUnderAuthority(refund, transferredAt.atZone(HOTEL_ZONE).toInstant()))
            throw changed("Giờ chuyển trên chứng từ không phù hợp với quyền nhận. Vui lòng đối soát.");
        if (historical && outsideReportedWindow(refund, transferredAt.atZone(HOTEL_ZONE).toInstant()))
            throw changed("Chứng từ phải ghi nhận giao dịch trước khi dừng lệnh. Cần đối soát ngân hàng.");
        var proof = refund.getProofAsset();
        if (proof == null || !isReceiptImage(proof.getContentType()) || request.getProofAssetId() == null
                || !java.util.Objects.equals(proof.getId(), request.getProofAssetId())) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Cần đính kèm đúng ảnh biên lai của khoản hoàn");
        }
        refund.setManualTransferredBy(operator.getUsername());
        refund.setManualTransferredAt(transferredAt);
        refund.setManualTransferredAtUtc(transferredAt.atZone(HOTEL_ZONE).toInstant());
        refund.setResponseCode(fallback ? "MANUAL_FALLBACK" : "SEPAY_OUT_MATCHED");
        refund.setTransactionStatus("00");
        verifyRecipient(recipient, operator.getUsername());
        String audit = "Xác nhận bởi " + operator.getUsername() + ", ảnh biên lai #" + proof.getId();
        return operationalRefund(completeRefund(refund, method,
                fallback ? "Đã xác nhận hoàn tiền theo chứng từ" : "Đã hoàn tất khoản hoàn ngân hàng",
                fallback ? audit + ", lý do dự phòng: " + fallbackReason : audit + ", đã khớp giao dịch SePay"));
    }

    @Transactional(readOnly = true)
    public List<PaymentRefundResponse> getOperationalQueue() {
        return refundRepository.findOperationalQueue(
                        EnumSet.of(RefundStatus.AWAITING_CUSTOMER_INFO,
                                RefundStatus.READY_FOR_MANUAL_TRANSFER,
                                RefundStatus.REQUESTED, RefundStatus.PROCESSING,
                                RefundStatus.FAILED, RefundStatus.MANUAL_REVIEW))
                .stream().map(this::operationalRefund).toList();
    }

    @Transactional(readOnly = true)
    public PaymentRefundResponse getById(String refundId) {
        return refundRepository.findById(refundId)
                .map(this::operationalRefund)
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy yêu cầu hoàn tiền"));
    }

    @Transactional(readOnly = true)
    public ReservationResponse applyReservationRefundSummary(ReservationResponse response) {
        return refundSummaryEnricher.apply(response);
    }

    public ReservationResponse applyReservationRefundSummary(
            ReservationResponse response,
            List<PaymentRefund> refunds,
            List<PaymentTransaction> payments,
            List<RefundRecipient> recipients) {
        return refundSummaryEnricher.apply(
                response, refunds, payments, recipients);
    }

    // One read for the complete invoice. The payment's SUCCESS state is not a refund outcome.
    @Transactional(readOnly = true)
    public Map<String, RefundLedgerCalculator.RefundSummary> receiptSummaries(Long reservationId) {
        return refundRepository.findByReservationId(reservationId).stream()
                .filter(row -> row.getPaymentTransaction() != null && row.getStatus() != RefundStatus.CANCELLED)
                .collect(java.util.stream.Collectors.groupingBy(row -> row.getPaymentTransaction().getId(),
                        java.util.stream.Collectors.collectingAndThen(java.util.stream.Collectors.toList(),
                                list -> ledgerCalculator.summarize(list, RESERVED_STATUSES))));
    }

    @Transactional(readOnly = true)
    public PaymentRefundSummary getPaymentRefundSummary(String paymentTransactionId) {
        List<PaymentRefund> refunds = refundRepository.findByPaymentTransactionId(paymentTransactionId);
        if (refunds.isEmpty()) return PaymentRefundSummary.empty();
        RefundLedgerCalculator.RefundSummary summary =
                ledgerCalculator.summarize(refunds, RESERVED_STATUSES);
        return new PaymentRefundSummary(
                summary.completedAmount(),
                summary.outstandingAmount(),
                summary.latestChannel(),
                summary.latestStatus());
    }

    @Transactional(readOnly = true)
    public long getNetPaidAmount(Long reservationId) {
        return getNetPaidAmount(
                transactionRepository.findByReservationId(reservationId),
                refundRepository.findByReservationId(reservationId));
    }

    // Equal balances can belong to different tenders. An unpaid, cancelled QR leaves the quote intact.
    static String paymentRevision(List<PaymentTransaction> payments, List<PaymentRefund> refunds) {
        var entries = new java.util.ArrayList<String>(payments.size() + refunds.size());
        payments.stream().filter(row -> row.getStatus() != PaymentStatus.CANCELLED)
                .forEach(row -> entries.add("P:" + row.getId() + ":" + row.getVersion() + ":" + row.getStatus()));
        refunds.forEach(row -> entries.add("R:" + row.getId() + ":" + row.getVersion() + ":" + row.getStatus()));
        entries.sort(String::compareTo);
        return java.util.UUID.nameUUIDFromBytes(String.join("\n", entries)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    // Room folios keep their original ledger fingerprint. A checkout quote also
    // identifies its stay, including when there are no payment rows yet.
    private static String checkoutRevision(Long id, String ledger) {
        return java.util.UUID.nameUUIDFromBytes(("checkout:" + id + ":" + ledger)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    String revisionBeforeQr(PaymentTransaction intent) {
        return checkoutRevision(intent.getReservation().getId(), ledgerBeforeQr(intent));
    }

    boolean hasCurrentQrRevision(PaymentTransaction intent) {
        String before = ledgerBeforeQr(intent);
        // Only an already persisted QR can carry the pre-upgrade fingerprint.
        // A new confirmation must always present a reservation-bound quote.
        return before.equals(intent.getConfirmedRevision())
                || checkoutRevision(intent.getReservation().getId(), before).equals(intent.getConfirmedRevision());
    }

    private String ledgerBeforeQr(PaymentTransaction intent) {
        Long id = intent.getReservation().getId();
        var previous = transactionRepository.findByReservationId(id).stream()
                .filter(row -> !intent.getId().equals(row.getId())).toList();
        return paymentRevision(previous, refundRepository.findByReservationId(id));
    }

    public record CheckoutFunds(long paid, long reserved, long uncovered, String revision,
                                Long pendingWholeStayAmount, boolean qrMismatch) {
        public CheckoutFunds(long paid, long reserved, long uncovered, String revision) {
            this(paid, reserved, uncovered, revision, null, false);
        }

        public boolean blocked() { return reserved > 0 || uncovered > 0; }
    }

    /** Snapshot of the same payment and refund rows for quoting and validating a collection. */
    @Transactional(readOnly = true)
    public CheckoutFunds checkoutFunds(Long reservationId) {
        return checkoutFunds(reservationId, refundRepository.findByReservationId(reservationId));
    }

    CheckoutFunds checkoutFunds(Long reservationId, List<PaymentRefund> refunds) {
        var payments = transactionRepository.findByReservationId(reservationId);
        Long pending = payments.stream()
                .filter(p -> p.getCollectionIntent() != null && p.getStatus() == PaymentStatus.PENDING && p.hasLiveExpiry())
                .map(PaymentTransaction::effectiveExpectedAmount).findFirst().orElse(null);
        boolean mismatch = payments.stream().filter(p -> Boolean.FALSE.equals(p.wholeStayQrMatched()))
                .anyMatch(p -> value(p.getRefundRequiredAmount()) > refunds.stream()
                        .filter(r -> r.getStatus() == RefundStatus.SUCCEEDED
                                && REQUIRED_OBLIGATION_SOURCES.contains(r.getSourceType())
                                && r.getPaymentTransaction() != null
                                && p.getId().equals(r.getPaymentTransaction().getId()))
                        .mapToLong(r -> value(r.getAmount())).sum());
        return new CheckoutFunds(getNetPaidAmount(payments, refunds),
                ledgerCalculator.getOutstandingReservedRefundAmount(refunds, RESERVED_STATUSES),
                uncovered(payments, refunds), checkoutRevision(reservationId, paymentRevision(payments, refunds)),
                pending, mismatch);
    }

    public long getNetPaidAmount(
            List<PaymentTransaction> paymentRows,
            List<PaymentRefund> refundRows) {
        List<PaymentTransaction> payments = (paymentRows == null
                ? List.<PaymentTransaction>of()
                : paymentRows).stream()
                .filter(payment -> List.of(PaymentStatus.SUCCESS, PaymentStatus.REFUND_PENDING,
                        PaymentStatus.REFUNDED).contains(payment.getStatus()))
                .toList();
        List<PaymentRefund> refunds = refundRows == null
                ? List.of() : refundRows;
        return ledgerCalculator.getNetPaidAmount(payments, refunds, NET_DEDUCTED_STATUSES);
    }

    /**
     * Tổng số tiền đã được giữ chỗ trong ledger hoàn nhưng nhà cung cấp/staff
     * chưa xác nhận hoàn xong. Dùng để thao tác lặp không tạo refund thứ hai.
     */
    @Transactional(readOnly = true)
    public long getOutstandingReservedRefundAmount(Long reservationId) {
        return ledgerCalculator.getOutstandingReservedRefundAmount(
                refundRepository.findByReservationId(reservationId),
                RESERVED_STATUSES);
    }

    void syncLegacyPaymentState(PaymentTransaction payment) {
        if (payment == null || payment.getId() == null) return;
        List<PaymentRefund> refunds = refundRepository.findByPaymentTransactionId(payment.getId());
        long tracked = refunds.stream()
                .filter(refund -> RESERVED_STATUSES.contains(refund.getStatus()))
                .mapToLong(refund -> value(refund.getAmount()))
                .sum();
        boolean pending = refunds.stream().anyMatch(refund ->
                refund.getStatus() == RefundStatus.AWAITING_CUSTOMER_INFO
                        || refund.getStatus() == RefundStatus.READY_FOR_MANUAL_TRANSFER
                        || refund.getStatus() == RefundStatus.REQUESTED
                        || refund.getStatus() == RefundStatus.PROCESSING
                        || refund.getStatus() == RefundStatus.FAILED
                        || refund.getStatus() == RefundStatus.MANUAL_REVIEW);
        long succeededAmount = refunds.stream()
                .filter(refund -> refund.getStatus() == RefundStatus.SUCCEEDED)
                .mapToLong(refund -> value(refund.getAmount()))
                .sum();
        boolean fullyRefunded = value(payment.getAmount()) > 0L
                && succeededAmount >= value(payment.getAmount());

        payment.setRefundAmount(tracked > 0L ? tracked : null);
        refunds.stream().max(Comparator.comparing(PaymentRefund::getUpdatedAt,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .ifPresent(latest -> {
                    payment.setRefundProvider(latest.getProvider());
                    payment.setRefundTxnId(latest.getProviderRefundTxnId());
                });
        // New allocation rows keep the canonical payment status SUCCESS even
        // while an unaccepted/overpayment refund is pending. Legacy rows with
        // NULL allocation columns retain the old overlay for compatibility.
        if (payment.getAcceptedAmount() != null && payment.getRefundRequiredAmount() != null) {
            payment.setRefundCompletedAt(null);
        } else if (pending) {
            payment.setStatus(PaymentStatus.REFUND_PENDING);
            payment.setRefundCompletedAt(null);
        } else if (fullyRefunded) {
            payment.setStatus(PaymentStatus.REFUNDED);
            payment.setRefundCompletedAt(refunds.stream()
                    .filter(refund -> refund.getStatus() == RefundStatus.SUCCEEDED)
                    .map(PaymentRefund::getCompletedAt)
                    .filter(java.util.Objects::nonNull)
                    .max(LocalDateTime::compareTo).orElse(LocalDateTime.now()));
        } else {
            // Hoàn thành một phần không biến toàn bộ payment thành
            // REFUNDED. Phần tiền còn lại vẫn là khoản thanh toán hợp lệ.
            payment.setStatus(PaymentStatus.SUCCESS);
            payment.setRefundCompletedAt(null);
        }
        transactionRepository.save(payment);
    }

    private long legacyCompletedGap(PaymentTransaction payment) {
        if (payment.getStatus() != PaymentStatus.REFUNDED || value(payment.getRefundAmount()) == 0L) {
            return 0L;
        }
        long recorded = refundRepository.findByPaymentTransactionId(payment.getId()).stream()
                .filter(refund -> refund.getStatus() == RefundStatus.SUCCEEDED)
                .mapToLong(refund -> value(refund.getAmount()))
                .sum();
        return Math.max(0L, value(payment.getRefundAmount()) - recorded);
    }

    private long value(Long value) {
        return value != null ? value : 0L;
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private void ensureManualBankTransfer(PaymentRefund refund) {
        if (refund.getChannel() != RefundChannel.MANUAL_BANK_TRANSFER) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Yêu cầu này không phải hoàn chuyển khoản thủ công");
        }
    }

    // A pre-submitted booking destination can serve several sources. Never attach
    // it in place to the first refund or let a correction supersede a sibling.
    private void snapshotCancellationAccount(PaymentRefund r) {
        var a = requireRecipient(r);
        if (a.getPaymentRefund() != null) return;
        if (a.getStatus() == RefundRecipientStatus.SUPERSEDED)
            throw changed("Kiểm tra lại tài khoản nhận tiền.");
        r.setRecipient(recipientRepository.save(RefundRecipient.builder()
                .reservation(a.getReservation()).paymentRefund(r).method(a.getMethod())
                .bankCode(a.getBankCode()).bankName(a.getBankName())
                .accountNumberCiphertext(a.getAccountNumberCiphertext()).accountNumberLast4(a.getAccountNumberLast4())
                .accountHolderCiphertext(a.getAccountHolderCiphertext()).encryptionKeyVersion(a.getEncryptionKeyVersion())
                .status(a.getStatus()).providedBy(a.getProvidedBy()).providedAt(a.getProvidedAt())
                .verifiedAt(a.getVerifiedAt()).verifiedBy(a.getVerifiedBy()).build()));
    }

    private void checkRecipientBinding(PaymentRefund refund) {
        if (refund.needsRecipientConfirmation()) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Hãy xác nhận và lưu tài khoản nhận tiền cho đúng khoản hoàn này trước khi chi.");
        }
    }

    private RefundRecipient requireRecipient(PaymentRefund refund) {
        if (!refund.isRecipientLocked()) checkRecipientBinding(refund);
        if (refund.getRecipient() == null) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Khách hàng chưa cung cấp thông tin ngân hàng nhận hoàn tiền");
        }
        RefundRecipient recipient = refund.getRecipient();
        Long refundReservationId = refund.getPaymentTransaction() != null
                && refund.getPaymentTransaction().getReservation() != null
                ? refund.getPaymentTransaction().getReservation().getId() : null;
        if (refund.getReservation() != null) {
            refundReservationId = refund.getReservation().getId();
        }
        Long recipientReservationId = recipient.getReservation() != null
                ? recipient.getReservation().getId() : null;
        boolean directRefundMatch = recipient.getPaymentRefund() != null
                && java.util.Objects.equals(recipient.getPaymentRefund().getId(), refund.getId());
        if (refundReservationId != null
                && !java.util.Objects.equals(refundReservationId, recipientReservationId)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Thông tin tài khoản nhận hoàn không thuộc reservation này");
        }
        if (StayRefundRights.assigned(refund)) {
            if (!directRefundMatch) throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Hãy xác minh tài khoản riêng cho khoản hoàn này.");
            StayRefundRights.requireHolder(refund, refundDataCipher.decrypt(recipient.getAccountHolderCiphertext()));
        }
        if (refundReservationId == null && !directRefundMatch) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Thông tin tài khoản chưa liên kết trực tiếp với refund unmatched");
        }
        return recipient;
    }

    private String newRequestId() {
        String timestamp = LocalDateTime.now(HOTEL_ZONE)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyMMddHHmmss"));
        return "RF" + timestamp
                + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private void syncLegacyPaymentStateIfPresent(PaymentTransaction payment) {
        if (payment != null) syncLegacyPaymentState(payment);
    }

    private boolean sameEvent(PaymentProviderEvent left, PaymentProviderEvent right) {
        return left != null && right != null && left.getId() != null
                && left.getId().equals(right.getId());
    }

    private void verifyRecipient(RefundRecipient recipient, String operator) {
        if (recipient == null) return;
        recipient.setStatus(RefundRecipientStatus.VERIFIED);
        recipient.setVerifiedBy(operator);
        recipient.setVerifiedAt(LocalDateTime.now(HOTEL_ZONE));
        recipientRepository.save(recipient);
    }

    /**
     * Điểm chốt duy nhất cho QR tự động, QR fallback và tiền mặt. Việc hoàn
     * tất ledger và chuyển reservation sang trạng thái cuối cùng cùng nằm trong
     * transaction hiện tại.
     */
    private PaymentRefund completeRefund(
            PaymentRefund refund,
            RefundCompletionMethod method,
            String message,
            String auditDetails) {
        long expected = refund.getRequestedAmount() != null
                ? refund.getRequestedAmount() : value(refund.getAmount());
        if (expected <= 0L || value(refund.getAmount()) != expected) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Số tiền hoàn không khớp toàn bộ expected_amount của refund");
        }
        Instant completedAtUtc = Instant.now();
        refund.setPayoutReconciliationRequired(false);
        refund.setCompletionMethod(method);
        refund.setStatus(RefundStatus.SUCCEEDED);
        refund.setActualRefundAmount(expected);
        refund.setCompletedAtUtc(completedAtUtc);
        refund.setCompletedAt(LocalDateTime.ofInstant(completedAtUtc, HOTEL_ZONE));
        refund.setMessage(message);
        refund = refundRepository.save(refund);
        financialJournalService.postRefund(refund);
        syncLegacyPaymentStateIfPresent(refund.getPaymentTransaction());
        var receipt = CancellationPayee.view(refund);
        if (receipt != null && receipt.deliveredTo() != null) {
            var history = verificationTrace(refund.getPayoutEvidence());
            history.put("deliveredTo", receipt.deliveredTo());
            history.put("payoutOperator", receipt.operator());
            history.put("method", method);
            history.put("paidAt", receipt.transferredAt());
            history.put("transaction", refund.getPaymentTransaction().getId());
            history.put("amount", expected);
            history.put("channel", refund.getChannel());
            history.put("cashSource", Objects.toString(refund.getCashSource(), ""));
            history.put("drawer", Objects.toString(refund.getCashClaimShiftId(), ""));
            auditRefund(refund, ReservationAuditAction.REFUND,
                    "Người nhận theo chứng từ hoàn cọc · " + receipt.deliveredTo(), null, history, null);
        }
        if (method == RefundCompletionMethod.MANUAL_FALLBACK) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("refundCode", refund.getRefundCode());
            detail.put("refundAmount", expected);
            detail.put("fallbackReason", refund.getManualFallbackReason());
            detail.put("fallbackOpenedBy", refund.getManualFallbackOpenedBy());
            detail.put("fallbackOpenedAt", refund.getManualFallbackOpenedAtUtc());
            detail.put("transferredAt", refund.getManualTransferredAtUtc());
            detail.put("confirmedBy", refund.getManualTransferredBy());
            detail.put("completedAt", completedAtUtc);
            auditRefund(refund, ReservationAuditAction.REFUND, auditDetails,
                    null, receiptSnapshot(refund.getProofAsset()), detail);
        } else {
            var ev = refund.getPayoutEvidence();
            Map<String,Object> proof = new LinkedHashMap<>();
            if (ev != null) {
                proof.put("payment", ev.payment());
                proof.put("receiver", ev.receiverKey());
                proof.put("payer", ev.payerKey());
                proof.put("verifiedBy", ev.verifier());
            }
            proof.put("amount", expected);
            proof.put("channel", refund.getChannel());
            if (method == RefundCompletionMethod.CASH_HANDOVER) {
                proof.put("operator", refund.getCashClaimUserId());
                proof.put("cashSource", refund.getCashClaimShiftId() == null ? "OFF_SHIFT" : "DRAWER");
                proof.put("shift", Objects.toString(refund.getCashClaimShiftId(), ""));
            }
            auditRefund(refund, ReservationAuditAction.REFUND, auditDetails, null, null, proof);
        }
        if (refund.getCancellationId() != null) {
            eventPublisher.publishEvent(new com.hotel.backend.event.CancellationNoticeEvent(
                    refund.getCancellationId(), refund.getId(), "REFUND_COMPLETED"));
        }
        finalizeReservationAfterCancellationRefund(refund);
        if (refund.getReservation() != null) {
            eventPublisher.publishEvent(new CheckoutReconciliationChangedEvent(
                    refund.getReservation().getId(),
                    "REFUND_COMPLETED_" + method.name()));
        }
        return refund;
    }

    private void lockBankRefund(String refundId) {
        // Match the webhook order. Fetch the scalar code before locking so no stale refund
        // entity is left in the persistence context when a waiting operator resumes.
        refundRepository.findCode(refundId).ifPresent(bankEvents::lockMovements);
        lockRefundAggregate(refundId);
    }

    private void lockRefundAggregate(String refundId) {
        // Resolve scalar IDs first. Loading the refund entity before acquiring
        // the aggregate lock leaves a stale managed @Version instance in the
        // persistence context and can make a concurrent idempotent replay fail
        // with ObjectOptimisticLockingFailureException.
        Long reservationId = refundRepository.findAggregateReservationId(refundId)
                .orElse(null);
        if (reservationId != null) {
            reservationRepository.findByIdForUpdate(reservationId)
                    .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        } else {
            String paymentId = refundRepository.findAggregatePaymentId(refundId)
                    .orElse(null);
            if (paymentId != null) {
                transactionRepository.findByIdForUpdate(paymentId)
                        .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                                "Không tìm thấy payment của refund"));
            } else {
                // A standalone refund has no parent row to serialize desk and
                // webhook actions. Lock its ID before loading the joined graph.
                refundRepository.lockStandaloneRefundId(refundId);
            }
        }
    }

    /**
     * Single source of truth for the final cancellation transition. Only after
     * every active refund obligation for the reservation is completed do we
     * release inventory and publish the terminal reservation status. The active
     * SePay deployment uses manual QR or cash here; legacy provider refunds also
     * enter this compatibility point after reaching SUCCEEDED.
     * This method joins the refund transaction so ledger completion and
     * reservation finalization commit atomically.
     */
    private void finalizeReservationAfterCancellationRefund(PaymentRefund completedRefund) {
        Reservation reservation = completedRefund.getReservation() != null
                ? completedRefund.getReservation()
                : completedRefund.getPaymentTransaction() != null
                ? completedRefund.getPaymentTransaction().getReservation() : null;
        if (reservation == null || reservation.getId() == null
                || !ReservationCancellationReasonCode.isRefundPending(
                reservation.getCancellationReasonCode())) {
            return;
        }

        List<PaymentRefund> refunds = refundRepository.findByReservationId(reservation.getId());
        String cancellationPrefix = cancellationSourcePrefix(reservation.getId());
        boolean hasCompletedCancellationRefund = refunds.stream()
                .anyMatch(refund -> refund.getStatus() == RefundStatus.SUCCEEDED
                        && hasText(refund.getSourceKey())
                        && refund.getSourceKey().startsWith(cancellationPrefix));
        boolean hasOutstandingRefund = refunds.stream()
                .anyMatch(refund -> RESERVED_STATUSES.contains(refund.getStatus())
                        && refund.getStatus() != RefundStatus.SUCCEEDED);
        if (!hasCompletedCancellationRefund || hasOutstandingRefund) {
            return;
        }
        if (!List.of(ReservationStatus.DRAFT, ReservationStatus.CONFIRMED,
                ReservationStatus.CANCELLATION_PENDING).contains(reservation.getStatus())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Trạng thái reservation đã thay đổi; không thể chốt hủy sau hoàn tiền");
        }

        roomHoldRepository.findByReservationIdForUpdate(reservation.getId()).forEach(hold -> {
            if (List.of(HoldStatus.ACTIVE, HoldStatus.CONVERTED).contains(hold.getStatus())) {
                hold.setStatus(HoldStatus.RELEASED);
                roomHoldRepository.save(hold);
            }
        });
        String finalReasonCode = ReservationCancellationReasonCode.finalReasonCode(
                reservation.getCancellationReasonCode());
        reservation.setStatus(ReservationStatus.CANCELLED);
        reservation.setStatusBeforeCancellation(null);
        reservation.setCancellationReasonCode(finalReasonCode);
        reservationRepository.save(reservation);
        String completionEvidence = completedRefund.getChannel() == RefundChannel.MANUAL_BANK_TRANSFER
                && completedRefund.getProofAsset() != null
                ? ", minh chứng media #" + completedRefund.getProofAsset().getId()
                : completedRefund.getChannel() == RefundChannel.CASH_AT_COUNTER
                ? ", staff xác nhận đã giao tiền mặt"
                : hasText(completedRefund.getProviderRefundTxnId())
                ? ", provider transaction " + completedRefund.getProviderRefundTxnId()
                : "";
        reservationAuditService.record(reservation, ReservationAuditAction.CANCEL,
                "Chốt hủy sau khi refund " + completedRefund.getChannel()
                        + " đã hoàn tất; refund " + completedRefund.getId()
                        + completionEvidence);
    }

    private void auditRefund(
            PaymentRefund refund,
            ReservationAuditAction action,
            String details) {
        auditRefund(refund, action, details, null, null, null);
    }

    private void auditRefund(PaymentRefund refund, ReservationAuditAction action, String details,
                             Map<String, ?> oldValue, Map<String, ?> newValue, Map<String, ?> detail) {
        Reservation reservation = refund.getReservation() != null
                ? refund.getReservation()
                : refund.getPaymentTransaction() != null
                ? refund.getPaymentTransaction().getReservation() : null;
        if (reservation != null) {
            // Keep the reservation link so its detail timeline remains complete,
            // but target the refund itself so the global ADMIN audit screen can
            // filter and investigate one refund without parsing free-form text.
            reservationAuditService.record(
                    reservation,
                    "PAYMENT_REFUND",
                    refund.getId(),
                    action,
                    details,
                    oldValue,
                    newValue,
                    detail,
                    null,
                    null);
        } else {
            reservationAuditService.recordTarget(
                    "PAYMENT_REFUND", refund.getId(), action, details, oldValue, newValue, detail, null, null);
        }
    }
}
