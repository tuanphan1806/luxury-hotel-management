package com.hotel.backend.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import java.time.Instant;

@Entity
@Table(name = "reservation_restorations")
@Getter @Setter
public class ReservationRestoration {
    public enum Status { PENDING, APPROVED, REJECTED, WITHDRAWN, EXPIRED }
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(nullable = false) private Long cancellationId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16) private Status status;
    @Column(nullable = false, columnDefinition = "text") private String reason;
    @Column(nullable = false, length = 100) private String contactMethod;
    @Column(nullable = false) private String requestedBy;
    @Column(nullable = false) private Instant requestedAt;
    @Column(nullable = false) private Instant expiresAt;
    private String decidedBy;
    private Instant decidedAt;
    @Column(columnDefinition = "text") private String decisionReason;
}
