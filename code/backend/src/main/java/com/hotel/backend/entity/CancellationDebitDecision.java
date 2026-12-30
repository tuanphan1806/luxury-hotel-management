package com.hotel.backend.entity;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.time.Instant;

@Entity
@Table(name="cancellation_debit_decisions")
@Getter @Builder @NoArgsConstructor @AllArgsConstructor
public class CancellationDebitDecision {
    @Id @GeneratedValue(strategy=GenerationType.IDENTITY)
    private Long id;
    @Column(nullable=false,updatable=false)
    private String refundId;
    @Column(nullable=false,updatable=false)
    private String eventId;
    @Column(nullable=false,updatable=false)
    private Long reviewerId;
    @Column(nullable=false,updatable=false)
    private Instant reviewedAt;
    @Column(nullable=false,updatable=false,length=32)
    private String finding;
    @Column(nullable=false,updatable=false,length=160)
    private String evidence;
    @Column(unique=true,updatable=false,length=160)
    private String evidenceKey;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable=false,updatable=false,columnDefinition="jsonb")
    private JsonNode detailJson;
}
