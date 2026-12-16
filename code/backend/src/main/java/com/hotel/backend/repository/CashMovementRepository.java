package com.hotel.backend.repository;

import com.hotel.backend.constant.CashMovementSourceType;
import com.hotel.backend.constant.CashMovementType;
import com.hotel.backend.entity.CashMovement;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Collection;

import static com.hotel.backend.statistics.BusinessStatisticsQueryRepository.PAID_STATUSES;

public interface CashMovementRepository extends JpaRepository<CashMovement, Long> {

    Optional<CashMovement> findBySourceTypeAndSourceIdAndMovementType(
            CashMovementSourceType sourceType,
            String sourceId,
            CashMovementType movementType);

    List<CashMovement> findAllByCashierShiftIdOrderByOccurredAtUtcAscIdAsc(Long cashierShiftId);

    long countByCashierShiftId(Long cashierShiftId);

    @Query(value = """
            select coalesce(sum(case when direction = 'IN' then amount else -amount end), 0)
            from cash_movements
            where cashier_shift_id = :shiftId
            """, nativeQuery = true)
    BigDecimal calculateExpectedCash(@Param("shiftId") Long shiftId);

    @Query(value = """
            select s.id as "shiftId",
                   count(m.id) as "movementCount",
                   coalesce(sum(case when m.direction = 'IN' then m.amount else -m.amount end), 0)
                       as "expectedCash",
                   coalesce(sum(case when m.movement_type = 'CASH_PAYMENT' and m.direction = 'IN'
                                     then m.amount else 0 end), 0) as "cashIncome",
                   coalesce(sum(case when m.movement_type = 'CASH_REFUND' and m.direction = 'OUT'
                                     then m.amount else 0 end), 0) as "cashRefund",
                   (select coalesce(sum(coalesce(p.received_amount, p.amount, 0)), 0)
                    from payment_transactions p
                    where p.provider = 'SEPAY' and p.status in
                    """ + PAID_STATUSES + """
                      and p.paid_at_utc >= s.opened_at_utc
                      and p.paid_at_utc < coalesce(s.closed_at_utc, current_timestamp)) as "transferIncome",
                   (select coalesce(sum(coalesce(r.actual_refund_amount, r.requested_amount, r.amount, 0)), 0)
                    from payment_refunds r
                    where r.channel = 'MANUAL_BANK_TRANSFER' and r.status = 'SUCCEEDED'
                      and r.completed_at_utc >= s.opened_at_utc
                      and r.completed_at_utc < coalesce(s.closed_at_utc, current_timestamp)) as "transferRefund"
            from cashier_shifts s
            left join cash_movements m on m.cashier_shift_id = s.id
            where s.id in (:shiftIds)
            group by s.id, s.opened_at_utc, s.closed_at_utc
            """, nativeQuery = true)
    List<CashShiftMovementSummary> summarizeByCashierShiftIds(
            @Param("shiftIds") Collection<Long> shiftIds);

    interface CashShiftMovementSummary {
        Long getShiftId();
        Long getMovementCount();
        BigDecimal getExpectedCash();
        BigDecimal getCashIncome();
        BigDecimal getCashRefund();
        BigDecimal getTransferIncome();
        BigDecimal getTransferRefund();
    }
}
