package com.hotel.backend.entity;

import com.hotel.backend.constant.ReservationStatus;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "reservation_cancellations")
@Getter @Setter
public class ReservationCancellation {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false) private Long reservationId;
    @Column(nullable = false, length = 32) private String kind;
    @Enumerated(EnumType.STRING) @Column(length = 32) private ReservationStatus previousStatus;
    @Column(precision = 12, scale = 2) private BigDecimal previousFee;
    @Column(precision = 12, scale = 2) private BigDecimal previousRefundable;
    @JdbcTypeCode(SqlTypes.JSON) @Column(columnDefinition = "jsonb") private JsonNode holdSnapshot;
    @Column(nullable = false, columnDefinition = "text") private String reason;
    @Column(nullable = false) private String actor;
    @Column(nullable = false) private Instant decidedAt;
    private Instant restoredAt;
    @Column(unique = true) private Long replacementId;
    @Column(nullable = false) private boolean legacy;
}
