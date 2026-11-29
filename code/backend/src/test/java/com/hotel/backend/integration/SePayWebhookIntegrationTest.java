package com.hotel.backend.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.RefundChannel;
import com.hotel.backend.constant.RefundSourceType;
import com.hotel.backend.constant.RefundStatus;
import com.hotel.backend.constant.TokenType;
import com.hotel.backend.constant.UserStatus;
import com.hotel.backend.constant.UserType;
import com.hotel.backend.entity.PaymentRefund;
import com.hotel.backend.entity.User;
import com.hotel.backend.entity.UserToken;
import com.hotel.backend.repository.FinancialJournalEntryRepository;
import com.hotel.backend.repository.UserRepository;
import com.hotel.backend.repository.UserTokenRepository;
import com.hotel.backend.service.JwtService;
import com.hotel.backend.constant.PaymentProviderEventStatus;
import com.hotel.backend.dto.response.SePayApiTransaction;
import com.hotel.backend.repository.PaymentProviderEventRepository;
import com.hotel.backend.repository.PaymentRefundRepository;
import com.hotel.backend.repository.PaymentTransactionRepository;
import com.hotel.backend.repository.ReservationRepository;
import com.hotel.backend.service.SePayService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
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
        mvc.perform(patch(path + "/manual-complete").header("Authorization", staff).header("Idempotency-Key", UUID.randomUUID())
                        .contentType("application/json").content(mapper.writeValueAsBytes(body))).andExpect(status().isBadRequest());
        var upload = mvc.perform(multipart("/files/upload").file(receipt()).param("folder", "REFUND_PROOFS")
                        .param("refundId", refund.getId()).header("Authorization", staff)).andExpect(status().isOk()).andReturn();
        body.put("proofAssetId", mapper.readTree(upload.getResponse().getContentAsByteArray()).get("assetId").asLong());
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
        assertEquals(manual.getProofAsset().getId(), linked.getProofAsset().getId());
        assertEquals(journalBefore + 1, journal.count());
        assertTrue(journal.existsByRefundId(refund.getId()));

        var separateDebit = debitFor(refund);
        signed(mapper.writeValueAsBytes(separateDebit), timestamp()).andExpect(status().isOk());
        assertEquals(PaymentProviderEventStatus.REVIEW_REQUIRED, events.findByProviderAndProviderEventId(
                PaymentProvider.SEPAY, separateDebit.get("id").toString()).orElseThrow().getStatus());
        assertEquals(bankEvent.getId(), refunds.findById(refund.getId()).orElseThrow().getCompletionProviderEvent().getId());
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
