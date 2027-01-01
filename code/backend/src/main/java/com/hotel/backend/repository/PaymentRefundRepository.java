package com.hotel.backend.repository;

import com.hotel.backend.constant.RefundStatus;
import com.hotel.backend.constant.RefundChannel;
import com.hotel.backend.entity.PaymentRefund;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.time.Instant;

public interface PaymentRefundRepository extends JpaRepository<PaymentRefund, String> {
    Optional<PaymentRefund> findByProofAsset_Id(Long assetId);


    boolean existsByRecipientId(String recipientId);
    boolean existsByRecipientIdAndIdNot(String recipientId, String refundId);

    // Lock and read the version in the same statement, including standalone refunds.
    // Outer fetch joins can cause Hibernate to read first and lock in a second query.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM PaymentRefund r WHERE r.id = :id")
    Optional<PaymentRefund> findByIdForUpdate(@Param("id") String id);

    // PostgreSQL cannot lock the nullable side of a LEFT JOIN. Hibernate
    // otherwise reads the old version first and only takes the lock afterwards.
    @Query(value = "SELECT id FROM payment_refunds WHERE id = :id FOR UPDATE", nativeQuery = true)
    Optional<String> lockStandaloneRefundId(@Param("id") String id);

    @Query("""
        SELECT COALESCE(directReservation.id, paymentReservation.id)
        FROM PaymentRefund r
        LEFT JOIN r.reservation directReservation
        LEFT JOIN r.paymentTransaction payment
        LEFT JOIN payment.reservation paymentReservation
        WHERE r.id = :id
    """)
    Optional<Long> findAggregateReservationId(@Param("id") String id);

    @Query("""
        SELECT payment.id
        FROM PaymentRefund r
        LEFT JOIN r.paymentTransaction payment
        WHERE r.id = :id
    """)
    Optional<String> findAggregatePaymentId(@Param("id") String id);

    @Query("SELECT r FROM PaymentRefund r LEFT JOIN FETCH r.paymentTransaction p LEFT JOIN FETCH p.reservation LEFT JOIN FETCH r.reservation LEFT JOIN FETCH r.recipient LEFT JOIN FETCH r.proofAsset "
            + "WHERE r.status IN :statuses AND r.recipientContactPaused = false ORDER BY r.updatedAt ASC")
    List<PaymentRefund> findOperationalQueue(@Param("statuses") Collection<RefundStatus> statuses);

    List<PaymentRefund> findByPaymentTransaction_RoomFolioCollectionId(Long collectionId);

    List<PaymentRefund> findByPaymentTransactionId(String paymentTransactionId);

    @Query("select r.refundCode from PaymentRefund r where r.id = :id")
    Optional<String> findCode(@Param("id") String id);

    Optional<PaymentRefund> findByRefundCode(String refundCode);

    Optional<PaymentRefund> findBySourceKey(String sourceKey);

    interface BankRefundMatch {
        String getRefundId();
        Long getExpectedAmount();
    }

    // The actual refund is first loaded under its aggregate lock by PaymentRefundService.
    @Query("SELECT r.id AS refundId, COALESCE(r.requestedAmount, r.amount) AS expectedAmount "
            + "FROM PaymentRefund r WHERE r.refundCode = :code AND r.channel = :channel AND r.status IN :statuses "
            + "AND (r.status <> 'AWAITING_CUSTOMER_INFO' OR r.cancellationId IS NOT NULL)")
    Optional<BankRefundMatch> findBankRefundForDebit(
            @Param("code") String code,
            @Param("channel") RefundChannel channel,
            @Param("statuses") Collection<RefundStatus> statuses);

    @Query("SELECT r.id FROM PaymentRefund r WHERE r.completionProviderEvent.id = :eventId AND r.status = :status")
    Optional<String> findRefundIdByCompletionEventAndStatus(
            @Param("eventId") String eventId, @Param("status") RefundStatus status);

    boolean existsByManualTransferReferenceAndIdNot(String manualTransferReference, String id);

    @Query("SELECT r FROM PaymentRefund r LEFT JOIN FETCH r.paymentTransaction p LEFT JOIN FETCH r.reservation reservation LEFT JOIN FETCH r.recipient "
            + "WHERE (reservation.id = :reservationId OR p.reservation.id = :reservationId) "
            + "AND r.channel = :channel AND r.status IN :statuses")
    List<PaymentRefund> findByReservationIdAndChannelAndStatusIn(
            @Param("reservationId") Long reservationId,
            @Param("channel") RefundChannel channel,
            @Param("statuses") Collection<RefundStatus> statuses);

    @Query("""
        SELECT COALESCE(SUM(r.amount), 0)
        FROM PaymentRefund r
        WHERE r.paymentTransaction.id = :paymentTransactionId
          AND r.status IN :statuses
    """)
    Long sumAmountByPaymentAndStatusIn(
            @Param("paymentTransactionId") String paymentTransactionId,
            @Param("statuses") Collection<RefundStatus> statuses);

    @Query("""
        SELECT r FROM PaymentRefund r
        LEFT JOIN FETCH r.paymentTransaction p
        LEFT JOIN FETCH r.reservation reservation
        LEFT JOIN FETCH r.recipient
        LEFT JOIN FETCH r.proofAsset
        WHERE reservation.id = :reservationId OR p.reservation.id = :reservationId
    """)
    List<PaymentRefund> findByReservationId(@Param("reservationId") Long reservationId);

    @Query("""
        SELECT DISTINCT r FROM PaymentRefund r
        LEFT JOIN FETCH r.paymentTransaction payment
        LEFT JOIN FETCH payment.reservation paymentReservation
        LEFT JOIN FETCH r.reservation directReservation
        LEFT JOIN FETCH r.recipient
        LEFT JOIN FETCH r.proofAsset
        WHERE directReservation.id IN :reservationIds
           OR paymentReservation.id IN :reservationIds
        ORDER BY r.createdAt, r.id
    """)
    List<PaymentRefund> findByReservationIds(
            @Param("reservationIds") Collection<Long> reservationIds);

    @Query("select r.id from PaymentRefund r where r.cancellationId is not null and r.status = 'AWAITING_CUSTOMER_INFO' "
            + "and r.recipient is null and r.recipientContactPaused = false and r.payoutReconciliationRequired = false "
            + "and r.requestedAtUtc between :earliest and :latest order by r.id")
    List<String> reminderCandidates(@Param("earliest") Instant earliest, @Param("latest") Instant latest);

    @Query("select distinct r.reservation.id from PaymentRefund r where r.status='AWAITING_CUSTOMER_INFO' "
            + "and r.recipientContactPaused = false and r.payoutReconciliationRequired = false and r.requestedAtUtc<=:cutoff")
    List<Long> overdueReservationIds(@Param("cutoff") Instant cutoff);

    List<PaymentRefund> findByStatusAndCompletedAtUtcGreaterThanEqualAndCompletedAtUtcLessThan(
            RefundStatus status,
            Instant from,
            Instant to);

    @Query("""
        SELECT COUNT(refund)
        FROM PaymentRefund refund
        WHERE refund.status = :status
          AND refund.completedAtUtc >= :from
          AND refund.completedAtUtc < :to
          AND NOT EXISTS (
              SELECT journal.id
              FROM FinancialJournalEntry journal
              WHERE journal.refund.id = refund.id
          )
    """)
    long countUnpostedCompletedRefunds(
            @Param("status") RefundStatus status,
            @Param("from") Instant from,
            @Param("to") Instant to);

    @Query("""
        SELECT COALESCE(SUM(COALESCE(refund.requestedAmount, refund.amount)), 0)
        FROM PaymentRefund refund
        WHERE refund.status IN :statuses
    """)
    Long sumOutstandingRequestedAmount(@Param("statuses") Collection<RefundStatus> statuses);
}
