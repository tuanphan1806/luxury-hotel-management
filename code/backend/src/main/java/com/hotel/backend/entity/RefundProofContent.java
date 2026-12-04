package com.hotel.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "refund_proof_content")
@Getter
@NoArgsConstructor
public class RefundProofContent {
    @Id
    @Column(length = 100)
    private String objectKey;
    @Column(nullable = false, columnDefinition = "bytea")
    private byte[] content;

    public RefundProofContent(String objectKey, byte[] content) {
        this.objectKey = objectKey;
        this.content = content;
    }
}
