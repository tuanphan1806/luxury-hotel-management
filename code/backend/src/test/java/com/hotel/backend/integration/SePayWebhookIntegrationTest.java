package com.hotel.backend.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.RefundChannel;
import com.hotel.backend.constant.RefundSourceType;
import com.hotel.backend.constant.RefundStatus;
import com.hotel.backend.constant.ReservationStatus;
import com.hotel.backend.constant.TokenType;
import com.hotel.backend.constant.UserStatus;
import com.hotel.backend.constant.UserType;
import com.hotel.backend.entity.PaymentRefund;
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
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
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
class SePayWebhookIntegrationTest {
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
    @Autowired UserRepository users;
    @Autowired UserTokenRepository sessions;
    @Autowired JwtService jwt;
    @Autowired FinancialJournalEntryRepository journal;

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

    @Test
    void replayOfStoredLegacyDebitFinishesOnlyItsPendingRefund() throws Exception {
        var refund = pendingRefundWithRecipient(testStaffBearer());
        var debit = debitFor(refund);
        var posted = events.saveAndFlush(com.hotel.backend.entity.PaymentProviderEvent.builder()
                .provider(PaymentProvider.SEPAY).providerEventId(debit.get("id").toString())
                .dedupKey("legacy-test-" + debit.get("id")).status(PaymentProviderEventStatus.PROCESSED)
                .payloadHash("1".repeat(64)).transferType("out").amount(35_000L).paymentCode(refund.getRefundCode())
                .providerOccurredAtUtc(Instant.now()).receivedAtUtc(Instant.now()).processingAttempts(1).build());
        var pending = refunds.findById(refund.getId()).orElseThrow();
        pending.setStatus(RefundStatus.PROCESSING);
        pending.setCompletionProviderEvent(posted);
        refunds.saveAndFlush(pending);
        long entries = journal.count();
        byte[] body = mapper.writeValueAsBytes(debit);
        signed(body, timestamp()).andExpect(status().isOk());
        signed(body, timestamp()).andExpect(status().isOk());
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
