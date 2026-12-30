package com.hotel.backend.repository;

import com.hotel.backend.entity.CancellationDebitDecision;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;

public interface CancellationDebitDecisionRepository extends JpaRepository<CancellationDebitDecision, Long> {
    List<CancellationDebitDecision> findByRefundIdOrderById(String refundId);
    boolean existsByEvidenceKey(String evidenceKey);
}
