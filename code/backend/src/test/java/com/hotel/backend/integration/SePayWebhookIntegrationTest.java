package com.hotel.backend.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.RefundChannel;
import com.hotel.backend.constant.RefundCompletionMethod;
import com.hotel.backend.constant.RefundSourceType;
import com.hotel.backend.constant.RefundStatus;
import com.hotel.backend.constant.ReservationStatus;
import com.hotel.backend.constant.TokenType;
import com.hotel.backend.constant.UserStatus;
import com.hotel.backend.constant.UserType;
import com.hotel.backend.entity.PaymentRefund;
import com.hotel.backend.entity.PaymentProviderEvent;
import com.hotel.backend.entity.CustomerProfile;
import com.hotel.backend.entity.Reservation;
import com.hotel.backend.entity.User;
import com.hotel.backend.entity.UserToken;
import com.hotel.backend.repository.FinancialJournalEntryRepository;
import com.hotel.backend.repository.ReservationAuditLogRepository;
import com.hotel.backend.repository.MediaAssetRepository;
import com.hotel.backend.constant.MediaAssetStatus;
import com.hotel.backend.repository.UserRepository;
import com.hotel.backend.repository.UserTokenRepository;
import com.hotel.backend.service.AuthRateLimitService;
import com.hotel.backend.service.JwtService;
import com.hotel.backend.constant.PaymentProviderEventStatus;
import com.hotel.backend.dto.response.SePayApiTransaction;
import com.hotel.backend.repository.PaymentProviderEventRepository;
import com.hotel.backend.repository.PaymentRefundRepository;
import com.hotel.backend.repository.PaymentTransactionRepository;
import com.hotel.backend.repository.ReservationRepository;
import com.hotel.backend.repository.CustomerProfileRepository;
import com.hotel.backend.service.ReservationCancellationService;
import com.hotel.backend.service.SePayService;
import com.hotel.backend.service.SePayEventIdentity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Exercises real security filters, raw-body authentication and durable ingestion.
 * No test-level transaction: REQUIRES_NEW event writes must actually commit.
 * This dedicated in-memory database is dropped when this context is closed.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:sepay-webhook-integration;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "app.seed.master-data-enabled=false",
        "app.seed.demo-users-enabled=false",
        "sepay.merchant-bank-account=012345678901",
        "sepay.webhook-api-key=",
        "sepay.webhook-secret=local-sepay-route-test-only",
        "sepay.webhook-timestamp-tolerance-seconds=300"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SePayWebhookIntegrationTest implements RefundDebitQueryContract {
    @Autowired ReservationAuditLogRepository auditLogs;
    @Autowired MediaAssetRepository mediaAssets;
    private static final String ROUTE = "/api/payments/sepay/webhook";
    private static final String SECRET = "local-sepay-route-test-only";
    private static final String ACCOUNT = "012345678901";
    private static final AtomicLong IDS = new AtomicLong(8_900_000);

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired PaymentProviderEventRepository events;
    @Autowired PaymentTransactionRepository payments;
    @Autowired PaymentRefundRepository refunds;
    @Autowired ReservationRepository reservations;
    @Autowired CustomerProfileRepository profiles;
    @Autowired ReservationCancellationService cancellations;
    @Autowired SePayService sePayService;
    @Autowired SePayEventIdentity identity;
    @Autowired UserRepository users;
    @Autowired UserTokenRepository sessions;
    @Autowired JwtService jwt;
    @Autowired FinancialJournalEntryRepository journal;
    @Autowired AuthRateLimitService rateLimits;

    @AfterEach
    void clearMockClientUsageBetweenIndependentScenarios() {
        // All MockMvc cases share the same loopback address. Keep the real limit
        // within each scenario, including concurrent and repeated deliveries.
        rateLimits.reset("sepay-webhook-ip:127.0.0.1");
    }

    @Test
    void unsignedRequestIsRejectedBeforeAnyFinancialWrite() throws Exception {
        Counts before = counts();
        mvc.perform(post(ROUTE).contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false));
        assertEquals(before, counts());
    }

    @Test
    void tamperedRawBodyCannotReuseValidSignature() throws Exception {
        Counts before = counts();
        byte[] body = mapper.writeValueAsBytes(transfer(ACCOUNT));
        String timestamp = timestamp();
        // Even semantically equivalent JSON must have a signature over its exact bytes.
        byte[] tampered = (new String(body, StandardCharsets.UTF_8) + " ")
                .getBytes(StandardCharsets.UTF_8);
        mvc.perform(post(ROUTE).contentType("application/json").content(tampered)
                        .header("X-SePay-Timestamp", timestamp)
                        .header("X-SePay-Signature", sign(body, timestamp)))
                .andExpect(status().isUnauthorized());
        assertEquals(before, counts());
    }

    @Test
    void expiredSignedRequestIsRejectedBeforeIngestion() throws Exception {
        Counts before = counts();
        signed(mapper.writeValueAsBytes(transfer(ACCOUNT)),
                Long.toString(Instant.now().minusSeconds(600).getEpochSecond()))
                .andExpect(status().isUnauthorized());
        assertEquals(before, counts());
    }

    @Test
    void validSignatureCannotBypassMerchantAccountValidation() throws Exception {
        Counts before = counts();
        signed(mapper.writeValueAsBytes(transfer("999999999999")), timestamp())
                .andExpect(status().isBadRequest());
        assertEquals(before, counts());
    }

    @Test
    void signedProviderConnectivityProbeDoesNotCreateFinancialRecords() throws Exception {
        Counts before = counts();
        Map<String, Object> probe = transfer("0000000000");
        probe.put("id", 0);
        probe.put("gateway", "SePay");
        probe.put("code", "SEPAYTEST");
        probe.put("content", "SEPAY TEST WEBHOOK");
        probe.put("description", "SePay test webhook delivery");
        probe.put("referenceCode", "TEST-CONTROLLED-CONNECTIVITY");
        signed(mapper.writeValueAsBytes(probe), timestamp())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
        assertEquals(before, counts());
    }

    @Test
    void signedUnmatchedTransferAndDuplicatePersistExactlyOneReviewEvent() throws Exception {
        Counts before = counts();
        Map<String, Object> transfer = transfer(ACCOUNT);
        byte[] body = mapper.writeValueAsBytes(transfer);
        signed(body, timestamp()).andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
        var first = events.findByProviderAndProviderEventId(
                PaymentProvider.SEPAY, transfer.get("id").toString()).orElseThrow();
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, first.getStatus());
        assertEquals(10_000L, first.getAmount());
        assertNotNull(first.getProviderOccurredAtUtc());
        assertNull(first.getPaymentTransaction());

        signed(body, timestamp()).andExpect(status().isOk());
        var replayed = events.findById(first.getId()).orElseThrow();
        assertEquals(first.getProcessingAttempts(), replayed.getProcessingAttempts());
        assertEquals(first.getVersion(), replayed.getVersion());
        assertEquals(new Counts(before.events() + 1, before.payments(),
                before.refunds(), before.reservations()), counts());
    }

    @Test
    void webhookThenReconciliationWithDifferentProviderIdDoesNotDuplicateReceipt() throws Exception {
        Counts before = counts();
        Map<String, Object> transfer = transfer(ACCOUNT);
        signed(mapper.writeValueAsBytes(transfer), timestamp()).andExpect(status().isOk());
        sePayService.reconcile(new SePayApiTransaction(
                "api-" + transfer.get("id"), transfer.get("transactionDate").toString(),
                ACCOUNT, "in", BigDecimal.valueOf(10_000), BigDecimal.ZERO,
                BigDecimal.valueOf(10_000), transfer.get("content").toString(),
                transfer.get("referenceCode").toString(), transfer.get("code").toString(), "NCB"));
        assertEquals(new Counts(before.events() + 1, before.payments(),
                before.refunds(), before.reservations()), counts());
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED,
                events.findByProviderAndProviderEventId(PaymentProvider.SEPAY,
                        transfer.get("id").toString()).orElseThrow().getStatus());
    }

    @Test
    void matchedWebhookAndReconciliationReplayPostOneRefundWithoutDesk() throws Exception {
        String staff = testStaffBearer();
        var refund = pendingRefundWithRecipient(staff);
        String path = "/api/payments/refund/" + refund.getId();
        long eventsBefore = events.count();
        long journalBefore = journal.count();
        var debit = debitFor(refund);
        byte[] body = mapper.writeValueAsBytes(debit);
        signed(body, timestamp()).andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        var stored = refunds.findById(refund.getId()).orElseThrow();
        assertEquals(RefundStatus.SUCCEEDED, stored.getStatus());
        assertEquals(35_000L, stored.getActualRefundAmount());
        assertNotNull(stored.getCompletedAtUtc());
        assertNotNull(stored.getCompletionProviderEvent());
        assertNull(stored.getProofAsset());
        assertTrue(journal.existsByRefundId(refund.getId()));
        signed(body, timestamp()).andExpect(status().isOk());
        sePayService.reconcile(new SePayApiTransaction("api-" + debit.get("id"), debit.get("transactionDate").toString(),
                ACCOUNT, "out", BigDecimal.ZERO, BigDecimal.valueOf(35_000), BigDecimal.TEN,
                debit.get("content").toString(), debit.get("referenceCode").toString(), null, "NCB"));
        assertEquals(eventsBefore + 1, events.count());
        assertEquals(journalBefore + 1, journal.count());
        assertEquals(stored.getCompletedAtUtc(), refunds.findById(refund.getId()).orElseThrow().getCompletedAtUtc());
        mvc.perform(get(path + "/manual-details").header("Authorization", staff))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.completionMethod").value("SEPAY_WEBHOOK"))
                .andExpect(jsonPath("$.awaitingStaffConfirmation").value(false))
                .andExpect(jsonPath("$.awaitingBankConfirmation").value(false))
                .andExpect(jsonPath("$.bankReferenceCode").value(debit.get("referenceCode")))
                .andExpect(jsonPath("$.refundQrCodeUrl").doesNotExist());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs = {35000, 34000})
    void lateDebitOnPausedRefundReturnsToReviewWithoutPostingMoney(long bankAmount) throws Exception {
        var guest = profiles.save(CustomerProfile.builder().fullName("Khách thử").build());
        var booking = reservations.saveAndFlush(Reservation.builder().customerProfile(guest).reservationCode("QA-" + UUID.randomUUID())
                .status(ReservationStatus.CANCELLED).totalAmount(BigDecimal.valueOf(70000)).guestCount(1)
                .checkIn(LocalDateTime.now().plusDays(3)).checkOut(LocalDateTime.now().plusDays(4)).build());
        var decision = cancellations.capture(booking, "STAFF_CANCELLED", "Hủy phòng", "admin", false);
        var refund = refunds.saveAndFlush(PaymentRefund.builder().reservation(booking).cancellationId(decision.getId())
                .channel(RefundChannel.MANUAL_BANK_TRANSFER).provider(PaymentProvider.SEPAY).sourceType(RefundSourceType.ACCEPTED_ALLOCATION)
                .status(RefundStatus.AWAITING_CUSTOMER_INFO).requestId("QA" + IDS.incrementAndGet()).amount(35000L).build());
        String admin = testBearer(UserType.ADMIN);
        String path = "/api/reservation-operations/" + booking.getId() + "/refunds/" + refund.getId() + "/recipient-contact";
        mvc.perform(post(path).header("Authorization", admin).contentType("application/json")
                .content(mapper.writeValueAsBytes(Map.of("paused", true, "version", refund.getVersion(), "reason", "Chờ khách"))))
                .andExpect(status().isOk());
        var debit = debitFor(refund);
        debit.put("transferAmount", bankAmount);
        byte[] body = mapper.writeValueAsBytes(debit);
        long before = events.count();
        signed(body, timestamp()).andExpect(status().isOk());
        signed(body, timestamp()).andExpect(status().isOk());
        var saved = refunds.findById(refund.getId()).orElseThrow();
        assertTrue(saved.isPayoutReconciliationRequired());
        assertFalse(saved.isRecipientContactPaused());
        assertEquals(0, saved.disbursedAmount());
        assertFalse(journal.existsByRefundId(saved.getId()));
        assertEquals(before + 1, events.count());
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, events.findByProviderAndProviderEventId(
                PaymentProvider.SEPAY, debit.get("id").toString()).orElseThrow().getStatus());
        mvc.perform(post(path).header("Authorization", admin).contentType("application/json")
                .content(mapper.writeValueAsBytes(Map.of("paused", false, "version", saved.getVersion()))))
                .andExpect(status().isConflict());
    }

    @ParameterizedTest
    @ValueSource(strings = {"no-id", "no-identifiers", "zero-id", "fraction-id", "fraction", "overflow",
            "future", "missing-time", "impossible-date", "zero-amount", "negative-amount"})
    void suspectSignedDebitIsReviewOnlyEvenOnReplay(String problem) throws Exception {
        var refund = pendingRefundWithRecipient(testStaffBearer());
        var debit = debitFor(refund);
        switch (problem) {
            case "no-id" -> debit.remove("id");
            case "no-identifiers" -> { debit.remove("id"); debit.remove("referenceCode"); }
            case "zero-id" -> debit.put("id", 0);
            case "fraction-id" -> debit.put("id", new BigDecimal(debit.get("id") + ".5"));
            case "fraction" -> debit.put("transferAmount", new BigDecimal("35000.0000000000001"));
            case "overflow" -> debit.put("transferAmount", new BigDecimal("9223372036854775808"));
            case "future" -> debit.put("transactionDate", Instant.now().plusSeconds(86400).toString());
            case "missing-time" -> debit.remove("transactionDate");
            case "impossible-date" -> debit.put("transactionDate", "2024-02-30 10:30:00");
            case "zero-amount" -> debit.put("transferAmount", 0);
            case "negative-amount" -> debit.put("transferAmount", -35_000);
            default -> fail(problem);
        }
        long before = journal.count(), receipts = events.count();
        byte[] body = mapper.writeValueAsBytes(debit);
        signed(body, timestamp()).andExpect(status().isOk());
        signed(body, timestamp()).andExpect(status().isOk());
        var stored = refunds.findById(refund.getId()).orElseThrow();
        assertEquals(RefundStatus.REQUESTED, stored.getStatus());
        assertNull(stored.getActualRefundAmount());
        assertNull(stored.getCompletionProviderEvent());
        assertEquals(before, journal.count());
        assertEquals(receipts + 1, events.count());
        var held = events.findAll().stream().filter(e -> identity.sha256(body).equals(e.getPayloadHash()))
                .findFirst().orElseThrow();
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, held.getStatus());
        assertEquals(refund.getRefundCode(), held.getPaymentCode());
        assertTrue(events.blocksPayout(stored));
        if (problem.equals("fraction") || problem.equals("overflow")) assertNull(held.getAmount());
        if (problem.equals("fraction-id")) assertNull(held.getProviderTxnId());
    }

    @Test
    void simultaneousMalformedDeliveriesKeepOneReceiptAndOneAudit() throws Exception {
        var refund = pendingRefundWithRecipient(testStaffBearer());
        var debit = debitFor(refund);
        debit.put("transferAmount", new BigDecimal("35000.50"));
        byte[] bytes = mapper.writeValueAsBytes(debit);
        long receipts = events.count(), entries = journal.count();
        assertEquals(200, raceWithDebit(bytes,
                () -> signed(bytes, timestamp()).andReturn().getResponse().getStatus()));
        var held = events.findByProviderAndProviderEventId(PaymentProvider.SEPAY, debit.get("id").toString()).orElseThrow();
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, held.getStatus());
        assertNull(held.getAmount());
        assertEquals(receipts + 1, events.count());
        assertEquals(1, auditLogs.findAll().stream().filter(a -> held.getId().equals(a.getTargetId())).count());
        assertEquals(entries, journal.count());
        assertEquals(RefundStatus.REQUESTED, refunds.findById(refund.getId()).orElseThrow().getStatus());
    }

    @Test
    void suspectCreditCannotFundARefundOrBeMatchedByAnOperator() throws Exception {
        var credit = transfer(ACCOUNT);
        credit.put("transactionDate", Instant.now().plusSeconds(3600).toString());
        long entries = journal.count(), count = refunds.count();
        byte[] body = mapper.writeValueAsBytes(credit);
        signed(body, timestamp()).andExpect(status().isOk());
        signed(body, timestamp()).andExpect(status().isOk());
        var event = events.findByProviderAndProviderEventId(PaymentProvider.SEPAY, credit.get("id").toString()).orElseThrow();
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, event.getStatus());
        assertEquals(1, auditLogs.findAll().stream().filter(a -> event.getId().equals(a.getTargetId())).count());
        String url = "/api/payments/sepay/events/" + event.getId();
        var request = mapper.writeValueAsBytes(Map.of("paymentTransactionId", "unverified",
                "reasonCode", "WEBHOOK_RECOVERY", "note", "Kiểm tra chứng từ"));
        for (UserType role : List.of(UserType.STAFF, UserType.ADMIN)) {
            String actor = testBearer(role);
            mvc.perform(get(url).header("Authorization", actor)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("REVIEW_REQUIRED"));
            mvc.perform(patch(url + "/match").header("Authorization", actor)
                            .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json")
                            .content(mapper.writeValueAsBytes(Map.of("paymentTransactionId", "unverified"))))
                    .andExpect(status().isBadRequest());
            mvc.perform(post(url + "/refund").header("Authorization", actor)
                            .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json")
                            .content(mapper.writeValueAsBytes(Map.of("refundChannel", "MANUAL_BANK_TRANSFER",
                                    "reason", "Kiểm tra chứng từ"))))
                    .andExpect(status().isBadRequest());
            mvc.perform(patch(url + "/manual-reconcile").header("Authorization", actor)
                            .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json").content(request))
                    .andExpect(role == UserType.ADMIN ? status().isBadRequest() : status().isForbidden());
        }
        assertEquals(count, refunds.count());
        assertEquals(entries, journal.count());
        assertEquals(event.getVersion(), events.findById(event.getId()).orElseThrow().getVersion());
    }

    @Test
    void duplicateKeysOrTrailingDataCannotChooseFinancialFields() throws Exception {
        var debit = debitFor(pendingRefundWithRecipient(testStaffBearer()));
        String json = mapper.writeValueAsString(debit);
        Counts before = counts();
        long entries = journal.count();
        for (String input : List.of("{\"transferAmount\":100," + json.substring(1), json + "{}", "null")) {
            signed(input.getBytes(StandardCharsets.UTF_8), timestamp()).andExpect(status().isBadRequest());
        }
        assertEquals(before, counts());
        assertEquals(entries, journal.count());
    }

    @Test
    void oversizedWebhookFieldsFailBeforePersistence() throws Exception {
        var debit = debitFor(pendingRefundWithRecipient(testStaffBearer()));
        Counts before = counts();
        long entries = journal.count();
        for (String field : List.of("transferType", "transactionDate", "referenceCode")) {
            var invalid = new LinkedHashMap<>(debit);
            invalid.put(field, "X".repeat(256));
            signed(mapper.writeValueAsBytes(invalid), timestamp()).andExpect(status().isBadRequest());
        }
        assertEquals(before, counts());
        assertEquals(entries, journal.count());
    }

    @Test
    void exactVndAndOptionalBankReferenceStillSettleOnce() throws Exception {
        var refund = pendingRefundWithRecipient(testStaffBearer());
        var debit = debitFor(refund);
        debit.remove("referenceCode");
        debit.put("transferAmount", new BigDecimal("35000.00"));
        long before = journal.count();
        byte[] body = mapper.writeValueAsBytes(debit);
        signed(body, timestamp()).andExpect(status().isOk());
        signed(body, timestamp()).andExpect(status().isOk());
        assertEquals(RefundStatus.SUCCEEDED, refunds.findById(refund.getId()).orElseThrow().getStatus());
        assertEquals(before + 1, journal.count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"STAFF", "ADMIN"})
    void incompleteDebitCannotBeDismissedToReissueQr(String role) throws Exception {
        String bearer = testBearer(UserType.valueOf(role));
        var refund = pendingRefundWithRecipient(bearer);
        startQr(refund, bearer);
        var full = debitFor(refund);
        var incomplete = new LinkedHashMap<>(full);
        incomplete.remove("id");
        var receipt = sendPartial(incomplete);
        assertEquals(400, ignoreAtVersion(receipt, bearer));
        byte[] raw = mapper.writeValueAsBytes(full);
        long entries = journal.count();
        signed(raw, timestamp()).andExpect(status().isOk());
        signed(raw, timestamp()).andExpect(status().isOk());
        assertEquals(RefundStatus.SUCCEEDED, refunds.findById(refund.getId()).orElseThrow().getStatus());
        assertEquals(entries + 1, journal.count());
        assertNoRefundQr(refund, bearer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "time", "memo"})
    void previouslyDismissedInvalidReceiptCannotSwallowVerifiedDebit(String missing) throws Exception {
        String bearer = testStaffBearer();
        var refund = pendingRefundWithRecipient(bearer);
        startQr(refund, bearer);
        var full = debitFor(refund);
        var partial = new LinkedHashMap<>(full);
        partial.remove(missing.equals("time") ? "transactionDate" : "id");
        if (missing.equals("memo")) partial.put("content", "CHUYEN TIEN");
        var first = sendPartial(partial);
        if (!missing.equals("memo")) {
            // Prior releases cleared lastError on dismissal, but retained the original digest.
            first.setStatus(PaymentProviderEventStatus.IGNORED);
            first.setLastError(null);
            first.setReviewedAtUtc(Instant.now());
            first.setReviewedBy("prior-reviewer");
            events.saveAndFlush(first);
            assertNoRefundQr(refund, bearer);
        }
        long entries = journal.count();
        byte[] raw = mapper.writeValueAsBytes(full);
        signed(raw, timestamp()).andExpect(status().isOk());
        signed(raw, timestamp()).andExpect(status().isOk());
        var latest = events.findByProviderAndProviderEventId(PaymentProvider.SEPAY, full.get("id").toString()).orElseThrow();
        assertEquals(first.getId(), latest.getId());
        assertEquals(refund.getRefundCode(), latest.getPaymentCode());
        assertEquals(missing.equals("memo") ? PaymentProviderEventStatus.PROCESSED :
                PaymentProviderEventStatus.REVIEW_REQUIRED, latest.getStatus());
        assertEquals(entries + 1, journal.count());
        assertNoRefundQr(refund, bearer);
        if (latest.getStatus() == PaymentProviderEventStatus.REVIEW_REQUIRED) {
            // A fresh queue decision does not reverse this posted bank debit.
            assertEquals(200, ignoreAtVersion(latest, bearer));
            assertNoRefundQr(refund, bearer);
            assertEquals(entries + 1, journal.count());
            var unrelated = pendingRefundWithRecipient(bearer);
            assertFalse(events.blocksPayout(unrelated), "The same amount is not an RF match");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "blank", "dismissed"})
    void missingDirectionHoldsOnlyTheNamedRefundAndAcceptsItsSignedCorrection(String mode) throws Exception {
        String actor = testStaffBearer();
        var refund = pendingRefundWithRecipient(actor);
        startQr(refund, actor);
        var debit = debitFor(refund);
        var partial = new LinkedHashMap<>(debit);
        if ("blank".equals(mode)) partial.put("transferType", "");
        else partial.remove("transferType");
        long before = journal.count();
        var receipt = sendPartial(partial);
        assertEquals(before, journal.count());
        assertNoRefundQr(refund, actor);
        assertFalse(events.blocksPayout(pendingRefundWithRecipient(actor)));
        assertEquals(400, ignoreAtVersion(receipt, actor));
        assertEquals(400, ignoreAtVersion(receipt, testBearer(UserType.ADMIN)));
        boolean dismissed = "dismissed".equals(mode);
        if (dismissed) {
            // Earlier clients did not persist the RF or retain the invalid reason.
            receipt.setStatus(PaymentProviderEventStatus.IGNORED);
            receipt.setPaymentCode(null);
            receipt.setLastError(null);
            receipt.setReviewedAtUtc(Instant.now());
            receipt.setReviewedBy("previous");
            events.saveAndFlush(receipt);
        }
        byte[] raw = mapper.writeValueAsBytes(debit);
        signed(raw, timestamp()).andExpect(status().isOk());
        signed(raw, timestamp()).andExpect(status().isOk());
        var repaired = events.findById(receipt.getId()).orElseThrow();
        assertEquals("out", repaired.getTransferType());
        assertEquals(refund.getRefundCode(), repaired.getPaymentCode());
        assertEquals(dismissed ? PaymentProviderEventStatus.REVIEW_REQUIRED
                : PaymentProviderEventStatus.PROCESSED, repaired.getStatus());
        assertEquals(dismissed ? RefundStatus.REQUESTED : RefundStatus.SUCCEEDED,
                refunds.findById(refund.getId()).orElseThrow().getStatus());
        assertEquals(before + 1, journal.count());
        assertNoRefundQr(refund, actor);
    }

    @ParameterizedTest
    @ValueSource(strings = {"in", "out", "reverse", "no-rf", "concurrent"})
    void oneFullReceiptResolvesTwoCompatiblePartialsOnce(String mode) throws Exception {
        boolean incoming = "in".equals(mode);
        String actor = testStaffBearer();
        var refund = incoming ? null : pendingRefundWithRecipient(actor);
        if (!incoming) startQr(refund, actor);
        var full = incoming ? transfer(ACCOUNT) : debitFor(refund);
        var noId = new LinkedHashMap<>(full);
        noId.remove("id");
        var noTime = new LinkedHashMap<>(full);
        noTime.remove("transactionDate");
        if ("no-rf".equals(mode)) {
            noId.put("content", "BANK");
            noTime.put("content", "BANK");
        }
        long count = events.count(), postings = journal.count();
        boolean reverse = "reverse".equals(mode);
        var first = sendPartial(reverse ? noTime : noId);
        var second = sendPartial(reverse ? noId : noTime);
        var alias = reverse ? second : first;
        var canonical = reverse ? first : second;
        assertEquals(postings, journal.count());
        assertEquals(count + 2, events.count());
        byte[] raw = mapper.writeValueAsBytes(full);
        if ("concurrent".equals(mode)) {
            assertEquals(200, raceWithDebit(raw, () -> signed(raw, timestamp()).andReturn().getResponse().getStatus()));
        } else {
            signed(raw, timestamp()).andExpect(status().isOk());
        }
        signed(raw, timestamp()).andExpect(status().isOk());
        signed(mapper.writeValueAsBytes(noId), timestamp()).andExpect(status().isOk());
        signed(mapper.writeValueAsBytes(noTime), timestamp()).andExpect(status().isOk());
        var resolved = events.findById(canonical.getId()).orElseThrow();
        var archived = events.findById(alias.getId()).orElseThrow();
        assertEquals(alias.getPayloadHash(), archived.getPayloadHash());
        assertEquals(PaymentProviderEventStatus.IGNORED, archived.getStatus());
        assertEquals(alias.getProviderReference(), resolved.getProviderReference());
        assertEquals(identity.sha256(raw), resolved.getPayloadHash());
        assertNull(resolved.getLastError());
        assertEquals(count + 2, events.count());
        assertEquals(postings + 1, journal.count());
        if (incoming) {
            assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, resolved.getStatus());
            assertEquals(409, ignoreAtVersion(canonical, actor));
            assertEquals(200, ignoreAtVersion(resolved, actor));
        } else {
            assertEquals(PaymentProviderEventStatus.PROCESSED, resolved.getStatus());
            assertEquals(RefundStatus.SUCCEEDED, refunds.findById(refund.getId()).orElseThrow().getStatus());
            assertNoRefundQr(refund, actor);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"same", "different"})
    void repeatedRefundMemoRequiresExactlyOneDistinctRevision(String mode) throws Exception {
        String actor = testStaffBearer();
        var refund = pendingRefundWithRecipient(actor);
        startQr(refund, actor);
        var debit = debitFor(refund);
        String code = refund.getRefundCode();
        boolean same = "same".equals(mode);
        debit.put("content", code + " TK1 / " + code.toLowerCase(java.util.Locale.ROOT) + (same ? " tk1" : " TK2"));
        long before = journal.count();
        var receipt = sendPartial(debit);
        signed(mapper.writeValueAsBytes(debit), timestamp()).andExpect(status().isOk());
        assertEquals(same ? PaymentProviderEventStatus.PROCESSED : PaymentProviderEventStatus.REVIEW_REQUIRED,
                receipt.getStatus());
        if (same) assertEquals(code + " TK1", receipt.getRefundAttempt());
        else assertEquals("SEPAY_RECEIPT_CONFLICT", receipt.getLastError());
        assertEquals(same ? RefundStatus.SUCCEEDED : RefundStatus.REQUESTED,
                refunds.findById(refund.getId()).orElseThrow().getStatus());
        assertEquals(before + (same ? 1 : 0), journal.count());
        assertNoRefundQr(refund, actor);
    }

    @Test
    void onlyRecognizedBankSuffixMayFollowAnExplicitGeneratedPaymentCode() throws Exception {
        String code = sePayService.newPaymentCode(123L);
        for (String suffix : List.of("FT0123", "FT0123A", "FT0123 " + sePayService.newPaymentCode(124L),
                sePayService.newPaymentCode(125L), "X0123")) {
            var body = transfer(ACCOUNT);
            body.put("code", code);
            body.put("content", code + suffix);
            assertEquals("FT0123".equals(suffix) ? code : null, sendPartial(body).getPaymentCode());
        }
    }

    @Test
    void conflictingRefundCodesKeepBothTransfersOnHoldAndNeverPostTheSignedReplay() throws Exception {
        var actor = testStaffBearer();
        var first = pendingRefundWithRecipient(actor);
        var second = pendingRefundWithRecipient(actor);
        startQr(first, actor);
        startQr(second, actor);
        var full = debitFor(second);
        var partial = new LinkedHashMap<>(full);
        partial.put("content", "HOAN " + first.getRefundCode());
        partial.remove("transactionDate");
        long before = journal.count();
        var held = sendPartial(partial);
        signed(mapper.writeValueAsBytes(full), timestamp()).andExpect(status().isOk());
        signed(mapper.writeValueAsBytes(full), timestamp()).andExpect(status().isOk());
        full.put("content", partial.get("content"));
        signed(mapper.writeValueAsBytes(full), timestamp()).andExpect(status().isOk());
        assertNoRefundQr(first, actor);
        assertNoRefundQr(second, actor);
        assertEquals("SEPAY_RECEIPT_CONFLICT", events.findById(held.getId()).orElseThrow().getLastError());
        for (var refund : List.of(first, second)) {
            assertEquals(RefundStatus.REQUESTED, refunds.findById(refund.getId()).orElseThrow().getStatus());
        }
        assertEquals(before, journal.count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"payment", "return"})
    void directionlessCreditRestoresOnlyTheVerifiedIncomingMovement(String mode) throws Exception {
        var credit = transfer(ACCOUNT);
        boolean returned = "return".equals(mode);
        if (returned) {
            credit.put("code", null);
            credit.put("content", "RF0123456789ABCDEF TK1");
        }
        var partial = new LinkedHashMap<>(credit);
        partial.remove("transferType");
        long before = journal.count();
        var held = sendPartial(partial);
        assertEquals(before, journal.count());
        signed(mapper.writeValueAsBytes(credit), timestamp()).andExpect(status().isOk());
        signed(mapper.writeValueAsBytes(credit), timestamp()).andExpect(status().isOk());
        var ready = events.findById(held.getId()).orElseThrow();
        assertEquals("in", ready.getTransferType());
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, ready.getStatus());
        assertEquals(credit.get("code"), ready.getPaymentCode());
        if (returned) assertEquals(credit.get("content"), ready.getRefundAttempt());
        assertNull(ready.getLastError());
        assertEquals(before + 1, journal.count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mixed", "partial-pair", "partial-reverse", "idless", "processed", "incoming", "revision"})
    void disputedDebitsProtectAllNamedRefundsWithoutMovingMoneyTwice(String mode) throws Exception {
        String actor = testStaffBearer();
        var a = pendingRefundWithRecipient(actor);
        var b = pendingRefundWithRecipient(actor);
        var untouched = pendingRefundWithRecipient(actor);
        startQr(a, actor);
        startQr(b, actor);
        var first = debitFor(a);
        var next = new LinkedHashMap<>(first);
        next.put("content", b.getRefundCode() + " TK1");
        switch (mode) {
            case "mixed" -> first.put("content", next.get("content") + " / " + a.getRefundCode() + " TK1");
            case "idless" -> {
                first.remove("id");
                next.remove("id");
            }
            case "revision" -> first.put("content", a.getRefundCode() + " TK1 / " + a.getRefundCode() + " TK2");
            case "partial-pair", "partial-reverse" -> {
                first.remove("transactionDate");
                next.remove("transactionDate");
                if (mode.equals("partial-reverse")) {
                    var prior = first.get("content");
                    first.put("content", next.get("content"));
                    next.put("content", prior);
                }
            }
            case "incoming" -> {
                first.put("transferType", "in");
                first.put("content", "BANK TRANSFER");
            }
        }
        long before = journal.count();
        long queue = sePayService.reviewPage("", 0, 50).total();
        var original = sendPartial(first);
        if (mode.equals("mixed")) {
            assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, original.getStatus(), original.getMessage());
            assertNull(original.getLastError(), original.getMessage());
            assertEquals(before + 1, journal.count(), original.getMessage());
        }
        for (var body : List.of(next, next, first)) signed(mapper.writeValueAsBytes(body), timestamp()).andExpect(status().isOk());
        if (mode.startsWith("partial")) {
            var complete = new LinkedHashMap<>(debitFor(a));
            complete.put("id", first.get("id"));
            complete.put("referenceCode", first.get("referenceCode"));
            signed(mapper.writeValueAsBytes(complete), timestamp()).andExpect(status().isOk());
        }
        assertEquals(queue + 1, sePayService.reviewPage("", 0, 50).total());
        assertEquals(queue + 1, events.countNeedingReview(""));
        var held = events.findById(original.getId()).orElseThrow();
        assertEquals(original.getPayloadHash(), held.getPayloadHash());
        assertEquals(400, ignoreAtVersion(held, actor));
        assertEquals(400, ignoreAtVersion(held, testBearer(UserType.ADMIN)));
        if (!mode.equals("incoming")) assertNoRefundQr(a, actor);
        assertNoRefundQr(b, actor);
        assertFalse(events.blocksPayout(untouched));
        assertEquals(RefundStatus.REQUESTED, refunds.findById(b.getId()).orElseThrow().getStatus());
        assertEquals(mode.equals("processed") ? RefundStatus.SUCCEEDED : RefundStatus.REQUESTED,
                refunds.findById(a.getId()).orElseThrow().getStatus());
        assertEquals(before + (mode.startsWith("partial") || mode.equals("revision") || mode.equals("idless") ? 0 : 1),
                journal.count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"no-time", "no-id", "concurrent", "two-partials", "reordered", "legacy",
            "amount", "reference", "revision", "only-one", "swapped", "contradicted"})
    void mixedDebitNeedsOneMatchingSignedOriginalAndNeverChoosesARefund(String mode) throws Exception {
        String actor = testStaffBearer();
        var a = pendingRefundWithRecipient(actor);
        var b = pendingRefundWithRecipient(actor);
        startQr(a, actor);
        startQr(b, actor);
        var full = debitFor(a);
        String memo = a.getRefundCode() + " TK1 / " + b.getRefundCode() + " TK2";
        full.put("content", memo);
        var partial = new LinkedHashMap<>(full);
        partial.remove(mode.equals("no-id") ? "id" : "transactionDate");
        long before = journal.count(), queue = sePayService.reviewPage("", 0, 50).total();
        var held = sendPartial(partial);
        if (mode.equals("legacy")) {
            held.setMixedRefundHash(null);
            events.saveAndFlush(held);
            signed(mapper.writeValueAsBytes(full), timestamp()).andExpect(status().isOk());
            assertEquals(before, journal.count());
            signed(mapper.writeValueAsBytes(partial), timestamp()).andExpect(status().isOk());
        }
        if (mode.equals("contradicted")) {
            var wrong = new LinkedHashMap<>(full);
            wrong.put("content", memo.replace("TK2", "TK3"));
            signed(mapper.writeValueAsBytes(wrong), timestamp()).andExpect(status().isOk());
        }
        if (mode.equals("two-partials")) {
            var noId = new LinkedHashMap<>(full);
            noId.remove("id");
            sendPartial(noId);
        }
        assertEquals(before, journal.count());
        switch (mode) {
            case "reordered" -> full.put("content", b.getRefundCode() + " TK2 / " + a.getRefundCode() + " TK1");
            case "swapped" -> full.put("content", b.getRefundCode() + " TK1 / " + a.getRefundCode() + " TK2");
            case "amount" -> full.put("transferAmount", 35001);
            case "reference" -> full.put("referenceCode", "OTHER-" + IDS.incrementAndGet());
            case "revision" -> full.put("content", memo.replace("TK2", "TK3"));
            case "only-one" -> full.put("content", a.getRefundCode() + " TK1");
        }
        byte[] bytes = mapper.writeValueAsBytes(full);
        if (mode.equals("concurrent")) {
            assertEquals(200, raceWithDebit(bytes,
                    () -> signed(bytes, timestamp()).andReturn().getResponse().getStatus()));
        } else {
            signed(bytes, timestamp()).andExpect(status().isOk());
        }
        boolean matched = List.of("no-id", "no-time", "concurrent", "two-partials", "reordered", "legacy").contains(mode);
        assertEquals(before + (matched ? 1 : 0), journal.count());
        signed(bytes, timestamp()).andExpect(status().isOk());
        signed(mapper.writeValueAsBytes(partial), timestamp()).andExpect(status().isOk());
        if (mode.equals("two-partials")) {
            var replay = new LinkedHashMap<>(full);
            replay.remove("id");
            signed(mapper.writeValueAsBytes(replay), timestamp()).andExpect(status().isOk());
        }
        assertEquals(before + (matched ? 1 : 0), journal.count());
        var reviewed = events.findById(held.getId()).orElseThrow();
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, reviewed.getStatus());
        assertEquals(matched, reviewed.getVerifiedReceiptHash() != null);
        assertEquals(queue + 1, sePayService.reviewPage("", 0, 50).total());
        for (var refund : List.of(a, b)) {
            assertNoRefundQr(refund, actor);
            assertTrue(events.hasDisputedRefund(refund.getRefundCode()));
            assertFalse(journal.existsByRefundId(refund.getId()));
            assertEquals(RefundStatus.REQUESTED, refunds.findById(refund.getId()).orElseThrow().getStatus());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"amount", "reference", "direction", "later-amount", "later-reference"})
    void missingRefundCodeCannotEraseAnEarlierBankConflict(String change) throws Exception {
        var actor = testStaffBearer();
        var refund = pendingRefundWithRecipient(actor);
        startQr(refund, actor);
        var full = debitFor(refund);
        full.put("content", refund.getRefundCode() + " TK1");
        var noCode = new LinkedHashMap<>(full);
        noCode.remove("transactionDate");
        noCode.put("content", "TRANSFER");
        var altered = new LinkedHashMap<>(noCode);
        switch (change) {
            case "amount" -> altered.put("transferAmount", 45000);
            case "reference" -> altered.put("referenceCode", "OTHER-" + IDS.incrementAndGet());
            case "direction" -> {
                altered.put("transferType", "in");
                altered.put("content", full.get("content"));
            }
            case "later-amount" -> { noCode.remove("transferAmount"); altered.put("transferAmount", 45000); }
            case "later-reference" -> { noCode.remove("referenceCode"); altered.put("referenceCode", "OTHER-" + IDS.incrementAndGet()); }
        }
        long before = journal.count();
        for (var body : List.of(noCode, altered, full, full)) {
            signed(mapper.writeValueAsBytes(body), timestamp()).andExpect(status().isOk());
            assertEquals(before, journal.count());
        }
        assertTrue(events.hasDisputedRefund(refund.getRefundCode()));
        assertNoRefundQr(refund, actor);
        assertEquals(RefundStatus.REQUESTED, refunds.findById(refund.getId()).orElseThrow().getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"unknown-amount-first", "code-first", "case-only", "case-missing-id", "case-replay", "case-supplement"})
    void complementaryNoticesNeedACompleteReceiptAndKeepOnePosting(String mode) throws Exception {
        var actor = testStaffBearer();
        var refund = pendingRefundWithRecipient(actor);
        startQr(refund, actor);
        var full = debitFor(refund);
        full.put("referenceCode", "BANK-" + IDS.incrementAndGet());
        full.put("content", refund.getRefundCode() + " TK1");
        var first = new LinkedHashMap<>(full);
        var second = new LinkedHashMap<>(full);
        String missing = mode.equals("case-missing-id") ? "id" : "transactionDate";
        first.remove(missing);
        second.remove(missing);
        if (mode.startsWith("case-")) {
            second.put("referenceCode", full.get("referenceCode").toString().toLowerCase(java.util.Locale.ROOT));
            if (mode.equals("case-supplement")) first.remove("referenceCode");
        } else {
            first.remove("transferAmount");
            first.put("content", "TRANSFER");
        }
        long before = journal.count(), queue = sePayService.reviewPage("", 0, 50).total();
        if (!mode.equals("case-replay")) {
            var order = mode.equals("code-first") ? List.of(second, first) : List.of(first, second);
            for (var body : order) {
                signed(mapper.writeValueAsBytes(body), timestamp()).andExpect(status().isOk());
                assertEquals(before, journal.count());
            }
            assertNoRefundQr(refund, actor);
        }
        if (mode.equals("case-replay")) second.put("transactionDate", full.get("transactionDate"));
        for (var body : List.of(full, mode.equals("case-replay") ? second : full)) {
            signed(mapper.writeValueAsBytes(body), timestamp()).andExpect(status().isOk());
            assertEquals(before + 1, journal.count());
            assertEquals(RefundStatus.SUCCEEDED, refunds.findById(refund.getId()).orElseThrow().getStatus());
            assertEquals(queue, sePayService.reviewPage("", 0, 50).total());
            assertFalse(events.hasDisputedRefund(refund.getRefundCode()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"direction-first", "unknown-first", "with-id", "mixed", "mixed-no-direction",
            "mixed-reordered", "mixed-reordered-no-direction", "mixed-repeated-code", "mixed-bare"})
    void compareAllRecipientVersionsBeforeBookingAnyDebit(String mode) throws Exception {
        String actor = testStaffBearer();
        var a = pendingRefundWithRecipient(actor);
        var b = pendingRefundWithRecipient(actor);
        startQr(a, actor);
        startQr(b, actor);
        var full = debitFor(a);
        String first = a.getRefundCode() + " TK1", changed = a.getRefundCode() + " TK3";
        String other = b.getRefundCode() + " TK2";
        full.put("content", first);
        var partial = new LinkedHashMap<>(full);
        partial.remove("id");
        long before = journal.count();
        boolean compatible = mode.startsWith("mixed-reordered") || mode.equals("mixed-bare");
        if (mode.equals("mixed-bare")) partial.put("content", "HOAN " + a.getRefundCode());
        if (mode.startsWith("mixed")) {
            if (mode.endsWith("no-direction")) partial.remove("transferType");
            full.put("content", other + " / " + (compatible ? first : changed)
                    + (mode.equals("mixed-repeated-code") ? " / " + first : ""));
            signed(mapper.writeValueAsBytes(partial), timestamp()).andExpect(status().isOk());
        } else {
            var unknown = new LinkedHashMap<>(partial);
            unknown.remove("transferType");
            unknown.put("content", changed);
            if (mode.equals("with-id")) {
                partial.put("id", full.get("id"));
                partial.remove("transactionDate");
            }
            var order = mode.equals("unknown-first") ? List.of(unknown, partial) : List.of(partial, unknown);
            for (var body : order) signed(mapper.writeValueAsBytes(body), timestamp()).andExpect(status().isOk());
        }
        assertEquals(before, journal.count());
        for (int i = 0; i < 2; i++) {
            signed(mapper.writeValueAsBytes(full), timestamp()).andExpect(status().isOk());
            assertEquals(before + (compatible ? 1 : 0), journal.count());
            assertTrue(events.hasDisputedRefund(a.getRefundCode()));
            assertEquals(mode.startsWith("mixed"), events.hasDisputedRefund(b.getRefundCode()));
            assertNoRefundQr(a, actor);
            assertFalse(journal.existsByRefundId(a.getId()));
            assertFalse(journal.existsByRefundId(b.getId()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"unlabelled-first", "mixed-first", "direct", "conflict", "changed-pair"})
    void missingMemoNeverChoosesARefundOrHidesContradictoryMixedEvidence(String mode) throws Exception {
        var actor = testStaffBearer();
        var a = pendingRefundWithRecipient(actor);
        var b = pendingRefundWithRecipient(actor);
        startQr(a, actor);
        startQr(b, actor);
        var full = debitFor(a);
        full.put("content", a.getRefundCode() + " TK1 / " + b.getRefundCode() + " TK2");
        var partial = new LinkedHashMap<>(full);
        partial.remove("transactionDate");
        var blank = new LinkedHashMap<>(partial);
        blank.put("content", "TRANSFER");
        if (mode.equals("conflict")) blank.put("transferAmount", 45000);
        else blank.remove("transferAmount");
        if (mode.equals("changed-pair")) partial.put("content", a.getRefundCode() + " TK3 / " + b.getRefundCode() + " TK2");
        long before = journal.count();
        var order = mode.equals("direct") ? List.of(blank)
                : mode.equals("mixed-first") ? List.of(partial, blank) : List.of(blank, partial);
        for (var body : order) {
            signed(mapper.writeValueAsBytes(body), timestamp()).andExpect(status().isOk());
            assertEquals(before, journal.count());
        }
        boolean consistent = !mode.equals("conflict") && !mode.equals("changed-pair");
        for (int i = 0; i < 2; i++) {
            signed(mapper.writeValueAsBytes(full), timestamp()).andExpect(status().isOk());
            assertEquals(before + (consistent ? 1 : 0), journal.count());
            for (var refund : List.of(a, b)) {
                assertTrue(events.hasDisputedRefund(refund.getRefundCode()));
                assertNoRefundQr(refund, actor);
                assertFalse(journal.existsByRefundId(refund.getId()));
            }
        }
    }

    @Test
    void directionlessMixedNoticeRetainsAnInterveningCreditBeforeDebitReplay() throws Exception {
        var actor = testStaffBearer();
        var a = pendingRefundWithRecipient(actor);
        var b = pendingRefundWithRecipient(actor);
        startQr(a, actor);
        startQr(b, actor);
        var full = debitFor(a);
        full.put("content", a.getRefundCode() + " TK1 / " + b.getRefundCode() + " TK2");
        var unknown = new LinkedHashMap<>(full);
        unknown.remove("transferType");
        var credit = new LinkedHashMap<>(full);
        credit.put("transferType", "in");
        credit.remove("transactionDate");
        long before = journal.count();
        for (var body : List.of(unknown, credit, full, full)) {
            signed(mapper.writeValueAsBytes(body), timestamp()).andExpect(status().isOk());
            assertEquals(before, journal.count());
            assertTrue(events.hasDisputedRefund(a.getRefundCode()));
            assertTrue(events.hasDisputedRefund(b.getRefundCode()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"NT", "TN", "NR", "RN", "NTR", "RTN"})
    void firstSignedDebitRetiresAllMatchingUnpostedNotices(String order) throws Exception {
        String actor = testStaffBearer();
        var refund = pendingRefundWithRecipient(actor);
        startQr(refund, actor);
        var full = debitFor(refund);
        long before = journal.count(), queue = sePayService.reviewPage("", 0, 50).total();
        for (char kind : order.toCharArray()) {
            var copy = new LinkedHashMap<>(full);
            if (kind != 'T') copy.remove("id");
            if (kind == 'N') copy.remove("transferType");
            if (kind == 'T') copy.remove("transactionDate");
            signed(mapper.writeValueAsBytes(copy), timestamp()).andExpect(status().isOk());
        }
        assertEquals(before, journal.count());
        signed(mapper.writeValueAsBytes(full), timestamp()).andExpect(status().isOk());
        assertEquals(RefundStatus.SUCCEEDED, refunds.findById(refund.getId()).orElseThrow().getStatus());
        assertEquals(before + 1, journal.count());
        assertEquals(queue, sePayService.reviewPage("", 0, 50).total());
    }

    @ParameterizedTest
    @ValueSource(strings = {"first", "last", "different-reference", "different-amount"})
    void onlyExactDirectionlessIdlessDebitMayJoinSignedOriginal(String mode) throws Exception {
        String actor = testStaffBearer();
        var refund = pendingRefundWithRecipient(actor);
        startQr(refund, actor);
        var complete = debitFor(refund);
        var copy = new LinkedHashMap<>(complete);
        copy.remove("id");
        copy.remove("transferType");
        if (mode.equals("different-reference")) copy.put("referenceCode", "DIFFERENT-" + IDS.incrementAndGet());
        if (mode.equals("different-amount")) copy.put("transferAmount", 35100);
        long before = journal.count(), queue = sePayService.reviewPage("", 0, 50).total();
        var order = mode.equals("last") ? List.of(complete, copy, copy) : List.of(copy, complete, complete, copy);
        for (var body : order) signed(mapper.writeValueAsBytes(body), timestamp()).andExpect(status().isOk());
        if (!mode.startsWith("different")) {
            assertEquals(RefundStatus.SUCCEEDED, refunds.findById(refund.getId()).orElseThrow().getStatus());
            assertEquals(before + 1, journal.count());
            assertEquals(queue, sePayService.reviewPage("", 0, 50).total());
        } else {
            assertTrue(sePayService.reviewPage("", 0, 50).total() > queue);
            assertNoRefundQr(refund, actor);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"FT12345678901234567890", "FT123456789012345678901", "FT12345678901234567890X"})
    void longBankTraceRequiresExactExplicitCodeAndCompleteBoundaries(String suffix) throws Exception {
        var code = sePayService.newPaymentCode(10001L);
        var body = transfer(ACCOUNT);
        body.put("code", code);
        body.put("content", "TT " + code + suffix);
        assertEquals(suffix.length() == 22 ? code : null, sendPartial(body).getPaymentCode());
    }

    @Test
    void concurrentPartialDeliveriesExtendSameHoldWithoutLosingCodes() throws Exception {
        String actor = testStaffBearer();
        var a = pendingRefundWithRecipient(actor);
        var b = pendingRefundWithRecipient(actor);
        var c = pendingRefundWithRecipient(actor);
        var first = debitFor(a);
        first.remove("transactionDate");
        long before = journal.count();
        var receipt = sendPartial(first);
        var second = new LinkedHashMap<>(first);
        var third = new LinkedHashMap<>(first);
        second.put("content", b.getRefundCode() + " TK1");
        third.put("content", c.getRefundCode() + " TK1");
        assertEquals(200, raceWithDebit(mapper.writeValueAsBytes(second),
                () -> signed(mapper.writeValueAsBytes(third), timestamp()).andReturn().getResponse().getStatus()));
        for (var refund : List.of(a, b, c)) {
            assertTrue(events.blocksPayout(refund));
            assertEquals(1, sePayService.reviewPage(refund.getRefundCode(), 0, 10).total());
            assertNoRefundQr(refund, actor);
        }
        assertEquals(before, journal.count());
        assertEquals(receipt.getPayloadHash(), events.findById(receipt.getId()).orElseThrow().getPayloadHash());
    }

    @Test
    void verifiedReplayCanRetireAnOlderDirectionlessNoticeWithoutAnotherPayment() throws Exception {
        String actor = testStaffBearer();
        var refund = pendingRefundWithRecipient(actor);
        startQr(refund, actor);
        var complete = debitFor(refund);
        var copy = new LinkedHashMap<>(complete);
        copy.remove("id");
        copy.remove("transferType");
        var notice = sendPartial(copy);
        var reference = notice.getProviderReference();
        // Recreate the two independent rows retained by the old handler.
        notice.setProviderReference(null);
        events.saveAndFlush(notice);
        var paid = sendPartial(complete);
        assertEquals(RefundStatus.SUCCEEDED, refunds.findById(refund.getId()).orElseThrow().getStatus());
        notice = events.findById(notice.getId()).orElseThrow();
        notice.setProviderReference(reference);
        events.saveAndFlush(notice);
        long before = journal.count();
        for (int i = 0; i < 2; i++) signed(mapper.writeValueAsBytes(complete), timestamp()).andExpect(status().isOk());
        assertEquals(PaymentProviderEventStatus.IGNORED, events.findById(notice.getId()).orElseThrow().getStatus());
        assertEquals(PaymentProviderEventStatus.PROCESSED, events.findById(paid.getId()).orElseThrow().getStatus());
        assertEquals(before, journal.count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"two-refunds", "two-revisions", "split-revisions", "split-reversed", "unallocated",
            "split-other-refund", "split-no-code", "split-no-direction", "split-late-unknown", "split-both-partial",
            "split-missing-amount", "split-missing-time"})
    void disputeBlocksOpeningFallbackAndUsingAnAlreadyUploadedProof(String mode) throws Exception {
        String staff = testStaffBearer();
        String admin = testBearer(UserType.ADMIN);
        var a = pendingRefundWithRecipient(staff);
        var b = pendingRefundWithRecipient(staff);
        startQr(a, admin);
        startQr(b, admin);
        String base = "/api/payments/refund/";
        byte[] reason = mapper.writeValueAsBytes(Map.of("reason", "Đã kiểm tra giao dịch thử chưa có webhook"));
        mvc.perform(patch(base + a.getId() + "/manual-fallback/open").header("Authorization", admin)
                        .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json").content(reason))
                .andExpect(status().isOk());
        var info = mapper.readTree(mvc.perform(get(base + a.getId() + "/manual-details").header("Authorization", staff))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        var proof = mapper.readTree(mvc.perform(multipart("/files/upload").file(receipt()).param("folder", "REFUND_PROOFS")
                        .param("refundId", a.getId()).header("Authorization", staff))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        var debit = debitFor(a);
        if (mode.equals("unallocated")) {
            // A bank debit under this RF may have been posted before dispute markers existed.
            for (var refund : List.of(a, b)) {
                var different = debitFor(refund);
                different.put("transferAmount", 34999);
                long entries = journal.count();
                signed(mapper.writeValueAsBytes(different), timestamp()).andExpect(status().isOk());
                assertEquals(entries + 1, journal.count());
                assertFalse(events.hasDisputedRefund(refund.getRefundCode()));
                assertNoRefundQr(refund, staff);
            }
        } else if (mode.startsWith("split-")) {
            for (var refund : List.of(a, b)) {
                var full = debitFor(refund);
                full.put("content", refund.getRefundCode() + " TK2");
                var partial = new LinkedHashMap<>(full);
                partial.remove("id");
                partial.put("content", refund.getRefundCode() + " TK1");
                if (mode.equals("split-no-direction")) partial.remove("transferType");
                if (mode.equals("split-other-refund")) full.put("content",
                        (refund == a ? b : a).getRefundCode() + " TK1");
                if (mode.equals("split-no-code")) full.put("content", "PAYMENT");
                if (mode.equals("split-late-unknown") || mode.equals("split-both-partial")) {
                    partial.remove("transferType");
                    if (mode.equals("split-late-unknown")) full.put("content", "TRANSFER");
                    else full.remove("id");
                }
                if (mode.startsWith("split-missing-")) {
                    full.put("content", "TRANSFER");
                    partial.remove(mode.endsWith("amount") ? "transferAmount" : "transactionDate");
                }
                var sequence = mode.equals("split-reversed") || mode.equals("split-late-unknown")
                        ? List.of(full, partial) : List.of(partial, full);
                for (var body : List.of(sequence.get(0), sequence.get(1), full))
                    signed(mapper.writeValueAsBytes(body), timestamp()).andExpect(status().isOk());
                if (!mode.startsWith("split-missing-")) assertTrue(events.hasDisputedRefund(refund.getRefundCode()));
                assertNoRefundQr(refund, staff);
            }
        } else if (mode.equals("two-revisions")) {
            for (var refund : List.of(a, b)) {
                var contradictory = debitFor(refund);
                contradictory.put("content", refund.getRefundCode() + " TK1 / " + refund.getRefundCode() + " TK2");
                sendPartial(contradictory);
                assertNoRefundQr(refund, staff);
            }
        } else {
            debit.put("content", a.getRefundCode() + " TK1 / " + b.getRefundCode() + " TK1");
            sendPartial(debit);
        }
        long before = journal.count();
        mvc.perform(get(base + a.getId() + "/manual-details").header("Authorization", admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.receiptDisputed").value(true));
        mvc.perform(patch(base + b.getId() + "/manual-fallback/open").header("Authorization", admin)
                        .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json").content(reason))
                .andExpect(status().isBadRequest());
        var completion = Map.of("fallbackReason", "Đối chiếu chứng từ tại quầy",
                "recipientId", info.required("recipientId").asText(), "recipientVersion", info.required("recipientVersion").asLong(),
                "proofAssetId", proof.required("assetId").asLong(), "refundVersion", proof.required("refundVersion").asLong(),
                "transferredAt", LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh")).minusMinutes(1).toString());
        mvc.perform(patch(base + a.getId() + "/manual-complete").header("Authorization", staff)
                        .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json")
                        .content(mapper.writeValueAsBytes(completion)))
                .andExpect(status().isBadRequest());
        // A complete, undisputed debit received first must never be reversed by a later conflict.
        assertEquals(mode.equals("split-reversed") ? RefundStatus.SUCCEEDED : RefundStatus.REQUESTED,
                refunds.findById(a.getId()).orElseThrow().getStatus());
        assertEquals(before, journal.count());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anObservedWrongAmountOnlyAllowsAnIndependentVerifiedDebit(boolean separateReference) throws Exception {
        String staff = testStaffBearer();
        var refund = pendingRefundWithRecipient(staff);
        startQr(refund, staff);
        var wrong = debitFor(refund);
        wrong.put("transferAmount", 34999);
        var correct = debitFor(refund);
        if (!separateReference) correct.put("referenceCode", wrong.get("referenceCode"));
        long before = journal.count();
        signed(mapper.writeValueAsBytes(wrong), timestamp()).andExpect(status().isOk());
        assertEquals(RefundStatus.REQUESTED, refunds.findById(refund.getId()).orElseThrow().getStatus());
        assertNoRefundQr(refund, staff);
        for (var receipt : List.of(correct, wrong, correct)) {
            signed(mapper.writeValueAsBytes(receipt), timestamp()).andExpect(status().isOk());
        }
        var original = events.findByProviderAndProviderEventId(
                PaymentProvider.SEPAY, wrong.get("id").toString()).orElseThrow();
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, original.getStatus());
        var saved = refunds.findById(refund.getId()).orElseThrow();
        assertEquals(separateReference ? RefundStatus.SUCCEEDED : RefundStatus.REQUESTED, saved.getStatus());
        if (separateReference) {
            assertEquals(RefundCompletionMethod.SEPAY_WEBHOOK, saved.getCompletionMethod());
            var matched = events.findByProviderAndProviderEventId(
                    PaymentProvider.SEPAY, correct.get("id").toString()).orElseThrow();
            assertEquals(matched.getId(), saved.getCompletionProviderEvent().getId());
        }
        assertEquals(before + 2, journal.count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"same", "amount", "reference", "other-refund"})
    void lateRefundCodeHoldsQrButOnlyMatchingCompleteReceiptCanSettle(String mode) throws Exception {
        String actor = testStaffBearer();
        var a = pendingRefundWithRecipient(actor);
        var b = pendingRefundWithRecipient(actor);
        startQr(a, actor);
        startQr(b, actor);
        var complete = debitFor(a);
        var partial = new LinkedHashMap<>(complete);
        partial.remove("transactionDate");
        var unnamed = new LinkedHashMap<>(partial);
        unnamed.put("content", "BANK");
        if (mode.equals("amount")) unnamed.put("transferAmount", 34000);
        if (mode.equals("reference")) unnamed.put("referenceCode", "OTHER-REFERENCE");
        var first = sendPartial(unnamed);
        long before = journal.count();
        for (var body : List.of(partial, partial, unnamed))
            signed(mapper.writeValueAsBytes(body), timestamp()).andExpect(status().isOk());
        var pending = events.findById(first.getId()).orElseThrow();
        assertEquals(first.getPayloadHash(), pending.getPayloadHash());
        assertNull(pending.getVerifiedReceiptHash());
        assertEquals(before, journal.count());
        assertNoRefundQr(a, actor);
        assertFalse(events.blocksPayout(b));
        assertEquals(400, ignoreAtVersion(pending, actor));
        if (mode.equals("other-refund")) complete.put("content", "HOAN " + b.getRefundCode());
        for (int i = 0; i < 2; i++) signed(mapper.writeValueAsBytes(complete), timestamp()).andExpect(status().isOk());
        boolean settled = mode.equals("same");
        assertEquals(settled ? RefundStatus.SUCCEEDED : RefundStatus.REQUESTED, refunds.findById(a.getId()).orElseThrow().getStatus());
        assertEquals(RefundStatus.REQUESTED, refunds.findById(b.getId()).orElseThrow().getStatus());
        assertEquals(mode.equals("other-refund"), events.blocksPayout(b));
        assertEquals(before + (settled ? 1 : 0), journal.count());
        assertEquals(settled ? 0 : 1, sePayService.reviewPage(a.getRefundCode(), 0, 10).total());
    }

    private void assertNoRefundQr(PaymentRefund refund, String bearer) throws Exception {
        mvc.perform(get("/api/payments/refund/" + refund.getId() + "/manual-details").header("Authorization", bearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.refundQrCodeUrl").doesNotExist());
    }

    private PaymentProviderEvent sendPartial(Map<String,Object> value) throws Exception {
        byte[] raw = mapper.writeValueAsBytes(value);
        signed(raw, timestamp()).andExpect(status().isOk());
        var digest = identity.sha256(raw);
        return events.findAll().stream().filter(e -> digest.equals(e.getPayloadHash())).findFirst().orElseThrow();
    }

    private int ignoreAtVersion(PaymentProviderEvent receipt, String bearer) throws Exception {
        return mvc.perform(patch("/api/payments/sepay/events/" + receipt.getId() + "/ignore")
                .header("Authorization", bearer).header("Idempotency-Key", UUID.randomUUID())
                .contentType("application/json").content(mapper.writeValueAsBytes(
                        Map.of("reason", "Đã đối chiếu giao dịch", "eventVersion", receipt.getVersion()))))
                .andReturn().getResponse().getStatus();
    }

    @ParameterizedTest
    @ValueSource(strings = {"before", "after"})
    void correctedCreditRequiresAFreshReview(String when) throws Exception {
        var full = transfer(ACCOUNT);
        var partial = new LinkedHashMap<>(full);
        partial.remove("id");
        var old = sendPartial(partial);
        String user = testStaffBearer();
        if (when.equals("before")) assertEquals(200, ignoreAtVersion(old, user));
        long entries = journal.count();
        signed(mapper.writeValueAsBytes(full), timestamp()).andExpect(status().isOk());
        if (when.equals("after")) assertEquals(409, ignoreAtVersion(old, user));
        var actual = events.findById(old.getId()).orElseThrow();
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, actual.getStatus());
        assertEquals(full.get("id").toString(), actual.getProviderEventId());
        assertEquals(entries + 1, journal.count());
        mvc.perform(get("/api/payments/sepay/events/" + actual.getId()).header("Authorization", user))
                .andExpect(status().isOk()).andExpect(jsonPath("$.eventVersion").value(actual.getVersion().intValue()));
        assertEquals(200, ignoreAtVersion(actual, user));
    }

    @ParameterizedTest
    @ValueSource(strings = {"same-ref", "no-ref", "opposite", "legacy", "busy-ref"})
    void distinctWebhookIdsMustNotBeLostToAnAlias(String mode) throws Exception {
        var first = transfer(ACCOUNT);
        if (!mode.equals("same-ref")) first.put("referenceCode", "");
        first.put("accumulated", 0);
        var other = new LinkedHashMap<>(first);
        other.put("id", IDS.incrementAndGet());
        if (mode.equals("opposite")) other.put("transferType", "out");
        long entries = journal.count(), count = events.count();
        if (mode.equals("busy-ref")) {
            var partial = new LinkedHashMap<>(other);
            partial.remove("transactionDate");
            sendPartial(partial);
        }
        var prior = sendPartial(first);
        if (mode.equals("legacy")) {
            prior.setVerifiedReceiptHash(null);
            prior.setCompactPayloadHash(null);
            events.saveAndFlush(prior);
        }
        byte[] raw = mapper.writeValueAsBytes(other);
        signed(raw, timestamp()).andExpect(status().isOk());
        signed(raw, timestamp()).andExpect(status().isOk());
        assertEquals(count + 2, events.count());
        assertEquals(entries + 2, journal.count());
        var next = events.findByProviderAndProviderEventId(PaymentProvider.SEPAY, other.get("id").toString()).orElseThrow();
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, next.getStatus());
        assertEquals(other.get("transferType"), next.getTransferType());
    }

    @Test
    void concurrentCorrectionsOfOneReferenceRetainBothWebhookIds() throws Exception {
        var first = transfer(ACCOUNT);
        var other = new LinkedHashMap<>(first);
        other.put("id", IDS.incrementAndGet());
        var partial = new LinkedHashMap<>(first);
        partial.remove("id");
        long entries = journal.count(), count = events.count();
        sendPartial(partial);
        byte[] one = mapper.writeValueAsBytes(first), two = mapper.writeValueAsBytes(other);
        assertEquals(200, raceWithDebit(one, () -> signed(two, timestamp()).andReturn().getResponse().getStatus()));
        assertEquals(count + 2, events.count());
        for (var body : List.of(first, other)) {
            var saved = events.findByProviderAndProviderEventId(PaymentProvider.SEPAY, body.get("id").toString()).orElseThrow();
            assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, saved.getStatus());
        }
        signed(one, timestamp()).andExpect(status().isOk());
        signed(two, timestamp()).andExpect(status().isOk());
        assertEquals(entries + 2, journal.count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"different", "two", "repeated"})
    void onlyOneDistinctPaymentCodeMayBePersistedForAutomaticRecovery(String mode) throws Exception {
        var body = transfer(ACCOUNT);
        String first = body.get("code").toString();
        String other = "LPOTHER" + IDS.incrementAndGet();
        if (mode.equals("two")) body.put("code", null);
        body.put("content", mode.equals("different") ? other : first + " " + (mode.equals("two") ? other : first));
        var row = sendPartial(body);
        assertEquals(mode.equals("repeated") ? first : null, row.getPaymentCode());
        assertNull(row.getPaymentTransaction());
    }

    private PaymentProviderEvent legacyReceipt(Map<String, Object> debit) throws Exception {
        String id = debit.get("id").toString(), when = debit.get("transactionDate").toString();
        String ref = debit.get("referenceCode").toString();
        return PaymentProviderEvent.builder().provider(PaymentProvider.SEPAY)
                .providerEventId(id).providerTxnId(id).dedupKey("legacy-" + id)
                .providerReference(identity.stableProviderReference(ref, ACCOUNT, "out", 35_000L,
                        10_000L, when, debit.get("content").toString()))
                .bankReferenceCode(ref).transferType("out").amount(35_000L)
                .merchantAccountId(sePayService.configuredMerchantAccountId())
                .providerOccurredAt(when).providerOccurredAtUtc(identity.parseProviderOccurredAt(when))
                .receivedAtUtc(Instant.now()).processingAttempts(1)
                .payloadHash(identity.sha256(mapper.writeValueAsBytes(debit)))
                .status(PaymentProviderEventStatus.PROCESSING).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"utc", "no-raw-stale", "raw", "bank", "provider-ref", "attempt", "txn",
            "received", "expired-retry", "processing", "backoff", "valid", "valid-sparse", "valid-old-no-ref"})
    void originalDebitMustAgreeWithEveryStoredFieldBeforeRecovery(String mode) throws Exception {
        var refund = pendingRefundWithRecipient(testStaffBearer());
        var debit = debitFor(refund);
        if (mode.equals("valid-old-no-ref")) debit.put("referenceCode", "");
        var old = legacyReceipt(debit);
        switch (mode) {
            case "valid-old-no-ref" -> old.setProviderReference(old.getProviderReference().replace("SEPAY-FP-OUT-", "SEPAY-FP-"));
            case "no-raw-stale", "valid-sparse" -> { old.setProviderOccurredAt(null); old.setBankReferenceCode(null); }
            case "raw" -> old.setProviderOccurredAt(old.getProviderOccurredAtUtc().minusSeconds(3600).toString());
            case "bank" -> old.setBankReferenceCode("OTHER");
            case "provider-ref" -> old.setProviderReference("OTHER");
            case "attempt" -> old.setRefundAttempt(refund.getRefundCode() + " TK77");
            case "txn" -> old.setProviderTxnId("OTHER");
            case "received" -> old.setStatus(PaymentProviderEventStatus.RECEIVED);
            case "expired-retry", "backoff" -> {
                old.setStatus(PaymentProviderEventStatus.FAILED_RETRYABLE);
                old.setNextRetryAtUtc(Instant.ofEpochSecond(Instant.now().getEpochSecond()
                        + (mode.equals("backoff") ? 300 : -1)));
            }
        }
        if (List.of("utc", "no-raw-stale", "received", "expired-retry", "processing", "backoff").contains(mode))
            old.setProviderOccurredAtUtc(old.getProviderOccurredAtUtc().minusSeconds(7 * 86400L));
        var saved = events.saveAndFlush(old);
        long entries = journal.count(), count = events.count();
        boolean active = mode.equals("processing") || mode.equals("backoff");
        if (!active && saved.getStatus() == PaymentProviderEventStatus.PROCESSING)
            sePayService.recoverInterrupted(saved);
        byte[] bytes = mapper.writeValueAsBytes(debit);
        signed(bytes, timestamp()).andExpect(status().isOk());
        signed(bytes, timestamp()).andExpect(status().isOk());
        var latest = events.findById(saved.getId()).orElseThrow();
        var result = refunds.findById(refund.getId()).orElseThrow();
        assertEquals(count, events.count());
        if (mode.startsWith("valid")) {
            assertEquals(RefundStatus.SUCCEEDED, result.getStatus());
            assertEquals(entries + 1, journal.count());
            assertEquals(PaymentProviderEventStatus.PROCESSED, latest.getStatus());
            return;
        }
        assertEquals(RefundStatus.REQUESTED, result.getStatus());
        assertNull(result.getCompletionProviderEvent());
        assertNull(latest.getPaymentCode());
        assertEquals(saved.getRefundAttempt(), latest.getRefundAttempt());
        assertEquals(saved.getProviderOccurredAtUtc(), latest.getProviderOccurredAtUtc());
        assertEquals(saved.getBankReferenceCode(), latest.getBankReferenceCode());
        assertEquals(entries, journal.count());
        if (active) {
            assertEquals(saved.getStatus(), latest.getStatus());
            assertEquals(saved.getNextRetryAtUtc(), latest.getNextRetryAtUtc());
        } else {
            assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, latest.getStatus());
            assertTrue(events.hasIncompleteLegacyDebit(35_000L, saved.getReceivedAtUtc().minusSeconds(1)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"worker", "replay", "signed-reference", "future-at-receipt", "original-arrives-late",
            "worker-no-id", "different-memo", "worker-wrong-reference"})
    void interruptedDebitCannotBypassEvidenceChecks(String mode) throws Exception {
        var refund = pendingRefundWithRecipient(testStaffBearer());
        var debit = debitFor(refund);
        var old = legacyReceipt(debit);
        if (!mode.equals("original-arrives-late")) old.setPaymentCode(refund.getRefundCode());
        if (mode.equals("signed-reference") || mode.equals("worker-wrong-reference")) old.setBankReferenceCode("OTHER");
        else if (mode.equals("worker-no-id")) {
            old.setProviderTxnId(null);
            old.setProviderEventId("missing-" + old.getPayloadHash().substring(0, 24));
        } else if (mode.equals("different-memo")) {
            debit.put("content", debit.get("content") + " TK99");
        } else if (mode.equals("future-at-receipt") || mode.equals("original-arrives-late"))
            old.setReceivedAtUtc(old.getProviderOccurredAtUtc().minusSeconds(3600));
        else old.setProviderOccurredAtUtc(old.getProviderOccurredAtUtc().minusSeconds(3600));
        if (!mode.startsWith("worker")) old.setStatus(PaymentProviderEventStatus.RECEIVED);
        var saved = events.saveAndFlush(old);
        long entries = journal.count();
        if (mode.startsWith("worker")) sePayService.recoverInterrupted(saved);
        if (!mode.equals("worker-no-id"))
            signed(mapper.writeValueAsBytes(debit), timestamp()).andExpect(status().isOk());
        assertEquals(RefundStatus.REQUESTED, refunds.findById(refund.getId()).orElseThrow().getStatus());
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, events.findById(saved.getId()).orElseThrow().getStatus());
        assertEquals(entries, journal.count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"valid", "different-bytes", "contradictory-reference", "stale-time"})
    void replayOfStoredLegacyDebitFinishesOnlyItsPendingRefund(String mode) throws Exception {
        var refund = pendingRefundWithRecipient(testStaffBearer());
        var debit = debitFor(refund);
        var old = legacyReceipt(debit);
        old.setStatus(PaymentProviderEventStatus.PROCESSED);
        old.setPaymentCode(refund.getRefundCode());
        if (mode.equals("different-bytes")) old.setPayloadHash("1".repeat(64));
        if (mode.equals("contradictory-reference")) old.setBankReferenceCode("OTHER");
        if (mode.equals("stale-time")) old.setProviderOccurredAtUtc(old.getProviderOccurredAtUtc().minusSeconds(3600));
        var posted = events.saveAndFlush(old);
        var pending = refunds.findById(refund.getId()).orElseThrow();
        pending.setStatus(RefundStatus.PROCESSING);
        pending.setCompletionProviderEvent(posted);
        refunds.saveAndFlush(pending);
        long entries = journal.count();
        byte[] body = mapper.writeValueAsBytes(debit);
        signed(body, timestamp()).andExpect(status().isOk());
        signed(body, timestamp()).andExpect(status().isOk());
        var saved = refunds.findById(refund.getId()).orElseThrow();
        if (mode.equals("valid")) {
            assertEquals(RefundStatus.SUCCEEDED, saved.getStatus());
            assertEquals(entries + 1, journal.count());
        } else {
            assertEquals(RefundStatus.PROCESSING, saved.getStatus());
            assertNull(saved.getActualRefundAmount());
            assertEquals(entries, journal.count());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"other-code", "account", "bank-without-date", "fraction", "fraction-replay", "attempt"})
    void recoveryNeverPostsAnUnverifiedLegacyDebit(String problem) throws Exception {
        var staff = testStaffBearer();
        var a = pendingRefundWithRecipient(staff);
        var b = pendingRefundWithRecipient(staff);
        var d = debitFor(a);
        String attempt = a.getRefundCode() + " TK1";
        d.put("content", "HOAN " + attempt);
        if (problem.startsWith("fraction")) d.put("transferAmount", new BigDecimal("35000.5"));
        var old = legacyReceipt(d);
        old.setPaymentCode(problem.equals("other-code") ? b.getRefundCode() : a.getRefundCode());
        old.setRefundAttempt(problem.equals("attempt") ? a.getRefundCode() + " TK2" : attempt);
        old.setMessage("SEPAY_DEBIT_V1 " + attempt);
        if (problem.equals("account")) old.setAccountNumberMasked("****9999");
        if (problem.equals("bank-without-date")) {
            old.setProviderOccurredAt(null);
            old.setBankReferenceCode("OTHER");
        }
        var stored = events.saveAndFlush(old);
        long entries = journal.count();
        if (!problem.equals("fraction")) signed(mapper.writeValueAsBytes(d), timestamp()).andExpect(status().isOk());
        sePayService.recoverInterrupted(stored);
        assertEquals(RefundStatus.REQUESTED, refunds.findById(a.getId()).orElseThrow().getStatus());
        assertEquals(RefundStatus.REQUESTED, refunds.findById(b.getId()).orElseThrow().getStatus());
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, events.findById(stored.getId()).orElseThrow().getStatus());
        assertEquals(entries, journal.count());
        if (problem.equals("other-code")) {
            assertTrue(events.blocksPayout(a), "The refund named by the attempt must not be paid again");
            assertTrue(events.blocksPayout(b), "The conflicting code must stay on hold");
            assertFalse(events.blocksPayout(pendingRefundWithRecipient(staff)),
                    "The amount alone does not identify the debit");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-id", "future", "truncated"})
    void interruptedCreditCannotTurnAnInvalidRedeliveryIntoCash(String problem) throws Exception {
        var transfer = transfer(ACCOUNT);
        if (problem.equals("missing-id")) transfer.remove("id");
        if (problem.equals("future")) transfer.put("transactionDate", Instant.now().plusSeconds(120).toString());
        if (problem.equals("truncated")) transfer.put("transferAmount", new BigDecimal("10000.50"));
        byte[] body = mapper.writeValueAsBytes(transfer);
        String hash = identity.sha256(body);
        String txn = transfer.get("id") == null ? null : transfer.get("id").toString();
        String id = txn == null ? "missing-" + hash.substring(0, 24) : txn;
        String when = transfer.get("transactionDate").toString();
        var old = events.saveAndFlush(PaymentProviderEvent.builder().provider(PaymentProvider.SEPAY)
                .providerEventId(id).providerTxnId(txn).dedupKey("old-" + id)
                .merchantAccountId(sePayService.configuredMerchantAccountId()).paymentCode(transfer.get("code").toString())
                .transferType("in").amount(10_000L).providerOccurredAt(when)
                .providerOccurredAtUtc(identity.parseProviderOccurredAt(when)).receivedAtUtc(Instant.now())
                .processingAttempts(1).payloadHash(hash).status(PaymentProviderEventStatus.PROCESSING).build());
        long entries = journal.count();
        signed(body, timestamp()).andExpect(status().isOk());
        sePayService.recoverInterrupted(old);
        var after = events.findById(old.getId()).orElseThrow();
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, after.getStatus());
        assertNotNull(after.getLastError());
        assertEquals(entries, journal.count());
    }

    @Test
    void signedTimeCorrectionRestoresManualReviewOnlyForTheSameTransfer() throws Exception {
        var credit = transfer(ACCOUNT);
        byte[] valid = mapper.writeValueAsBytes(credit);
        credit.remove("transactionDate");
        long before = journal.count();
        signed(mapper.writeValueAsBytes(credit), timestamp()).andExpect(status().isOk());
        var event = events.findByProviderAndProviderEventId(PaymentProvider.SEPAY, credit.get("id").toString()).orElseThrow();
        var different = mapper.readTree(valid);
        ((com.fasterxml.jackson.databind.node.ObjectNode) different).put("referenceCode", "UNRELATED");
        signed(mapper.writeValueAsBytes(different), timestamp()).andExpect(status().isOk());
        assertEquals(before, journal.count());
        assertNotNull(events.findById(event.getId()).orElseThrow().getLastError());
        signed(valid, timestamp()).andExpect(status().isOk());
        signed(valid, timestamp()).andExpect(status().isOk());
        var updated = events.findById(event.getId()).orElseThrow();
        assertNull(updated.getLastError());
        assertNotNull(updated.getProviderOccurredAtUtc());
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, updated.getStatus());
        assertEquals(before + 1, journal.count());
    }

    @Test
    void missingIdentifierCannotMultiplyUnverifiedReceiptsOrBlockTheOriginal() throws Exception {
        var credit = transfer(ACCOUNT);
        byte[] valid = mapper.writeValueAsBytes(credit);
        credit.remove("id");
        long before = events.count(), entries = journal.count();
        signed(mapper.writeValueAsBytes(credit), timestamp()).andExpect(status().isOk());
        signed(mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(credit), timestamp()).andExpect(status().isOk());
        assertEquals(before + 1, events.count());
        assertEquals(entries, journal.count());
        signed(valid, timestamp()).andExpect(status().isOk());
        signed(mapper.writeValueAsBytes(credit), timestamp()).andExpect(status().isOk());
        assertEquals(before + 1, events.count());
        assertEquals(entries + 1, journal.count());
    }

    @Test
    void changingAnAttestedCodeAndAttemptTogetherCannotRedirectALeasedDebit() throws Exception {
        var staff = testStaffBearer();
        var target = pendingRefundWithRecipient(staff);
        var other = pendingRefundWithRecipient(staff);
        var debit = debitFor(target);
        debit.put("content", "HOAN " + target.getRefundCode() + " TK1");
        var old = legacyReceipt(debit);
        old.setPaymentCode(target.getRefundCode());
        var row = events.saveAndFlush(old);
        long entries = journal.count();
        signed(mapper.writeValueAsBytes(debit), timestamp()).andExpect(status().isOk());
        var attested = events.findById(row.getId()).orElseThrow();
        assertNotNull(attested.getVerifiedReceiptHash());
        attested.setPaymentCode(other.getRefundCode());
        attested.setRefundAttempt(other.getRefundCode() + " TK1");
        attested.setMessage("SEPAY_DEBIT_V1 " + attested.getRefundAttempt());
        sePayService.recoverInterrupted(events.saveAndFlush(attested));
        assertEquals("SEPAY_RECEIPT_CONFLICT", events.findById(row.getId()).orElseThrow().getLastError());
        assertEquals(RefundStatus.REQUESTED, refunds.findById(other.getId()).orElseThrow().getStatus());
        assertEquals(entries, journal.count());
    }

    @Test
    void verifiedOriginalReleasesAnInterruptedClaimOnlyOnceAfterItsLease() throws Exception {
        var refund = pendingRefundWithRecipient(testStaffBearer());
        var debit = debitFor(refund);
        var old = legacyReceipt(debit);
        old.setPaymentCode(refund.getRefundCode());
        old.setRefundAttempt("NO_REVISION");
        var row = events.saveAndFlush(old);
        long entries = journal.count();
        sePayService.recoverInterrupted(row);
        var waiting = events.findById(row.getId()).orElseThrow();
        assertEquals("SEPAY_NEEDS_ORIGINAL", waiting.getLastError());
        assertEquals(entries, journal.count());
        byte[] raw = mapper.writeValueAsBytes(debit);
        assertEquals(200, raceWithDebit(raw,
                () -> signed(raw, timestamp()).andReturn().getResponse().getStatus()));
        assertEquals(RefundStatus.SUCCEEDED, refunds.findById(refund.getId()).orElseThrow().getStatus());
        assertEquals(PaymentProviderEventStatus.PROCESSED, events.findById(row.getId()).orElseThrow().getStatus());
        assertEquals(entries + 1, journal.count());
    }

    @Test
    void concurrentCorrectionsNeverDoublePostOrMergeAnotherTransferOfTheSameAmount() throws Exception {
        var first = transfer(ACCOUNT);
        var next = transfer(ACCOUNT);
        next.put("transactionDate", first.get("transactionDate"));
        byte[] raw = mapper.writeValueAsBytes(first);
        first.remove("transactionDate");
        long entries = journal.count(), rows = events.count();
        signed(mapper.writeValueAsBytes(first), timestamp()).andExpect(status().isOk());
        assertEquals(200, raceWithDebit(raw,
                () -> signed(raw, timestamp()).andReturn().getResponse().getStatus()));
        assertEquals(entries + 1, journal.count());
        signed(mapper.writeValueAsBytes(next), timestamp()).andExpect(status().isOk());
        assertEquals(rows + 2, events.count());
        assertEquals(entries + 2, journal.count());
    }

    @Test
    void harmlessJsonSpacingCanFinishOnlyTheLinkedLegacyRefund() throws Exception {
        var refund = pendingRefundWithRecipient(testStaffBearer());
        var debit = debitFor(refund);
        var old = legacyReceipt(debit);
        old.setStatus(PaymentProviderEventStatus.PROCESSED);
        old.setPaymentCode(refund.getRefundCode());
        var posted = events.saveAndFlush(old);
        var pending = refunds.findById(refund.getId()).orElseThrow();
        pending.setStatus(RefundStatus.PROCESSING);
        pending.setCompletionProviderEvent(posted);
        refunds.saveAndFlush(pending);
        long entries = journal.count();
        byte[] pretty = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(debit);
        debit.put("referenceCode", "OTHER-BANK-REFERENCE");
        signed(mapper.writeValueAsBytes(debit), timestamp()).andExpect(status().isOk());
        assertEquals("SEPAY_PENDING_COMPLETION", events.findById(posted.getId()).orElseThrow().getLastError());
        assertEquals(RefundStatus.PROCESSING, refunds.findById(refund.getId()).orElseThrow().getStatus());
        assertEquals(entries, journal.count());
        mvc.perform(patch("/api/payments/sepay/events/" + posted.getId() + "/ignore")
                        .header("Authorization", testBearer(UserType.ADMIN)).header("Idempotency-Key", UUID.randomUUID())
                        .contentType("application/json").content(mapper.writeValueAsBytes(
                                Map.of("reason", "Phiếu vẫn đang chờ chứng từ gốc"))))
                .andExpect(status().isBadRequest());
        signed(pretty, timestamp()).andExpect(status().isOk());
        signed(pretty, timestamp()).andExpect(status().isOk());
        assertEquals(RefundStatus.SUCCEEDED, refunds.findById(refund.getId()).orElseThrow().getStatus());
        assertEquals(entries + 1, journal.count());
    }

    @Test
    void staffCompletesFallbackWithReceiptOnlyAfterAdminOpensIt() throws Exception {
        String staff = testStaffBearer();
        String admin = testBearer(UserType.ADMIN);
        var refund = pendingRefundWithRecipient(staff);
        String path = "/api/payments/refund/" + refund.getId();
        startQr(refund, admin);
        String originalQr = mapper.readTree(mvc.perform(get(path + "/manual-details").header("Authorization", admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).required("refundQrCodeUrl").asText();
        byte[] reason = mapper.writeValueAsBytes(Map.of("reason", "Đã kiểm tra giao dịch thử chưa có webhook"));
        mvc.perform(patch(path + "/manual-fallback/open").header("Authorization", staff)
                        .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json").content(reason))
                .andExpect(status().isForbidden());
        mvc.perform(multipart("/files/upload").file(receipt()).param("folder", "REFUND_PROOFS")
                        .param("refundId", refund.getId()).header("Authorization", staff)).andExpect(status().isBadRequest());
        mvc.perform(patch(path + "/manual-fallback/open").header("Authorization", admin)
                        .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json").content(reason))
                .andExpect(status().isOk());
        var details = mvc.perform(get(path + "/manual-details").header("Authorization", staff))
                .andExpect(status().isOk()).andExpect(jsonPath("$.fallbackOpened").value(true)).andReturn();
        var info = mapper.readTree(details.getResponse().getContentAsByteArray());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fallbackReason", "Đối chiếu chứng từ tại quầy");
        body.put("recipientId", info.get("recipientId").asText());
        body.put("recipientVersion", info.get("recipientVersion").asLong());
        body.put("transferredAt", LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh")).minusMinutes(1).toString());
        long beforeReceipts = auditLogs.count();
        mvc.perform(patch(path + "/manual-complete").header("Authorization", staff).header("Idempotency-Key", UUID.randomUUID())
                        .contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isBadRequest());
        var upload = mvc.perform(multipart("/files/upload").file(receipt()).param("folder", "REFUND_PROOFS")
                        .param("refundId", refund.getId()).header("Authorization", staff)).andExpect(status().isOk()).andReturn();
        var firstProof = mapper.readTree(upload.getResponse().getContentAsByteArray());
        String firstId = firstProof.get("assetId").asText();
        assertEquals(beforeReceipts, auditLogs.count());
        mvc.perform(patch(path + "/manual-fallback/return-to-qr").header("Authorization", admin)
                        .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json")
                        .content(mapper.writeValueAsBytes(Map.of("refundVersion", firstProof.get("refundVersion").asLong(), "transferState", "NOT_SENT"))))
                .andExpect(status().isOk());
        mvc.perform(get(path + "/manual-details").header("Authorization", admin))
                .andExpect(jsonPath("$.fallbackOpened").value(false)).andExpect(jsonPath("$.awaitingBankConfirmation").value(true))
                .andExpect(jsonPath("$.refundQrCodeUrl").value(originalQr)).andExpect(jsonPath("$.proofAssetId").value(firstProof.get("assetId").asInt()))
                .andExpect(jsonPath("$.refundCode").value(refund.getRefundCode()));
        body.put("proofAssetId", firstProof.get("assetId").asLong());
        body.put("refundVersion", firstProof.get("refundVersion").asLong());
        mvc.perform(patch(path + "/manual-complete").header("Authorization", staff).header("Idempotency-Key", UUID.randomUUID())
                        .contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isConflict());
        mvc.perform(patch(path + "/manual-fallback/open").header("Authorization", admin).header("Idempotency-Key", UUID.randomUUID())
                        .contentType("application/json").content(reason)).andExpect(status().isOk());
        mvc.perform(get(path + "/manual-details").header("Authorization", admin))
                .andExpect(jsonPath("$.fallbackOpened").value(true)).andExpect(jsonPath("$.refundQrCodeUrl").doesNotExist())
                .andExpect(jsonPath("$.proofImageUrl").value(firstProof.get("url").asText()));
        long beforeReplacement = auditLogs.count();
        mvc.perform(multipart("/files/upload").file(receipt()).param("folder", "REFUND_PROOFS")
                        .param("refundId", refund.getId()).param("previousProofAssetId", firstId).header("Authorization", staff))
                .andExpect(status().isForbidden());
        var replacement = mvc.perform(multipart("/files/upload").file(receipt()).param("folder", "REFUND_PROOFS")
                        .param("refundId", refund.getId()).param("previousProofAssetId", firstId).header("Authorization", admin))
                .andExpect(status().isOk()).andReturn();
        var newProof = mapper.readTree(replacement.getResponse().getContentAsByteArray());
        assertEquals(beforeReplacement, auditLogs.count());
        assertEquals(MediaAssetStatus.ORPHANED, mediaAssets.findById(firstProof.get("assetId").asLong()).orElseThrow().getStatus());
        mvc.perform(multipart("/files/upload").file(receipt()).param("folder", "REFUND_PROOFS")
                        .param("refundId", refund.getId()).param("previousProofAssetId", firstId).header("Authorization", admin))
                .andExpect(status().isConflict());
        mvc.perform(patch(path + "/manual-complete").header("Authorization", staff).header("Idempotency-Key", UUID.randomUUID())
                        .contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isConflict());
        body.put("proofAssetId", newProof.get("assetId").asLong());
        body.put("refundVersion", newProof.get("refundVersion").asLong());
        long journalBefore = journal.count();
        String key = UUID.randomUUID().toString();
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(patch(path + "/manual-complete").header("Authorization", staff).header("Idempotency-Key", key)
                            .contentType("application/json").content(mapper.writeValueAsBytes(body)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCEEDED"))
                    .andExpect(jsonPath("$.completionMethod").value("MANUAL_FALLBACK"))
                    .andExpect(jsonPath("$.actualRefundAmount").value(35_000));
        }
        var manual = refunds.findById(refund.getId()).orElseThrow();
        mvc.perform(patch(path + "/manual-fallback/return-to-qr").header("Authorization", admin)
                        .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json")
                        .content(mapper.writeValueAsBytes(Map.of("refundVersion", manual.getVersion()))))
                .andExpect(status().isConflict());
        String confirmedProof = newProof.get("assetId").asText();
        mvc.perform(multipart("/files/upload").file(receipt()).param("folder", "REFUND_PROOFS")
                        .param("refundId", refund.getId()).param("previousProofAssetId", confirmedProof)
                        .header("Authorization", admin)).andExpect(status().isBadRequest());
        mvc.perform(multipart("/files/upload").file(receipt()).param("folder", "REFUND_PROOFS")
                        .param("refundId", refund.getId()).param("previousProofAssetId", confirmedProof)
                        .param("changeReason", "Sai ảnh").header("Authorization", staff)).andExpect(status().isForbidden());
        var corrected = mvc.perform(multipart("/files/upload").file(receipt()).param("folder", "REFUND_PROOFS")
                        .param("refundId", refund.getId()).param("previousProofAssetId", confirmedProof)
                        .param("changeReason", "Biên lai rõ hơn").header("Authorization", admin)).andExpect(status().isOk()).andReturn();
        long correctedId = mapper.readTree(corrected.getResponse().getContentAsByteArray()).get("assetId").asLong();
        mvc.perform(get("/api/refund-proofs/" + correctedId).header("Authorization", admin))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "no-store"));
        mvc.perform(get("/api/refund-proofs/" + confirmedProof).header("Authorization", admin))
                .andExpect(status().isOk());
        mvc.perform(get("/api/refund-proofs/" + confirmedProof).header("Authorization", staff))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/refund-proofs/" + correctedId)).andExpect(status().is4xxClientError());
        var receiptChanges = auditLogs.findAll((root, query, cb) -> cb.equal(root.get("targetId"), refund.getId()))
                .stream().filter(log -> log.getDetailJson() != null && log.getDetailJson().has("changeReason")).toList();
        assertEquals(1, receiptChanges.size());
        var change = receiptChanges.get(0);
        assertEquals("Biên lai rõ hơn", change.getDetailJson().get("changeReason").asText());
        assertEquals("ADMIN", change.getActorRole());
        assertNotNull(change.getOccurredAtUtc());
        assertEquals(newProof.get("assetId").asLong(), change.getOldValueJson().get("proofAssetId").asLong());
        assertEquals(newProof.get("url").asText(), change.getOldValueJson().get("proofUrl").asText());
        assertEquals(correctedId, change.getNewValueJson().get("proofAssetId").asLong());
        assertEquals(MediaAssetStatus.ACTIVE, mediaAssets.findById(newProof.get("assetId").asLong()).orElseThrow().getStatus());
        mvc.perform(multipart("/files/upload").file(receipt()).param("folder", "REFUND_PROOFS")
                        .param("refundId", refund.getId()).param("previousProofAssetId", confirmedProof)
                        .param("changeReason", "Ảnh khác").header("Authorization", admin)).andExpect(status().isConflict());
        var debit = debitFor(refund);
        byte[] late = mapper.writeValueAsBytes(debit);
        signed(late, timestamp()).andExpect(status().isOk());
        signed(late, timestamp()).andExpect(status().isOk());
        var bankEvent = events.findByProviderAndProviderEventId(PaymentProvider.SEPAY, debit.get("id").toString()).orElseThrow();
        assertEquals(PaymentProviderEventStatus.PROCESSED, bankEvent.getStatus());
        var linked = refunds.findById(refund.getId()).orElseThrow();
        assertEquals(bankEvent.getId(), linked.getCompletionProviderEvent().getId());
        assertEquals(manual.getCompletionMethod(), linked.getCompletionMethod());
        assertEquals(manual.getCompletedAtUtc(), linked.getCompletedAtUtc());
        assertEquals(correctedId, linked.getProofAsset().getId());
        assertEquals(journalBefore + 1, journal.count());
        assertTrue(journal.existsByRefundId(refund.getId()));
        var matches = auditLogs.findAll((root, query, cb) -> cb.equal(root.get("targetId"), refund.getId()))
                .stream().filter(log -> log.getDetailJson() != null && log.getDetailJson().has("bankConfirmedAt")).toList();
        assertEquals(1, matches.size());
        assertEquals(bankEvent.getBankReferenceCode(), matches.get(0).getDetailJson().get("bankReferenceCode").asText());

        var separateDebit = debitFor(refund);
        signed(mapper.writeValueAsBytes(separateDebit), timestamp()).andExpect(status().isOk());
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, events.findByProviderAndProviderEventId(
                PaymentProvider.SEPAY, separateDebit.get("id").toString()).orElseThrow().getStatus());
        assertEquals(bankEvent.getId(), refunds.findById(refund.getId()).orElseThrow().getCompletionProviderEvent().getId());
    }

    @RepeatedTest(5)
    void returnToQrAndConcurrentBankDebitKeepOneRefundAndOneJournalPosting() throws Exception {
        String staff = testStaffBearer();
        String admin = testBearer(UserType.ADMIN);
        var refund = pendingRefundWithRecipient(staff);
        String path = "/api/payments/refund/" + refund.getId();
        startQr(refund, admin);
        var initial = mapper.readTree(mvc.perform(get(path + "/manual-details").header("Authorization", admin))
                .andReturn().getResponse().getContentAsByteArray());
        long journalBefore = journal.count(), refundCount = refunds.count();
        byte[] reason = mapper.writeValueAsBytes(Map.of("reason", "Kiểm tra giao dịch thử"));
        mvc.perform(patch(path + "/manual-fallback/open").header("Authorization", admin).header("Idempotency-Key", UUID.randomUUID())
                .contentType("application/json").content(reason)).andExpect(status().isOk());
        String returnPath = path + "/manual-fallback/return-to-qr";
        long openedVersion = refunds.findById(refund.getId()).orElseThrow().getVersion();
        byte[] returningToQr = mapper.writeValueAsBytes(Map.of("refundVersion", openedVersion, "transferState", "NOT_SENT"));
        mvc.perform(patch(returnPath).header("Authorization", staff).header("Idempotency-Key", UUID.randomUUID())
                .contentType("application/json").content(returningToQr)).andExpect(status().isForbidden());
        String key = UUID.randomUUID().toString();
        for (int retry = 0; retry < 2; retry++) {
            mvc.perform(patch(returnPath).header("Authorization", admin).header("Idempotency-Key", key)
                    .contentType("application/json").content(returningToQr)).andExpect(status().isOk());
        }
        mvc.perform(get(path + "/manual-details").header("Authorization", admin)).andExpect(jsonPath("$.fallbackOpened").value(false))
                .andExpect(jsonPath("$.awaitingBankConfirmation").value(true))
                .andExpect(jsonPath("$.refundQrCodeUrl").value(initial.get("refundQrCodeUrl").asText()))
                .andExpect(jsonPath("$.refundCode").value(refund.getRefundCode()));
        assertEquals(journalBefore, journal.count());

        mvc.perform(patch(path + "/manual-fallback/open").header("Authorization", admin).header("Idempotency-Key", UUID.randomUUID())
                .contentType("application/json").content(reason)).andExpect(status().isOk());
        byte[] active = mapper.writeValueAsBytes(Map.of("refundVersion",
                refunds.findById(refund.getId()).orElseThrow().getVersion()));
        byte[] debit = mapper.writeValueAsBytes(debitFor(refund));
        int returning = raceWithDebit(debit, () -> mvc.perform(patch(returnPath).header("Authorization", admin)
                .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json").content(active))
                .andReturn().getResponse().getStatus());
        assertTrue(returning == 200 || returning == 409);
        signed(debit, timestamp()).andExpect(status().isOk());
        mvc.perform(patch(returnPath).header("Authorization", admin).header("Idempotency-Key", UUID.randomUUID())
                .contentType("application/json").content(active)).andExpect(status().isConflict());
        assertEquals(RefundStatus.SUCCEEDED, refunds.findById(refund.getId()).orElseThrow().getStatus());
        assertEquals(refundCount, refunds.count());
        assertEquals(journalBefore + 1, journal.count());
    }

    @Test
    void receiptBytesRequireAnAuthorizedParticipantAndAreNeverPubliclyCached() throws Exception {
        String handler = testStaffBearer(), otherStaff = testStaffBearer(), admin = testBearer(UserType.ADMIN);
        var refund = pendingRefundWithRecipient(handler);
        var unrelated = pendingRefundWithRecipient(otherStaff);
        assertNotEquals(refund.getId(), unrelated.getId());
        mvc.perform(patch("/api/payments/refund/" + refund.getId() + "/manual-fallback/open")
                .header("Authorization", admin).header("Idempotency-Key", UUID.randomUUID()).contentType("application/json")
                .content(mapper.writeValueAsBytes(Map.of("reason", "Đã kiểm tra sao kê thử")))).andExpect(status().isOk());
        var file = receipt();
        var response = mvc.perform(multipart("/files/upload").file(file).param("folder", "REFUND_PROOFS")
                .param("refundId", refund.getId()).header("Authorization", handler)).andExpect(status().isOk()).andReturn();
        var upload = mapper.readTree(response.getResponse().getContentAsByteArray());
        assertFalse(upload.has("objectKey"));
        String path = upload.required("url").asText();
        assertEquals("/api/refund-proofs/" + upload.required("assetId").asLong(), path);
        for (String token : List.of(handler, admin)) {
            var proof = mvc.perform(get(path).header("Authorization", token)).andExpect(status().isOk()).andReturn().getResponse();
            assertEquals("no-store", proof.getHeader("Cache-Control"));
            assertEquals("nosniff", proof.getHeader("X-Content-Type-Options"));
            assertArrayEquals(file.getBytes(), proof.getContentAsByteArray());
        }
        mvc.perform(get(path)).andExpect(status().isNotFound());
        mvc.perform(get(path).header("Authorization", otherStaff)).andExpect(status().isNotFound());
        mvc.perform(get(path).header("Authorization", testBearer(UserType.CUSTOMER))).andExpect(status().isNotFound());
    }

    private void startQr(com.hotel.backend.entity.PaymentRefund refund, String bearer) throws Exception {
        mvc.perform(post("/api/reservation-operations/refunds/" + refund.getId() + "/begin").header("Authorization", bearer)
                .contentType("application/json").content(mapper.writeValueAsBytes(Map.of("version", refunds.findById(refund.getId()).orElseThrow().getVersion()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.refundQrCodeUrl").isString());
    }

    @Test
    void onlyPayoutOwnerCanMarkSubmissionAndOnlyAdminCanReopenVerifiedStandaloneRefund() throws Exception {
        String staff = testStaffBearer(), admin = testBearer(UserType.ADMIN);
        var refund = pendingRefundWithRecipient(staff);
        startQr(refund, staff);
        String path = "/api/payments/refund/" + refund.getId();
        var version = refunds.findById(refund.getId()).orElseThrow().getVersion();
        mvc.perform(get(path + "/manual-details").header("Authorization", admin))
                .andExpect(jsonPath("$.payoutHandledByAnotherOperator").value(true))
                .andExpect(jsonPath("$.refundQrCodeUrl").doesNotExist());
        mvc.perform(post("/api/reservation-operations/refunds/" + refund.getId() + "/begin").header("Authorization", admin)
                .contentType("application/json").content(mapper.writeValueAsBytes(Map.of("version", version))))
                .andExpect(status().isConflict());
        mvc.perform(patch(path + "/manual-fallback/return-to-qr").header("Authorization", staff).header("Idempotency-Key", UUID.randomUUID())
                .contentType("application/json").content(mapper.writeValueAsBytes(Map.of("refundVersion", version, "transferState", "SENT_OR_UNKNOWN"))))
                .andExpect(status().isOk());
        version = refunds.findById(refund.getId()).orElseThrow().getVersion();
        var verification = mapper.writeValueAsBytes(Map.of("refundVersion", version, "transferState", "VERIFIED_UNPAID", "evidence", "Đã đối chiếu sao kê"));
        mvc.perform(patch(path + "/manual-fallback/return-to-qr").header("Authorization", staff).header("Idempotency-Key", UUID.randomUUID())
                .contentType("application/json").content(verification)).andExpect(status().isForbidden());
        mvc.perform(patch(path + "/manual-fallback/return-to-qr").header("Authorization", admin).header("Idempotency-Key", UUID.randomUUID())
                .contentType("application/json").content(verification)).andExpect(status().isOk());
        mvc.perform(get(path + "/manual-details").header("Authorization", admin))
                .andExpect(jsonPath("$.payoutStartRequired").value(true))
                .andExpect(jsonPath("$.payoutReconciliationRequired").value(false));
    }

    @Test
    void uncertainTransferStaysLockedAcrossReopenUntilBankSettlesIt() throws Exception {
        String admin = testBearer(UserType.ADMIN);
        var refund = pendingRefundWithRecipient(admin);
        String path = "/api/payments/refund/" + refund.getId();
        long before = journal.count();
        for (String state : java.util.List.of("SENT_OR_UNKNOWN", "NOT_SENT")) {
            mvc.perform(patch(path + "/manual-fallback/open").header("Authorization", admin)
                    .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json")
                    .content(mapper.writeValueAsBytes(Map.of("reason", "Đối chiếu ngân hàng")))).andExpect(status().isOk());
            long version = refunds.findById(refund.getId()).orElseThrow().getVersion();
            mvc.perform(patch(path + "/manual-fallback/return-to-qr").header("Authorization", admin)
                    .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json")
                    .content(mapper.writeValueAsBytes(Map.of("refundVersion", version, "transferState", state)))).andExpect(status().isOk());
            mvc.perform(get(path + "/manual-details").header("Authorization", admin))
                    .andExpect(jsonPath("$.payoutReconciliationRequired").value(true))
                    .andExpect(jsonPath("$.refundQrCodeUrl").doesNotExist()).andExpect(jsonPath("$.payoutStartRequired").value(false));
            assertTrue(refunds.findById(refund.getId()).orElseThrow().isRecipientLocked());
        }
        byte[] payload = mapper.writeValueAsBytes(debitFor(refund));
        signed(payload, timestamp()).andExpect(status().isOk());
        signed(payload, timestamp()).andExpect(status().isOk());
        assertEquals(before + 1, journal.count());
        assertEquals(RefundStatus.SUCCEEDED, refunds.findById(refund.getId()).orElseThrow().getStatus());
    }

    @Test
    void manualConfirmationRacingTheWebhookSettlesAndPostsExactlyOnce() throws Exception {
        String admin = testBearer(UserType.ADMIN);
        var refund = pendingRefundWithRecipient(admin);
        String path = "/api/payments/refund/" + refund.getId();
        String reason = "Đã kiểm tra chứng từ tại quầy";
        mvc.perform(patch(path + "/manual-fallback/open").header("Authorization", admin).header("Idempotency-Key", UUID.randomUUID())
                .contentType("application/json").content(mapper.writeValueAsBytes(Map.of("reason", reason)))).andExpect(status().isOk());
        mvc.perform(multipart("/files/upload").file(receipt()).param("folder", "REFUND_PROOFS")
                .param("refundId", refund.getId()).header("Authorization", admin)).andExpect(status().isOk());
        var info = mapper.readTree(mvc.perform(get(path + "/manual-details").header("Authorization", admin))
                .andReturn().getResponse().getContentAsByteArray());
        byte[] confirm = mapper.writeValueAsBytes(Map.of("refundVersion", info.required("refundVersion").asLong(),
                "recipientId", info.required("recipientId").asText(), "recipientVersion", info.required("recipientVersion").asLong(),
                "proofAssetId", info.required("proofAssetId").asLong(), "fallbackReason", reason,
                "transferredAt", LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh")).minusMinutes(1).toString()));
        var event = debitFor(refund);
        byte[] debit = mapper.writeValueAsBytes(event);
        long entries = journal.count();
        int confirmation = raceWithDebit(debit, () -> mvc.perform(patch(path + "/manual-complete").header("Authorization", admin)
                .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json").content(confirm))
                .andReturn().getResponse().getStatus());
        assertTrue(confirmation == 200 || confirmation == 409);
        signed(debit, timestamp()).andExpect(status().isOk());
        mvc.perform(get(path + "/manual-details").header("Authorization", admin))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.completionMethod").value(confirmation == 200 ? "MANUAL_FALLBACK" : "SEPAY_WEBHOOK"))
                .andExpect(jsonPath("$.bankReferenceCode").value(event.get("referenceCode")))
                .andExpect(jsonPath("$.proofAssetId").value(info.required("proofAssetId").asInt()))
                .andExpect(jsonPath("$.refundQrCodeUrl").doesNotExist());
        assertEquals(entries + 1, journal.count());
        assertTrue(journal.existsByRefundId(refund.getId()));
    }

    private int raceWithDebit(byte[] debit, Callable<Integer> deskAction) throws Exception {
        var start = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var desk = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return deskAction.call();
            });
            var bank = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return signed(debit, timestamp()).andReturn().getResponse().getStatus();
            });
            assertEquals(200, bank.get(15, TimeUnit.SECONDS));
            return desk.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"tEA", "EtA", "tCA", "CtA", "maM", "amM", "uaM", "auM", "mpM", "pmM",
            "miM", "imM", "mIM", "upM", "uiM", "DMM", "dMM", "DmM", "mDM", "mrM", "rDM"})
    void preserveEveryKnownFactBeforePosting(String sequence) throws Exception {
        String actor = testStaffBearer();
        var a = pendingRefundWithRecipient(actor);
        var b = pendingRefundWithRecipient(actor);
        startQr(a, actor);
        startQr(b, actor);
        var base = debitFor(a);
        boolean mixed = sequence.endsWith("M");
        boolean contradiction = sequence.matches(".*[ECapiI].*");
        base.put("content", a.getRefundCode() + " TK1" + (mixed ? " / " + b.getRefundCode() + " TK2" : ""));
        long before = journal.count();
        for (char step : (sequence + sequence.charAt(sequence.length() - 1)).toCharArray()) {
            var body = new LinkedHashMap<>(base);
            if ("tmECapid".indexOf(step) >= 0) body.remove("transactionDate");
            if ("Ea".indexOf(step) >= 0) body.put("transferAmount", 45_000);
            if ("Cp".indexOf(step) >= 0) body.put("referenceCode", "ALT-" + base.get("id"));
            if ("iI".indexOf(step) >= 0) body.put("transferType", "in");
            if ("Dd".indexOf(step) >= 0) body.remove("transferType");
            if (step == 'r') body.remove("id");
            if (step == 'u') body.remove("transferAmount");
            signed(mapper.writeValueAsBytes(body), timestamp()).andExpect(status().isOk());
        }
        assertEquals(before + (contradiction ? 0 : 1), journal.count(), sequence);
        assertTrue(events.hasDisputedRefund(a.getRefundCode()));
        assertEquals(mixed, events.hasDisputedRefund(b.getRefundCode()));
        assertNoRefundQr(a, actor);
        if (mixed) assertNoRefundQr(b, actor);
        for (var refund : List.of(a, b))
            assertEquals(RefundStatus.REQUESTED, refunds.findById(refund.getId()).orElseThrow().getStatus());
    }

    private PaymentRefund pendingRefundWithRecipient(String staff) throws Exception {
        var refund = refunds.saveAndFlush(PaymentRefund.builder()
                .channel(RefundChannel.MANUAL_BANK_TRANSFER).provider(PaymentProvider.SEPAY)
                .status(RefundStatus.AWAITING_CUSTOMER_INFO).sourceType(RefundSourceType.UNMATCHED_TRANSFER)
                .requestId("QA" + IDS.incrementAndGet()).amount(35_000L).requestedAmount(35_000L).build());
        mvc.perform(put("/api/payments/refunds/" + refund.getId() + "/recipient")
                        .header("Authorization", staff).header("Idempotency-Key", UUID.randomUUID())
                        .contentType("application/json").content(mapper.writeValueAsBytes(Map.of(
                                "bankCode", "VCB", "bankName", "Vietcombank",
                                "accountNumber", "000000012345", "accountHolderName", "KHACH THU"))))
                .andExpect(status().isOk());
        return refund;
    }

    private Map<String, Object> debitFor(PaymentRefund refund) {
        var debit = transfer(ACCOUNT);
        debit.put("transferType", "out");
        debit.put("transferAmount", 35_000);
        debit.put("content", "HOAN " + refund.getRefundCode());
        debit.put("code", null);
        return debit;
    }

    private MockMultipartFile receipt() throws Exception {
        var receiptBytes = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(8, 8,
                java.awt.image.BufferedImage.TYPE_INT_RGB), "png", receiptBytes);
        return new MockMultipartFile("file", "bien-lai-thu.png", "image/png", receiptBytes.toByteArray());
    }

    private String testStaffBearer() {
        return testBearer(UserType.STAFF);
    }

    private String testBearer(UserType role) {
        String suffix = Long.toString(IDS.incrementAndGet());
        User user = users.save(User.builder().username("refund-" + suffix).fullName("Nhân viên thử")
                .password("test-only").email("refund-" + suffix + "@example.test").phone("090" + suffix)
                .emailVerified(true).type(role).status(UserStatus.ACTIVE).build());
        String token = jwt.generateAccessToken(user.getUsername(), List.of("ROLE_" + role.name()), user.getSecurityVersion());
        var expiry = jwt.extractExpiration(token, TokenType.ACCESS_TOKEN);
        sessions.save(UserToken.builder().userId(user.getId()).accessToken(jwt.extractJti(token, TokenType.ACCESS_TOKEN))
                .accessTokenExpiresAt(expiry).refreshToken("qa-" + suffix).refreshTokenExpiresAt(expiry)
                .createdAt(LocalDateTime.now()).build());
        return "Bearer " + token;
    }

    private Map<String, Object> transfer(String account) {
        long id = IDS.incrementAndGet();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("gateway", "NCB");
        body.put("transactionDate", LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh"))
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        body.put("accountNumber", account);
        body.put("code", "LPTEST" + id);
        body.put("content", "LPTEST" + id);
        body.put("transferType", "in");
        body.put("transferAmount", 10_000);
        body.put("accumulated", 10_000);
        body.put("referenceCode", "LOCAL-ROUTE-TEST-" + id);
        return body;
    }

    private ResultActions signed(byte[] body, String timestamp) throws Exception {
        return mvc.perform(post(ROUTE).contentType("application/json").content(body)
                .header("X-SePay-Timestamp", timestamp)
                .header("X-SePay-Signature", sign(body, timestamp)));
    }

    private String timestamp() {
        return Long.toString(Instant.now().getEpochSecond());
    }

    private String sign(byte[] body, String timestamp) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((timestamp + ".").getBytes(StandardCharsets.US_ASCII));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }

    private Counts counts() {
        return new Counts(events.count(), payments.count(), refunds.count(), reservations.count());
    }

    private record Counts(long events, long payments, long refunds, long reservations) {}
}
