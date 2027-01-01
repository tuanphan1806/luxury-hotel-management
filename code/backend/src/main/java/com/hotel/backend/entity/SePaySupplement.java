package com.hotel.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Additional constraints from signed but incomplete deliveries. These fields
 * can veto a later receipt, never supply data to a posting or certify a receipt.
 */
@Embeddable
@Getter
@NoArgsConstructor
public class SePaySupplement {
    @Column(name = "supplement_amount")
    private Long amount;
    @Column(name = "supplement_reference", length = 255)
    private String reference;
    @Column(name = "supplement_time")
    private Instant occurred;
    @Column(name = "supplement_direction", length = 10)
    private String direction;
    @Column(name = "supplement_attempt", length = 48)
    private String attempt;

    public SePaySupplement(Long amount, String reference, Instant occurred, String direction, String attempt) {
        this.amount = amount;
        this.reference = reference;
        this.occurred = occurred;
        this.direction = direction;
        this.attempt = attempt;
    }
}
