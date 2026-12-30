package com.hotel.backend.dto.response;

import com.fasterxml.jackson.databind.JsonNode;
import com.hotel.backend.constant.AuditCategory;
import com.hotel.backend.constant.AuditRiskLevel;
import com.hotel.backend.constant.AuditScope;
import com.hotel.backend.constant.ReservationAuditAction;
import com.hotel.backend.entity.ReservationAuditLog;
import lombok.Builder;
import lombok.Data;

import java.time.Instant;
import java.util.function.Function;
import com.fasterxml.jackson.databind.node.ObjectNode;

@Data
@Builder
public class ReservationAuditLogResponse {
    private Long id;
    private Long reservationId;
    private String reservationCode;
    private String targetType;
    private String targetId;
    private ReservationAuditAction action;
    private String actionCode;
    private String actorName;
    private String actorRole;
    private String details;
    private JsonNode oldValue;
    private JsonNode newValue;
    private JsonNode detail;
    private AuditRiskLevel riskLevel;
    private AuditCategory category;
    private AuditScope scope;
    private String correlationId;
    private Instant occurredAtUtc;

    public static ReservationAuditLogResponse from(ReservationAuditLog log) {
        return from(log, url -> null);
    }

    public static ReservationAuditLogResponse from(ReservationAuditLog log, Function<String, Long> legacyReceiptId) {
        ReservationAuditAction action = log.getAction();
        return ReservationAuditLogResponse.builder()
                .id(log.getId())
                .reservationId(log.getReservationId())
                .reservationCode(log.getReservationCode())
                .targetType(log.getTargetType())
                .targetId(log.getTargetId())
                .action(action)
                .actionCode(log.getActionCode())
                .actorName(log.getActorName()).actorRole(log.getActorRole())
                .details(log.getDetails())
                .oldValue(protectedReceipt(log.getOldValueJson(), legacyReceiptId))
                .newValue(protectedReceipt(log.getNewValueJson(), legacyReceiptId))
                .detail(protectedReceipt(log.getDetailJson(), legacyReceiptId))
                // Old append-only rows may contain the broad category/risk
                // assigned by an earlier release. The action is canonical, so
                // derive presentation metadata without mutating audit history.
                .riskLevel(action != null ? action.riskLevel() : log.getRiskLevel())
                .category(action != null ? action.category() : log.getCategory())
                .scope(action != null ? action.scope() : scopeFromCategory(log.getCategory()))
                .correlationId(log.getCorrelationId())
                .occurredAtUtc(log.getOccurredAtUtc())
                .build();
    }

    private static JsonNode protectedReceipt(JsonNode value, Function<String, Long> legacyReceiptId) {
        if (!(value instanceof ObjectNode object) || (!object.has("proofUrl") && !object.has("proofImageUrl"))) return value;
        var safe = object.deepCopy();
        String url = safe.path("proofUrl").asText(safe.path("proofImageUrl").asText(""));
        safe.remove("proofUrl");
        safe.remove("proofImageUrl");
        long id = safe.path("proofAssetId").asLong(0);
        if (id <= 0 && !url.isBlank()) {
            Long resolved = legacyReceiptId.apply(url);
            if (resolved != null) id = resolved;
        }
        if (id > 0) {
            safe.put("proofAssetId", id);
            safe.put("proofUrl", "/api/refund-proofs/" + id);
        }
        return safe;
    }

    private static AuditScope scopeFromCategory(AuditCategory category) {
        if (category == null) return null;
        return category == AuditCategory.BUSINESS || category == AuditCategory.SECURITY
                ? AuditScope.MANAGEMENT
                : AuditScope.OPERATION;
    }
}
