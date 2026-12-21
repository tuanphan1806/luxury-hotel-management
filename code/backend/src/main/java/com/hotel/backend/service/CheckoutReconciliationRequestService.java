package com.hotel.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hotel.backend.constant.CheckoutCorrectionType;
import com.hotel.backend.constant.CheckoutReconciliationRequestStatus;
import com.hotel.backend.constant.CheckoutReconciliationStatus;
import com.hotel.backend.constant.ReservationAuditAction;
import com.hotel.backend.dto.request.CheckoutReconciliationEscalationRequest;
import com.hotel.backend.dto.request.CheckoutReconciliationResolutionRequest;
import com.hotel.backend.dto.request.ManualPaymentReconciliationRequest;
import com.hotel.backend.dto.response.CheckoutReconciliationRequestResponse;
import com.hotel.backend.dto.response.CheckoutReconciliationResponse;
import com.hotel.backend.entity.CheckoutReconciliationRequest;
import com.hotel.backend.entity.MediaAsset;
import com.hotel.backend.entity.Reservation;
import com.hotel.backend.entity.User;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.repository.CheckoutReconciliationRequestRepository;
import com.hotel.backend.repository.MediaAssetRepository;
import com.hotel.backend.repository.ReservationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class CheckoutReconciliationRequestService {
    private final CheckoutReconciliationRequestRepository requestRepository;
    private final ReservationRepository reservationRepository;
    private final MediaAssetRepository mediaAssetRepository;
    private final CheckoutProjectionPort reservationService;
    private final SePayService sePayService;
    private final ReservationAuditService auditService;
    private final ObjectMapper objectMapper;
    private final CheckoutReconciliationRequestMapper responseMapper;
    private final CheckoutReconciliationAccessPolicy accessPolicy;

    @Transactional
    public CheckoutReconciliationRequestResponse create(
            Long reservationId,
            CheckoutReconciliationEscalationRequest request,
            String idempotencyKey,
            String actorScope,
            User currentUser) {
        accessPolicy.requireOperationsUser(currentUser);
        CheckoutReconciliationRequest existing = requestRepository
                .findByIdempotencyKeyAndActorScope(idempotencyKey, actorScope)
                .orElse(null);
        if (existing != null) return responseMapper.toResponse(existing);

        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        CheckoutReconciliationResponse reconciliation = reservationService
                .getCheckoutReconciliation(reservationId, currentUser);
        if (reconciliation.getStatus() != CheckoutReconciliationStatus.MISMATCH) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ được gửi yêu cầu khi đối soát checkout đang lệch");
        }
        if (requestRepository.existsByReservationIdAndStatus(
                reservationId, CheckoutReconciliationRequestStatus.PENDING)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Reservation đã có một yêu cầu đối soát đang chờ ADMIN xử lý");
        }

        String correlationId = UUID.randomUUID().toString();
        CheckoutReconciliationRequest entity = requestRepository.save(
                CheckoutReconciliationRequest.builder()
                        .reservation(reservation)
                        .status(CheckoutReconciliationRequestStatus.PENDING)
                        .mismatchSnapshotJson(objectMapper.valueToTree(reconciliation))
                        .reasonCode(request.getReasonCode().trim())
                        .reasonNote(request.getNote().trim())
                        .requestedBy(currentUser)
                        .requestedByName(accessPolicy.actorName(currentUser))
                        .requestedByRole(currentUser.getType().name())
                        .idempotencyKey(idempotencyKey)
                        .actorScope(actorScope)
                        .correlationId(correlationId)
                        .createdAtUtc(Instant.now())
                        .build());
        auditService.record(
                reservation,
                "CHECKOUT_RECONCILIATION_REQUEST",
                String.valueOf(entity.getId()),
                ReservationAuditAction.CHECKOUT_RECONCILIATION_REQUESTED,
                "Yêu cầu ADMIN xử lý sai lệch đối soát checkout",
                null,
                Map.of("status", CheckoutReconciliationRequestStatus.PENDING.name()),
                Map.of(
                        "reasonCode", request.getReasonCode().trim(),
                        "note", request.getNote().trim(),
                        "requiredAmount", reconciliation.getRequiredAmount(),
                        "acceptedAmount", reconciliation.getAcceptedAmount(),
                        "deltaAmount", reconciliation.getDeltaAmount(),
                        "blockingReasons", reconciliation.getBlockingReasons()),
                correlationId,
                "CHECKOUT_RECONCILIATION_REQUESTED:" + entity.getId());
        return responseMapper.toResponse(entity);
    }

    @Transactional(readOnly = true)
    public CheckoutReconciliationRequestResponse get(Long id) {
        return responseMapper.toResponse(requireRequest(id));
    }

    @Transactional
    public Page<CheckoutReconciliationRequestResponse> list(
            CheckoutReconciliationRequestStatus status,
            Pageable pageable,
            User admin) {
        accessPolicy.requireAdmin(admin);
        if (status == CheckoutReconciliationRequestStatus.PENDING) {
            // Safety-net reconciliation for events created before the
            // auto-resolution listener existed, or for a transient listener
            // failure. This only closes requests whose canonical calculation
            // is already MATCHED; it never mutates money or reservation state.
            Set<Long> reservationIds = new LinkedHashSet<>();
            requestRepository.findByStatusOrderByCreatedAtUtcAsc(
                            CheckoutReconciliationRequestStatus.PENDING,
                            PageRequest.of(0, 100))
                    .forEach(item -> reservationIds.add(item.getReservation().getId()));
            reservationIds.forEach(reservationId ->
                    resolvePendingAutomaticallyInternal(
                            reservationId, "ADMIN_EXCEPTION_QUEUE_REFRESH", admin));
        }
        if (status == null) {
            return requestRepository.findAll(pageable).map(responseMapper::toResponse);
        }
        return requestRepository.findByStatusOrderByCreatedAtUtcAsc(status, pageable)
                .map(responseMapper::toResponse);
    }

    @Transactional
    public CheckoutReconciliationRequestResponse resolve(
            Long id,
            CheckoutReconciliationResolutionRequest resolution,
            User admin) {
        accessPolicy.requireAdmin(admin);
        CheckoutReconciliationRequest entity = requestRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy yêu cầu đối soát"));
        if (entity.getStatus() != CheckoutReconciliationRequestStatus.PENDING) {
            return responseMapper.toResponse(entity);
        }

        Reservation reservation = reservationRepository
                .findByIdForUpdate(entity.getReservation().getId())
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        CheckoutReconciliationResponse current = reservationService
                .getCheckoutReconciliation(reservation.getId(), admin);
        if (current.getStatus() == CheckoutReconciliationStatus.MATCHED) {
            markAutomaticallyResolved(
                    List.of(entity), reservation, current,
                    "ADMIN_EXCEPTION_RECHECK");
            return responseMapper.toResponse(entity);
        }
        MediaAsset evidence = resolution.getEvidenceAssetId() == null
                ? null
                : mediaAssetRepository.findById(resolution.getEvidenceAssetId())
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy minh chứng đã chọn"));

        entity.setResolvedBy(admin);
        entity.setResolvedByName(accessPolicy.actorName(admin));
        entity.setResolvedByRole(admin.getType().name());
        entity.setResolutionReasonCode(resolution.getReasonCode().trim());
        entity.setResolutionNote(resolution.getNote().trim());
        entity.setEvidenceAsset(evidence);
        entity.setResolvedAtUtc(Instant.now());

        if (!resolution.isApprove()) {
            entity.setStatus(CheckoutReconciliationRequestStatus.REJECTED);
            entity = requestRepository.save(entity);
            auditService.record(
                    reservation,
                    "CHECKOUT_RECONCILIATION_REQUEST",
                    String.valueOf(entity.getId()),
                    ReservationAuditAction.CHECKOUT_RECONCILIATION_REJECTED,
                    "ADMIN từ chối yêu cầu xử lý sai lệch checkout",
                    Map.of("status", CheckoutReconciliationRequestStatus.PENDING.name()),
                    Map.of("status", CheckoutReconciliationRequestStatus.REJECTED.name()),
                    Map.of(
                            "reasonCode", resolution.getReasonCode().trim(),
                            "note", resolution.getNote().trim()),
                    entity.getCorrelationId(),
                    "CHECKOUT_RECONCILIATION_REJECTED:" + entity.getId());
            return responseMapper.toResponse(entity);
        }

        CheckoutCorrectionType correctionType = resolution.getCorrectionType();
        if (correctionType == null) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Phải chọn loại điều chỉnh khi phê duyệt");
        }
        ObjectNode correctionDetail = objectMapper.createObjectNode();
        correctionDetail.put("correctionType", correctionType.name());
        switch (correctionType) {
            case FEE_CORRECTION -> throw new AppException(
                    ErrorCode.INVALID_REQUEST,
                    "Không được sửa số tiền trong hàng đợi ngoại lệ; hãy sửa phụ phí tại màn hình reservation");
            case LINK_EXISTING_PAYMENT -> applyPaymentLink(
                    reservation.getId(), resolution, admin, correctionDetail);
        }

        CheckoutReconciliationResponse after = reservationService
                .getCheckoutReconciliation(reservation.getId(), admin);
        if (after.getStatus() != CheckoutReconciliationStatus.MATCHED) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Khoản này chưa giải quyết hết sai lệch. Yêu cầu vẫn chờ đối soát.");
        }
        correctionDetail.set("reconciliationAfter", objectMapper.valueToTree(after));
        entity.setCorrectionType(correctionType);
        entity.setCorrectionDetailJson(correctionDetail);
        entity.setStatus(CheckoutReconciliationRequestStatus.APPROVED);
        entity = requestRepository.save(entity);

        auditService.record(
                reservation,
                "CHECKOUT_RECONCILIATION_REQUEST",
                String.valueOf(entity.getId()),
                ReservationAuditAction.CHECKOUT_RECONCILIATION_OVERRIDDEN,
                "ADMIN phê duyệt điều chỉnh; đối soát đã khớp, chưa thực hiện checkout",
                Map.of(
                        "requestStatus", CheckoutReconciliationRequestStatus.PENDING.name(),
                        "reconciliation", CheckoutReconciliationStatus.MISMATCH.name()),
                Map.of(
                        "requestStatus", CheckoutReconciliationRequestStatus.APPROVED.name(),
                        "reconciliation", after.getStatus().name()),
                Map.of(
                        "correctionType", correctionType.name(),
                        "reasonCode", resolution.getReasonCode().trim(),
                        "note", resolution.getNote().trim(),
                        "checkoutTriggered", false),
                entity.getCorrelationId(),
                "CHECKOUT_RECONCILIATION_OVERRIDDEN:" + entity.getId());
        return responseMapper.toResponse(entity);
    }

    /**
     * Closes stale PENDING exception requests after a legitimate payment,
     * refund or fee operation has already made the canonical reconciliation
     * MATCHED. No ledger, fee, debt or reservation status is changed here.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int resolvePendingAutomatically(Long reservationId, String source) {
        return resolvePendingAutomaticallyInternal(reservationId, source, null);
    }

    private int resolvePendingAutomaticallyInternal(
            Long reservationId,
            String source,
            User fallbackUser) {
        List<CheckoutReconciliationRequest> pending = requestRepository
                .findPendingByReservationIdForUpdate(reservationId);
        if (pending.isEmpty()) return 0;

        User accessUser = pending.stream()
                .map(CheckoutReconciliationRequest::getRequestedBy)
                .filter(java.util.Objects::nonNull)
                .findFirst()
                .orElse(fallbackUser);
        if (accessUser == null) return 0;

        CheckoutReconciliationResponse current = reservationService
                .getCheckoutReconciliation(reservationId, accessUser);
        if (current.getStatus() != CheckoutReconciliationStatus.MATCHED) return 0;

        Reservation reservation = pending.get(0).getReservation();
        markAutomaticallyResolved(pending, reservation, current, source);
        return pending.size();
    }

    private void markAutomaticallyResolved(
            List<CheckoutReconciliationRequest> pending,
            Reservation reservation,
            CheckoutReconciliationResponse reconciliation,
            String source) {
        Instant resolvedAt = Instant.now();
        String safeSource = hasText(source) ? source.trim() : "VALID_OPERATION";
        for (CheckoutReconciliationRequest entity : pending) {
            ObjectNode detail = objectMapper.createObjectNode();
            detail.put("source", safeSource);
            detail.put("moneyMutatedByAutoResolution", false);
            detail.put("checkoutTriggered", false);
            detail.set("reconciliationAfter", objectMapper.valueToTree(reconciliation));

            entity.setStatus(CheckoutReconciliationRequestStatus.RESOLVED_AUTOMATICALLY);
            entity.setCorrectionType(null);
            entity.setCorrectionDetailJson(detail);
            entity.setResolutionReasonCode("MATCHED_BY_VALID_OPERATION");
            entity.setResolutionNote(
                    "Đối soát đã tự khớp sau payment/refund/điều chỉnh phí hợp lệ");
            entity.setResolvedBy(null);
            entity.setResolvedByName("SYSTEM");
            entity.setResolvedByRole("SYSTEM");
            entity.setResolvedAtUtc(resolvedAt);
            requestRepository.save(entity);

            auditService.record(
                    reservation,
                    "CHECKOUT_RECONCILIATION_REQUEST",
                    String.valueOf(entity.getId()),
                    ReservationAuditAction.CHECKOUT_RECONCILIATION_RESOLVED_AUTOMATICALLY,
                    "SYSTEM tự đóng yêu cầu vì đối soát đã khớp qua nghiệp vụ hợp lệ",
                    Map.of("status", CheckoutReconciliationRequestStatus.PENDING.name()),
                    Map.of("status", CheckoutReconciliationRequestStatus.RESOLVED_AUTOMATICALLY.name()),
                    Map.of(
                            "source", safeSource,
                            "requiredAmount", reconciliation.getRequiredAmount(),
                            "acceptedAmount", reconciliation.getAcceptedAmount(),
                            "checkoutTriggered", false,
                            "moneyMutatedByAutoResolution", false),
                    entity.getCorrelationId(),
                    "CHECKOUT_RECONCILIATION_RESOLVED_AUTOMATICALLY:" + entity.getId());
        }
    }

    @Transactional(readOnly = true)
    public List<SePayService.CheckoutLink> checkoutLinks(Long id, User admin) {
        accessPolicy.requireAdmin(admin);
        var request = requireRequest(id);
        return request.getStatus() == CheckoutReconciliationRequestStatus.PENDING
                ? sePayService.checkoutLinks(request.getReservation().getId()) : List.of();
    }

    private void applyPaymentLink(
            Long reservationId,
            CheckoutReconciliationResolutionRequest resolution,
            User admin,
            ObjectNode detail) {
        if (!hasText(resolution.getPaymentProviderEventId())
                || !hasText(resolution.getPaymentTransactionId())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Hãy chọn báo có và lệnh thu cần liên kết.");
        }
        ManualPaymentReconciliationRequest request = new ManualPaymentReconciliationRequest();
        request.setPaymentTransactionId(resolution.getPaymentTransactionId().trim());
        request.setReasonCode(resolution.getReasonCode().trim());
        request.setNote(resolution.getNote().trim());
        if (resolution.getEvidenceAssetId() != null) {
            request.setEvidenceReference("media-asset:" + resolution.getEvidenceAssetId());
        }
        sePayService.linkCheckoutPayment(
                resolution.getPaymentProviderEventId().trim(), request, admin, reservationId);
        detail.put("paymentProviderEventId", resolution.getPaymentProviderEventId().trim());
        detail.put("paymentTransactionId", resolution.getPaymentTransactionId().trim());
    }

    private CheckoutReconciliationRequest requireRequest(Long id) {
        return requestRepository.findById(id)
                .orElseThrow(() -> new AppException(
                        ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy yêu cầu đối soát"));
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
