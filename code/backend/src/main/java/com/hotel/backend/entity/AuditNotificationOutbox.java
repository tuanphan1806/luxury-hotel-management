package com.hotel.backend.entity;

import com.fasterxml.jackson.databind.JsonNode;
import com.hotel.backend.constant.AuditNotificationStatus;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

@Entity
@Table(name = "audit_notification_outbox")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AuditNotificationOutbox {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Version
    @Column(nullable = false)
    private Long version;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "audit_log_id")
    private ReservationAuditLog auditLog;

    @Column(length = 191, unique = true)
    private String businessKey;
    private Long cancellationId;
    private String refundId;
    @Column(length = 64)
    private String linkDigest;
    private Instant linkExpiresAt;

    @Column(name = "reservation_id")
    private Long reservationId;

    @Column(name = "encrypted_message", columnDefinition = "text")
    private String encryptedMessage;

    @Column(name = "idempotency_key", length = 36)
    private String idempotencyKey;

    @Column(name = "delivery_scope", length = 128)
    private String deliveryScope;

    @Column(name = "first_attempt_at_utc")
    private Instant firstAttemptAtUtc;

    @Builder.Default
    @Column(name = "acceptance_uncertain", nullable = false)
    private boolean acceptanceUncertain = false;

    @Column(name = "provider_message_id", length = 512)
    private String providerMessageId;

    @Column(name = "delivery_status", length = 24)
    private String deliveryStatus;

    @Column(name = "delivery_event_at_utc")
    private Instant deliveryEventAtUtc;

    @Column(name = "notification_type", nullable = false, length = 32)
    private String notificationType;

    @Column(name = "recipient_email", nullable = false, length = 255)
    private String recipientEmail;

    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private AuditNotificationStatus status = AuditNotificationStatus.PENDING;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload_json", nullable = false, columnDefinition = "jsonb")
    private JsonNode payloadJson;

    @Builder.Default
    @Column(nullable = false)
    private Integer attempts = 0;

    @Column(name = "next_attempt_at_utc", nullable = false)
    private Instant nextAttemptAtUtc;

    @Column(name = "last_attempt_at_utc")
    private Instant lastAttemptAtUtc;

    @Column(name = "sent_at_utc")
    private Instant sentAtUtc;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "created_at_utc", nullable = false)
    private Instant createdAtUtc;

    @Column(name = "updated_at_utc", nullable = false)
    private Instant updatedAtUtc;
}
