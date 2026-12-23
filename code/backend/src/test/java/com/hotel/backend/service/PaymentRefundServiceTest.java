package com.hotel.backend.service;

import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.UserType;
import com.hotel.backend.dto.request.RefundQrReturnRequest;
import com.hotel.backend.entity.RefundRecipient;
import com.hotel.backend.entity.User;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.repository.PaymentProviderEventRepository;
import com.hotel.backend.constant.PaymentStatus;
import com.hotel.backend.constant.RefundStatus;
import com.hotel.backend.constant.RefundChannel;
import com.hotel.backend.constant.RefundSourceType;
import com.hotel.backend.constant.PaymentProviderEventStatus;
import com.hotel.backend.entity.PaymentRefund;
import com.hotel.backend.entity.PaymentProviderEvent;
import com.hotel.backend.entity.PaymentTransaction;
import com.hotel.backend.entity.Reservation;
import com.hotel.backend.repository.PaymentRefundRepository;
import com.hotel.backend.repository.PaymentTransactionRepository;
import com.hotel.backend.repository.RefundRecipientRepository;
import com.hotel.backend.repository.ReservationRepository;
import com.hotel.backend.repository.RoomHoldRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentRefundServiceTest {

    @Mock com.hotel.backend.config.SePayConfig sePayConfig;
    @Mock PaymentRefundRepository refundRepository;
    @Mock PaymentProviderEventRepository bankEvents;
    @Mock RefundRecipientRepository recipientRepository;
    @Mock PaymentTransactionRepository transactionRepository;
    @Mock ReservationRepository reservationRepository;
    @Mock RoomHoldRepository roomHoldRepository;
    @Mock ApplicationEventPublisher eventPublisher;
    @Mock RefundDataCipher refundDataCipher;
    @Mock ReservationAuditService reservationAuditService;
    @Mock MediaAssetService mediaAssetService;
    @Mock ReservationRefundSummaryEnricher refundSummaryEnricher;
    @Mock FinancialJournalService financialJournalService;
    @Spy RefundLedgerCalculator ledgerCalculator = new RefundLedgerCalculator();
    @InjectMocks PaymentRefundService refundService;

    @Mock CashierShiftService drawers;
    @Mock StaySettlementService settlement;
    @Mock org.springframework.beans.factory.ObjectProvider<CheckoutProjectionPort> checkout;
    @Mock CheckoutProjectionPort projection;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true,false})
    void oldProposalCannotStartAfterInvoiceOrConsumePrivateCreditWithoutASource(boolean invoiced) {
        var stay = new Reservation();
        stay.setId(15L);
        stay.setStatus(invoiced ? com.hotel.backend.constant.ReservationStatus.CHECKED_OUT
                : com.hotel.backend.constant.ReservationStatus.CHECKED_IN);
        var user = new User();
        user.setId(3L);
        user.setType(UserType.ADMIN);
        var proposal = PaymentRefund.builder().id("old").reservation(stay).version(2L)
                .sourceType(RefundSourceType.ACCEPTED_ALLOCATION).amount(100000L)
                .status(RefundStatus.REQUESTED).channel(RefundChannel.CASH_AT_COUNTER).build();
        when(refundRepository.findByIdForUpdate("old")).thenReturn(Optional.of(proposal));
        when(drawers.lockCashOperator(user)).thenReturn(user);
        org.springframework.test.util.ReflectionTestUtils.setField(refundService, "settlements", settlement);
        if (!invoiced) {
            when(settlement.managed(15L)).thenReturn(true);
            org.mockito.Mockito.lenient().when(checkout.getObject()).thenReturn(projection);
        }
        var reason = assertThrows(AppException.class, () -> refundService.beginCashPayout("old", new com.hotel.backend.dto.request.CashDeskRequest(2L, "nt4-test-unique-page-012345678901234", null, false, null, null), user));
        assertEquals(com.hotel.backend.exception.ErrorCode.DUPLICATE_RESOURCE, reason.getErrorCode());
        assertNull(proposal.getPayoutStartedAt());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void legacyExcessCannotUseAnUnboundOrAnotherRefundsAccount(boolean belongsToOther) {
        var stay = new Reservation();
        stay.setId(91L);
        var previous = PaymentRefund.builder().id("A").reservation(stay).build();
        var account = RefundRecipient.builder().id("acct").reservation(stay)
                .paymentRefund(belongsToOther ? previous : null).bankCode("TPB").build();
        var next = PaymentRefund.builder().id("B").reservation(stay).refundCode("RF0123456789ABCDEF")
                .channel(RefundChannel.MANUAL_BANK_TRANSFER).sourceType(RefundSourceType.UNACCEPTED_PAYMENT)
                .status(RefundStatus.REQUESTED).amount(100000L).recipient(account).build();
        when(refundRepository.findById("B")).thenReturn(Optional.of(next));
        assertThrows(AppException.class, () -> refundService.getManualDetails("B"));
        assertNull(next.getPayoutStartedAt());
        assertSame(account, next.getRecipient());
    }

    @Test
    void checkoutRevisionDistinguishesTwoUnpaidStaysAndPreservesIssuedQr() {
        var first = refundService.checkoutFunds(31L).revision();
        var second = refundService.checkoutFunds(32L).revision();
        org.junit.jupiter.api.Assertions.assertNotEquals(first, second);
        assertEquals(first, refundService.checkoutFunds(31L).revision());

        Reservation stay = new Reservation();
        stay.setId(31L);
        var intent = PaymentTransaction.builder().id("issued").reservation(stay)
                .confirmedRevision(PaymentRefundService.paymentRevision(List.of(), List.of())).build();
        assertEquals(first, refundService.revisionBeforeQr(intent));
        org.junit.jupiter.api.Assertions.assertTrue(refundService.hasCurrentQrRevision(intent));
        intent.setConfirmedRevision(second);
        org.junit.jupiter.api.Assertions.assertFalse(refundService.hasCurrentQrRevision(intent));
        intent.setConfirmedRevision(first);
        org.junit.jupiter.api.Assertions.assertTrue(refundService.hasCurrentQrRevision(intent));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void originalMemoArrivingBetweenQueriesCannotReopenAPayout(boolean details) {
        var refund = PaymentRefund.builder().id("held").refundCode("RF0123456789ABCDEF")
                .channel(RefundChannel.MANUAL_BANK_TRANSFER).status(RefundStatus.REQUESTED)
                .amount(35000L).requestedAmount(35000L).payoutStartedAt(java.time.Instant.now()).build();
        refund.setRecipient(RefundRecipient.builder().id("recipient").paymentRefund(refund)
                .bankCode("VCB").accountHolderCiphertext("name").accountNumberCiphertext("number").build());
        // The original webhook commits its RF after the first read. At no
        // point does the event lack both forms of evidence.
        var replayed = new java.util.concurrent.atomic.AtomicBoolean(false);
        org.mockito.Mockito.lenient().when(bankEvents.hasOutgoingRefundEvidence(refund.getRefundCode()))
                .thenAnswer(invocation -> replayed.getAndSet(true));
        when(bankEvents.legacyPayoutHold(refund)).thenAnswer(invocation -> !replayed.getAndSet(true));
        if (!details) {
            assertEquals(true, refundService.hasOutgoingEvidence(refund));
            return;
        }
        org.mockito.Mockito.lenient().when(sePayConfig.getQrBaseUrl()).thenReturn("http://127.0.0.1/qa");
        org.mockito.Mockito.lenient().when(refundDataCipher.decrypt("number")).thenReturn("00000");
        org.mockito.Mockito.lenient().when(refundDataCipher.decrypt("name")).thenReturn("QA");
        when(refundRepository.findById("held")).thenReturn(Optional.of(refund));
        var result = refundService.getManualDetails("held");
        assertNull(result.getRefundQrCodeUrl());
        assertEquals(true, result.isPayoutReconciliationRequired());
        assertEquals(false, result.isCanRequestRecipientCorrection());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(RefundQrReturnRequest.TransferState.class)
    void unresolvedDebitPreservesTheOnlyOriginalPayoutTimestamp(RefundQrReturnRequest.TransferState state) {
        var opened = java.time.Instant.now().minusSeconds(3600);
        var refund = PaymentRefund.builder().id("old").version(2L).refundCode("RF0123456789ABCDEF")
                .channel(RefundChannel.MANUAL_BANK_TRANSFER).status(RefundStatus.REQUESTED)
                .amount(35000L).requestedAmount(35000L).recipient(RefundRecipient.builder().id("recipient").build())
                .manualFallbackOpenedAtUtc(opened).build();
        var request = new RefundQrReturnRequest();
        request.setRefundVersion(2L);
        request.setTransferState(state);
        var admin = new User();
        admin.setType(UserType.ADMIN);
        when(refundRepository.findByIdForUpdate("old")).thenReturn(Optional.of(refund));
        org.mockito.Mockito.lenient().when(bankEvents.legacyPayoutHold(refund))
                .thenAnswer(invocation -> opened.equals(refund.getManualFallbackOpenedAtUtc()));
        assertThrows(AppException.class, () -> refundService.returnToQr("old",request,admin));
        assertEquals(opened,refund.getManualFallbackOpenedAtUtc());
        org.mockito.Mockito.verify(refundRepository,org.mockito.Mockito.never()).saveAndFlush(any());
    }

    @Test
    void unmatchedEventRefundDoesNotCreateSyntheticReservationOrPayment() {
        PaymentProviderEvent event = PaymentProviderEvent.builder()
                .id("unmatched-event")
                .provider(PaymentProvider.SEPAY)
                .status(PaymentProviderEventStatus.REVIEW_REQUIRED)
                .amount(220_000L)
                .build();
        when(refundRepository.findBySourceKey("unmatched:unmatched-event"))
                .thenReturn(Optional.empty());
        when(refundRepository.save(any(PaymentRefund.class))).thenAnswer(invocation -> {
            PaymentRefund refund = invocation.getArgument(0);
            refund.setId("refund-unmatched");
            return refund;
        });

        var response = refundService.requestUnmatchedEventRefund(
                event,
                RefundChannel.MANUAL_BANK_TRANSFER,
                "Hoàn khoản không xác định booking",
                "review-staff");

        assertEquals("refund-unmatched", response.getRefundId());
        assertNull(response.getBookingId());
        assertNull(response.getTransactionId());
        assertEquals(RefundSourceType.UNMATCHED_TRANSFER, response.getSourceType());
        assertEquals(220_000L, response.getRequestedAmount());
        org.mockito.ArgumentCaptor<PaymentRefund> captor =
                org.mockito.ArgumentCaptor.forClass(PaymentRefund.class);
        verify(refundRepository).save(captor.capture());
        assertNull(captor.getValue().getReservation());
        assertNull(captor.getValue().getPaymentTransaction());
        assertSame(event, captor.getValue().getProviderEvent());
    }

    @Test
    void netPaidReservesBothProcessingAndCompletedRefunds() {
        Long reservationId = 11L;
        PaymentTransaction paid = PaymentTransaction.builder()
                .status(PaymentStatus.SUCCESS)
                .amount(100_000L)
                .build();
        PaymentRefund processing = PaymentRefund.builder()
                .status(RefundStatus.PROCESSING)
                .amount(30_000L)
                .build();
        PaymentRefund succeeded = PaymentRefund.builder()
                .status(RefundStatus.SUCCEEDED)
                .amount(20_000L)
                .build();

        when(transactionRepository.findByReservationId(reservationId)).thenReturn(List.of(paid));
        when(refundRepository.findByReservationId(reservationId))
                .thenReturn(List.of(processing, succeeded));

        assertEquals(50_000L, refundService.getNetPaidAmount(reservationId));
    }

    @Test
    void netPaidFallsBackToLegacyCompletedRefundWithoutSubtractingTwice() {
        Long reservationId = 12L;
        PaymentTransaction legacyRefunded = PaymentTransaction.builder()
                .id("legacy-payment")
                .status(PaymentStatus.REFUNDED)
                .amount(100_000L)
                .refundAmount(30_000L)
                .build();

        when(transactionRepository.findByReservationId(reservationId))
                .thenReturn(List.of(legacyRefunded));
        when(refundRepository.findByReservationId(reservationId)).thenReturn(List.of());

        assertEquals(70_000L, refundService.getNetPaidAmount(reservationId));
    }

    @Test
    void outstandingReservedAmountExcludesOnlyCompletedRefunds() {
        Long reservationId = 14L;
        when(refundRepository.findByReservationId(reservationId)).thenReturn(List.of(
                PaymentRefund.builder().status(RefundStatus.REQUESTED).amount(30_000L).build(),
                PaymentRefund.builder().status(RefundStatus.FAILED).amount(10_000L).build(),
                PaymentRefund.builder().status(RefundStatus.SUCCEEDED).amount(20_000L).build()));

        assertEquals(40_000L, refundService.getOutstandingReservedRefundAmount(reservationId));
    }

    @Test
    void completedPartialRefundKeepsPaymentSuccessful() {
        PaymentTransaction payment = PaymentTransaction.builder()
                .id("partial-refund-payment")
                .provider(PaymentProvider.SEPAY)
                .status(PaymentStatus.REFUND_PENDING)
                .amount(100_000L)
                .build();
        PaymentRefund completed = PaymentRefund.builder()
                .paymentTransaction(payment)
                .channel(com.hotel.backend.constant.RefundChannel.MANUAL_BANK_TRANSFER)
                .status(RefundStatus.SUCCEEDED)
                .amount(30_000L)
                .completedAt(java.time.LocalDateTime.now())
                .build();
        when(refundRepository.findByPaymentTransactionId(payment.getId()))
                .thenReturn(List.of(completed));

        refundService.syncLegacyPaymentState(payment);

        assertEquals(PaymentStatus.SUCCESS, payment.getStatus());
        assertEquals(30_000L, payment.getRefundAmount());
        assertNull(payment.getRefundCompletedAt());
        verify(transactionRepository).save(payment);
    }

    @Test
    void failedRefundKeepsPaymentRefundPending() {
        PaymentTransaction payment = PaymentTransaction.builder()
                .id("failed-refund-payment")
                .provider(PaymentProvider.SEPAY)
                .status(PaymentStatus.REFUND_PENDING)
                .amount(100_000L)
                .build();
        PaymentRefund failed = PaymentRefund.builder()
                .paymentTransaction(payment)
                .channel(com.hotel.backend.constant.RefundChannel.MANUAL_BANK_TRANSFER)
                .status(RefundStatus.FAILED)
                .amount(30_000L)
                .build();
        when(refundRepository.findByPaymentTransactionId(payment.getId()))
                .thenReturn(List.of(failed));

        refundService.syncLegacyPaymentState(payment);

        assertEquals(PaymentStatus.REFUND_PENDING, payment.getStatus());
        assertEquals(30_000L, payment.getRefundAmount());
        assertNull(payment.getRefundCompletedAt());
        verify(transactionRepository).save(payment);
    }

    @Test
    void completedFullRefundMarksPaymentRefunded() {
        PaymentTransaction payment = PaymentTransaction.builder()
                .id("full-refund-payment")
                .provider(PaymentProvider.SEPAY)
                .status(PaymentStatus.REFUND_PENDING)
                .amount(100_000L)
                .build();
        java.time.LocalDateTime completedAt = java.time.LocalDateTime.now();
        PaymentRefund completed = PaymentRefund.builder()
                .paymentTransaction(payment)
                .channel(com.hotel.backend.constant.RefundChannel.MANUAL_BANK_TRANSFER)
                .status(RefundStatus.SUCCEEDED)
                .amount(100_000L)
                .completedAt(completedAt)
                .build();
        when(refundRepository.findByPaymentTransactionId(payment.getId()))
                .thenReturn(List.of(completed));

        refundService.syncLegacyPaymentState(payment);

        assertEquals(PaymentStatus.REFUNDED, payment.getStatus());
        assertEquals(100_000L, payment.getRefundAmount());
        assertEquals(completedAt, payment.getRefundCompletedAt());
        verify(transactionRepository).save(payment);
    }

    @Test
    void publicRefundSummarySeparatesCompletedAndOutstandingAmounts() {
        String paymentId = "mixed-refund-payment";
        PaymentRefund completed = PaymentRefund.builder()
                .channel(com.hotel.backend.constant.RefundChannel.MANUAL_BANK_TRANSFER)
                .status(RefundStatus.SUCCEEDED)
                .amount(20_000L)
                .updatedAt(java.time.LocalDateTime.now().minusMinutes(1))
                .build();
        PaymentRefund pending = PaymentRefund.builder()
                .channel(com.hotel.backend.constant.RefundChannel.MANUAL_BANK_TRANSFER)
                .status(RefundStatus.READY_FOR_MANUAL_TRANSFER)
                .amount(10_000L)
                .updatedAt(java.time.LocalDateTime.now())
                .build();
        when(refundRepository.findByPaymentTransactionId(paymentId))
                .thenReturn(List.of(completed, pending));

        PaymentRefundService.PaymentRefundSummary summary =
                refundService.getPaymentRefundSummary(paymentId);

        assertEquals(20_000L, summary.completedAmount());
        assertEquals(10_000L, summary.outstandingAmount());
        assertEquals(com.hotel.backend.constant.RefundChannel.MANUAL_BANK_TRANSFER,
                summary.latestChannel());
        assertEquals(RefundStatus.READY_FOR_MANUAL_TRANSFER, summary.latestStatus());
    }

    @Test
    void allocationFailsClosedWhenLegacyCompletedRefundHasNoLedger() {
        Long reservationId = 13L;
        Reservation reservation = new Reservation();
        reservation.setId(reservationId);
        PaymentTransaction legacyRefunded = PaymentTransaction.builder()
                .id("legacy-unmigrated")
                .reservation(reservation)
                .txnRef("LEGACY-UNMIGRATED")
                .provider(PaymentProvider.SEPAY)
                .status(PaymentStatus.REFUNDED)
                .amount(100_000L)
                .refundAmount(30_000L)
                .build();

        when(reservationRepository.findByIdForUpdate(reservationId))
                .thenReturn(Optional.of(reservation));
        when(transactionRepository.findByReservationId(reservationId))
                .thenReturn(List.of(legacyRefunded));
        when(recipientRepository.findFirstByReservationIdAndStatusInOrderByCreatedAtDesc(
                org.mockito.ArgumentMatchers.eq(reservationId), org.mockito.ArgumentMatchers.any()))
                .thenReturn(Optional.empty());
        when(refundRepository.findByPaymentTransactionId(legacyRefunded.getId()))
                .thenReturn(List.of());

        assertThrows(RuntimeException.class, () -> refundService.requestReservationRefund(
                reservationId, 70_000L,
                "Không được hoàn trùng dữ liệu cũ", "unit_test"));
    }

    @Test
    void staleWindowOfSameCashierCannotBeInstructedToHandOverAgain() {
        var actor = User.builder().type(UserType.STAFF).username("desk").build();
        actor.setId(7L);
        var held = PaymentRefund.builder().id("active").amount(100000L).version(3L)
                .channel(RefundChannel.CASH_AT_COUNTER).status(RefundStatus.REQUESTED)
                .cashClaimUserId(7L).cashClaimShiftId(12L)
                .payoutStartedAt(java.time.Instant.now()).payoutStartedBy("desk").build();
        when(refundRepository.findByIdForUpdate("active")).thenReturn(Optional.of(held));
        when(drawers.lockCashOperator(actor)).thenReturn(actor);
        org.mockito.Mockito.lenient().when(drawers.requireFundedDrawer(actor, held)).thenReturn(12L);
        var error = assertThrows(AppException.class, () -> refundService.beginCashPayout("active", new com.hotel.backend.dto.request.CashDeskRequest(2L, "nt4-test-unique-page-012345678901234", null, false, null, null), actor));
        assertEquals(com.hotel.backend.exception.ErrorCode.DUPLICATE_RESOURCE, error.getErrorCode());
        assertEquals(7L, held.getCashClaimUserId());
        assertEquals(12L, held.getCashClaimShiftId());
        assertNull(held.getActualRefundAmount());
    }

    @Test
    void staleClientWithoutDrawerCannotBindToNewShift() {
        var actor = User.builder().type(UserType.STAFF).username("desk").build();
        actor.setId(7L);
        var r = PaymentRefund.builder().id("changed").amount(100000L).version(3L)
                .channel(RefundChannel.CASH_AT_COUNTER).status(RefundStatus.REQUESTED).build();
        when(refundRepository.findByIdForUpdate("changed")).thenReturn(Optional.of(r));
        when(drawers.lockCashOperator(actor)).thenReturn(actor);
        when(drawers.cashPosition(org.mockito.ArgumentMatchers.same(actor), org.mockito.ArgumentMatchers.same(r), org.mockito.ArgumentMatchers.nullable(String.class))).thenReturn(new CashierShiftService.Position(12L, 100000L, false));
        var req = new com.hotel.backend.dto.request.CashDeskRequest(3L, "nt4-test-unique-page-012345678901234", null, false, null, null);
        var error = assertThrows(AppException.class, () -> refundService.beginCashPayout("changed", req, actor));
        assertEquals(com.hotel.backend.exception.ErrorCode.DUPLICATE_RESOURCE, error.getErrorCode());
        assertNull(r.getCashClaimUserId());
        assertNull(r.getCashClaimShiftId());
    }

    @Test
    void cannotAttestDeliveryBeforeTakingResponsibility() {
        var actor = User.builder().type(UserType.STAFF).username("desk").build();
        actor.setId(7L);
        var page = "nt4-test-unique-page-012345678901234";
        String hash = org.springframework.test.util.ReflectionTestUtils.invokeMethod(PaymentRefundService.class, "pageDigest", page);
        var r = PaymentRefund.builder().id("retroactive").amount(100000L).version(3L)
                .channel(RefundChannel.CASH_AT_COUNTER).status(RefundStatus.REQUESTED)
                .payoutStartedAt(java.time.Instant.now()).cashClaimUserId(7L).cashClaimShiftId(12L)
                .cashScreenHash(hash).cashSource("DRAWER").build();
        when(refundRepository.findByIdForUpdate("retroactive")).thenReturn(Optional.of(r));
        when(drawers.lockCashOperator(actor)).thenReturn(actor);
        org.mockito.Mockito.lenient().when(refundRepository.save(r)).thenReturn(r);
        org.mockito.Mockito.lenient().when(drawers.requireFundedDrawer(actor,r)).thenReturn(12L);
        var request = new com.hotel.backend.dto.request.CashRefundCompleteRequest();
        request.setConfirmed(true);
        request.setVersion(3L);
        request.setScreen(page);
        request.setRefundedAt(java.time.LocalDateTime.of(2020,1,1,0,0));
        assertThrows(AppException.class, () -> refundService.completeCashAtCounter(r.getId(), request, actor));
        assertNull(r.getActualRefundAmount());
        verify(financialJournalService, org.mockito.Mockito.never()).postRefund(any());
    }

    @Test void expiredQrAllowsOnlyAnUncertainResultReport() {
        var stay = new Reservation();
        stay.setId(30L);
        var p = PaymentTransaction.builder().id("in").provider(com.hotel.backend.constant.PaymentProvider.SEPAY)
                .purpose(com.hotel.backend.constant.PaymentPurpose.FINAL_PAYMENT)
                .receivedAmount(2000001L).expectedAmount(2000000L).reservation(stay).build();
        var r = PaymentRefund.builder().id("expired").paymentTransaction(p).refundCode("RF0123456789ABCDEF")
                .sourceType(RefundSourceType.CHECKOUT_OVERPAYMENT).channel(RefundChannel.MANUAL_BANK_TRANSFER)
                .status(RefundStatus.REQUESTED).amount(1L).requestedAmount(1L).payoutStartedAt(java.time.Instant.now().minusSeconds(10))
                .bankPayoutUserId(3L).build();
        var now = java.time.Instant.now();
        r.setRecipient(RefundRecipient.builder().id("recipient").reservation(stay).paymentRefund(r)
                .bankCode("VCB").accountHolderCiphertext("name").accountNumberCiphertext("number").build());
        r.setPayoutEvidence(new com.hotel.backend.entity.PayoutEvidence("expired","in",30L,1L,"MANUAL_BANK_TRANSFER",
                "src","A","proxy-B","B","receipt","authority",now.minusSeconds(1),"recipient",3L,now.minusSeconds(20),false,null));
        when(refundRepository.findById("expired")).thenReturn(Optional.of(r));
        var actor = User.builder().username("desk").type(UserType.STAFF).status(com.hotel.backend.constant.UserStatus.ACTIVE).build();
        actor.setId(3L);
        var before = (com.hotel.backend.dto.response.ManualRefundDetailsResponse)
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(refundService, "manualDetails", "expired", actor, "nt4-test-unique-page-012345678901234");
        assertEquals(true,before.isPayoutReconciliationRequired());
        assertEquals(true,before.isMayReportUnknown());
        assertNull(before.getRefundQrCodeUrl());
        r.setPayoutReconciliationRequired(true);
        var after = (com.hotel.backend.dto.response.ManualRefundDetailsResponse)
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(refundService, "manualDetails", "expired", actor, "nt4-test-unique-page-012345678901234");
        assertEquals(false,after.isMayReportUnknown());
        assertNull(after.getRefundQrCodeUrl());
    }

    @Test
    void lateDebitAfterReissueBlocksBothCashHandoverAndPayment() {
        var actor = User.builder().type(UserType.STAFF).username("counter").build();
        actor.setId(7L);
        String screen = "nt4-test-unique-page-012345678901234";
        String hash = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                PaymentRefundService.class, "pageDigest", screen);
        var r = PaymentRefund.builder().id("reissued").refundCode("RF0000000000000001")
                .status(RefundStatus.REQUESTED).channel(RefundChannel.CASH_AT_COUNTER)
                .amount(1L).requestedAmount(1L).version(4L).cashClaimShiftId(12L).cashClaimUserId(7L)
                .cashScreenHash(hash).cashSource("DRAWER").payoutStartedAt(java.time.Instant.now().minusSeconds(6)).build();
        when(refundRepository.findByIdForUpdate(r.getId())).thenReturn(Optional.of(r));
        when(drawers.lockCashOperator(actor)).thenReturn(actor);
        // The old QR event is on the review queue. It cannot settle the cash leg.
        when(bankEvents.blocksPayout(r)).thenCallRealMethod();
        when(bankEvents.hasOutgoingRefundEvidence(r.getRefundCode())).thenReturn(true);
        var begin = new com.hotel.backend.dto.request.CashDeskRequest(4L,screen,null,false,null,12L);
        var blocked = assertThrows(AppException.class, () -> refundService.beginCashPayout(r.getId(),begin,actor));
        assertEquals(com.hotel.backend.exception.ErrorCode.DUPLICATE_RESOURCE,blocked.getErrorCode());
        var cash = new com.hotel.backend.dto.request.CashRefundCompleteRequest();
        cash.setConfirmed(true);
        cash.setVersion(4L);
        cash.setScreen(screen);
        assertThrows(AppException.class, () -> refundService.completeCashAtCounter(r.getId(),cash,actor));
        assertEquals(12L,r.getCashClaimShiftId());
        assertEquals(7L,r.getCashClaimUserId());
        assertEquals(RefundStatus.REQUESTED,r.getStatus());
        assertNull(r.getActualRefundAmount());
        verify(financialJournalService,org.mockito.Mockito.never()).postRefund(any());
    }

    @Test
    void invalidMandateCannotReplaceProofCompleteManuallyOrReturnToActiveQr() {
        var actor = User.builder().type(UserType.ADMIN).username("manager").build();
        actor.setId(3L);
        var now = java.time.Instant.now();
        var stay = new Reservation();
        stay.setId(30L);
        var p = PaymentTransaction.builder().id("in").provider(com.hotel.backend.constant.PaymentProvider.SEPAY)
                .purpose(com.hotel.backend.constant.PaymentPurpose.FINAL_PAYMENT)
                .receivedAmount(2000001L).expectedAmount(2000000L).reservation(stay).build();
        var r = PaymentRefund.builder().id("draft").paymentTransaction(p).refundCode("RF0123456789ABCDEF")
                .sourceType(RefundSourceType.CHECKOUT_OVERPAYMENT).channel(RefundChannel.MANUAL_BANK_TRANSFER)
                .status(RefundStatus.REQUESTED).amount(1L).requestedAmount(1L).version(2L)
                .payoutStartedAt(now.minusSeconds(10)).bankPayoutUserId(3L)
                .manualFallbackOpenedAtUtc(now.minusSeconds(8)).build();
        var old = new com.hotel.backend.entity.MediaAsset();
        old.setId(111L);
        r.setProofAsset(old);
        r.setRecipient(RefundRecipient.builder().id("recipient").reservation(stay).paymentRefund(r)
                .bankCode("VCB").accountHolderCiphertext("name").accountNumberCiphertext("number").build());
        r.setPayoutEvidence(new com.hotel.backend.entity.PayoutEvidence("draft","in",30L,1L,"MANUAL_BANK_TRANSFER",
                "src","A","proxy-B","B","receipt","authority",now.minusSeconds(1),"recipient",3L,now.minusSeconds(20),false,null));
        when(refundRepository.findByIdForUpdate(r.getId())).thenReturn(Optional.of(r));
        var manual = new com.hotel.backend.dto.request.ManualRefundCompleteRequest();
        manual.setRefundVersion(2L);
        manual.setFallbackReason("QA test");
        var back = new com.hotel.backend.dto.request.RefundQrReturnRequest();
        back.setTransferState(com.hotel.backend.dto.request.RefundQrReturnRequest.TransferState.NOT_SENT);
        back.setRefundVersion(2L);
        var reason = assertThrows(AppException.class, () -> PayoutAuthority.require(r)).getMessage();
        assertEquals(reason,assertThrows(AppException.class, () ->
                refundService.attachManualTransferProof(r.getId(),112L,111L,"correct receipt",actor)).getMessage());
        assertEquals(reason,assertThrows(AppException.class, () ->
                refundService.completeManualTransfer(r.getId(),manual,actor)).getMessage());
        assertEquals(reason,assertThrows(AppException.class, () -> refundService.returnToQr(r.getId(),back,actor)).getMessage());
        assertSame(old,r.getProofAsset());
        assertEquals(true,r.isManualFallbackOpen());
        assertNull(r.getActualRefundAmount());
        verify(financialJournalService,org.mockito.Mockito.never()).postRefund(any());
    }

    @Test
    void managerMustNotSeeTakeoverWhenDebitArrivesDuringClaim() {
        var actor = User.builder().type(UserType.ADMIN).username("manager").build();
        actor.setId(9L);
        var stay = Reservation.builder().status(com.hotel.backend.constant.ReservationStatus.CHECKED_IN).build();
        stay.setId(23L);
        var r = PaymentRefund.builder().id("reissue").refundCode("RF0000000000000002")
                .reservation(stay).status(RefundStatus.REQUESTED).channel(RefundChannel.CASH_AT_COUNTER)
                .amount(1L).requestedAmount(1L).version(4L).cashClaimShiftId(12L).cashClaimUserId(7L)
                .cashSource("DRAWER").payoutStartedAt(java.time.Instant.now()).build();
        when(refundRepository.findByIdForUpdate(r.getId())).thenReturn(Optional.of(r));
        when(drawers.lockCashOperator(actor)).thenReturn(actor);
        when(drawers.cashPosition(actor, r, null)).thenReturn(new CashierShiftService.Position(null, null, false));
        var screen = java.util.UUID.randomUUID().toString();
        assertEquals(true, refundService.cashStatus(r.getId(), screen, actor).isCashReleaseAllowed());
        when(bankEvents.blocksPayout(r)).thenCallRealMethod();
        when(bankEvents.hasOutgoingRefundEvidence(r.getRefundCode())).thenReturn(true);
        var stopped = refundService.cashStatus(r.getId(), screen, actor);
        assertEquals(false, stopped.isCashReleaseAllowed());
        assertEquals(false, stopped.isMayHandOver());
        assertEquals(7L, r.getCashClaimUserId());
        assertEquals(12L, r.getCashClaimShiftId());
    }
}
