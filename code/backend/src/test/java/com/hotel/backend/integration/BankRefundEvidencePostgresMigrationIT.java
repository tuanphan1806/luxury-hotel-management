package com.hotel.backend.integration;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.hotel.backend.service.PaymentRefundService;
import com.hotel.backend.service.SePayService;
import com.hotel.backend.service.RefundDataCipher;
import com.hotel.backend.repository.PaymentProviderEventRepository;
import com.hotel.backend.repository.PaymentRefundRepository;
import com.hotel.backend.repository.UserRepository;
import com.hotel.backend.entity.User;
import com.hotel.backend.constant.UserStatus;
import com.hotel.backend.constant.UserType;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.Advised;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

@org.junit.jupiter.api.TestMethodOrder(org.junit.jupiter.api.MethodOrderer.OrderAnnotation.class)
@ActiveProfiles("test")
@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate",
        "app.scheduling.enabled=false"})
class BankRefundEvidencePostgresMigrationIT implements RefundDebitQueryContract {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
    }

    @Autowired PaymentProviderEventRepository events;
    @Autowired PaymentRefundRepository refundRows;
    @Autowired PaymentRefundService refunds;
    @Autowired SePayService sePay;
    @Autowired RefundDataCipher cipher;
    @Autowired UserRepository users;
    @Autowired JdbcTemplate db;
    @Autowired PlatformTransactionManager transactions;

    private record Connection(int pid, long tx) {}
    private Connection connection() {
        return db.queryForObject("select pg_backend_pid(), txid_current()",
                (r, n) -> new Connection(r.getInt(1), r.getLong(2)));
    }

    private enum Order { BEFORE_HOLD, BETWEEN_READS, ROLLBACK }

    @Test
    @Transactional
    void preparedRecoveryPollSurvivesAddingAnUnmappedColumn() {
        // One connection keeps the server-side plan alive. The test transaction
        // rolls back both the simulated migration and the receipt.
        Instant now = Instant.parse("2000-01-01T00:00:00Z");
        Instant cutoff = now.minusSeconds(30);
        for (int i = 0; i < 6; i++) {
            assertTrue(events.lockNextInterrupted(cutoff, now).isEmpty());
        }
        assertEquals(Boolean.TRUE, db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM pg_prepared_statements
                  WHERE statement ILIKE '%FROM payment_provider_events%'
                    AND statement ILIKE '%FOR UPDATE SKIP LOCKED%'
                    AND statement NOT ILIKE '%pg_prepared_statements%')
                """, Boolean.class));

        db.execute("ALTER TABLE payment_provider_events ADD COLUMN future_receipt_field text");
        db.execute("""
                INSERT INTO payment_provider_events(id, provider, provider_event_id, dedup_key, status,
                        payload_hash, received_at_utc, processing_attempts, verified_receipt_hash,
                        supplement_amount, supplement_direction, future_receipt_field)
                VALUES ('planned', 'SEPAY', 'planned', 'planned', 'PROCESSING', repeat('1', 64),
                        '1999-12-31 23:59:00+00', 2, repeat('2', 64), 35000, 'out', 'future')
                """);
        var event = events.lockNextInterrupted(cutoff, now).orElseThrow();
        assertEquals("planned", event.getId());
        assertEquals(2, event.getProcessingAttempts());
        assertEquals("2".repeat(64), event.getVerifiedReceiptHash());
        assertEquals(35000L, event.getSupplement().getAmount());
        assertEquals("out", event.getSupplement().getDirection());
    }

    @Test
    void standaloneBankRefundReadsCommittedVersionOnlyAfterWaitingForTheWriter() throws Exception {
        String id = "qa-bank-lock";
        db.update("""
                insert into payment_provider_events(id,provider,provider_event_id,dedup_key,status,payload_hash,
                        transfer_type,amount) values(?, 'SEPAY', ?, ?, 'IGNORED', repeat('0',64), 'in', 35000)
                """, id, id, id);
        db.update("""
                insert into payment_refunds(id,provider_event_id,provider,channel,status,request_id,
                        refund_code,requested_amount,amount)
                values(?,?,'SEPAY','MANUAL_BANK_TRANSFER','AWAITING_CUSTOMER_INFO',?,'RF0000000000009941',35000,35000)
                """, id, id, id);
        var tx = new TransactionTemplate(transactions);
        var pool = Executors.newSingleThreadExecutor();
        var readerPid = new CompletableFuture<Integer>();
        var result = new CompletableFuture<Long>();
        try {
            var committed = tx.execute(status -> {
                var writer = connection();
                var version = db.queryForObject(
                        "update payment_refunds set version=version+1 where id=? returning version", Long.class, id);
                pool.submit(() -> {
                    try {
                        result.complete(tx.execute(reader -> {
                            readerPid.complete(connection().pid());
                            refunds.holdRecipientCorrectionForMismatchedDebit(id);
                            return refundRows.findById(id).orElseThrow().getVersion();
                        }));
                    } catch (Throwable failure) {
                        result.completeExceptionally(failure);
                    }
                });
                int pid = readerPid.orTimeout(10, TimeUnit.SECONDS).join();
                assertNotEquals(writer.pid(), pid);
                long stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!Boolean.TRUE.equals(db.queryForObject("select ? = any(pg_blocking_pids(?))",
                        Boolean.class, writer.pid(), pid))) {
                    assertFalse(result.isDone(), "The second transaction did not wait for the refund");
                    assertTrue(System.nanoTime() < stop, "No database lock wait was observed");
                    java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                }
                System.out.println("Bank refund lock wait confirmed writer=" + writer.pid() + " reader=" + pid);
                return version;
            });
            assertEquals(committed, result.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void originalMemoCannotCreateAGapBetweenTheTwoDebitChecks() throws Exception {
        var operator = users.save(User.builder().username("qa-owner").fullName("QA")
                .email("owner@example.invalid").status(UserStatus.ACTIVE).type(UserType.STAFF).build());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(operator, null, operator.getAuthorities()));
        try {
            int sample = 0;
            for (int round = 0; round < 3; round++) {
                for (var order : Order.values()) interleave(operator, ++sample, order);
            }
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void interleave(User operator, int n, Order order) throws Exception {
        String id = "w08-" + n;
        String code = "RF%016d".formatted(n);
        long amount = 125000L + n;
        long event = 99770L + n;
        db.update("""
                insert into payment_provider_events(id,provider,provider_event_id,dedup_key,status,payload_hash,
                        transfer_type,amount) values(?, 'SEPAY', ?, ?, 'IGNORED', repeat('0',64), 'in', ?)
                """, id, id, id, amount);
        db.update("""
                insert into payment_refunds(id,provider_event_id,provider,channel,status,request_id,
                        refund_code,requested_amount,amount,payout_started_by,bank_payout_user_id,payout_started_at)
                values(?,?,'SEPAY','MANUAL_BANK_TRANSFER','PROCESSING',?,?,?,?,?,?,now()-interval '2 hours')
                """, id, id, id, code, amount, amount, operator.getUsername(), operator.getId());
        db.update("""
                insert into refund_recipients(id,payment_refund_id,method,bank_code,bank_name,account_number_ciphertext,
                        account_number_last4,account_holder_ciphertext,encryption_key_version,status,provided_by,provided_at)
                values(?,?,'BANK_ACCOUNT','TPB','TPBank',?,'0142',?,'v1','SUBMITTED','QA',now())
                """, id, id, cipher.encrypt("0000000142"), cipher.encrypt("QA HOTEL"));
        db.update("update payment_refunds set recipient_id=? where id=?", id, id);
        var original = refunds.getManualDetails(id);
        assertNotNull(original.getRefundQrCodeUrl(), "valid control before the debit");
        byte[] body = """
                {"id":%d,"gateway":"NCB","transactionDate":"2026-07-18 10:30:00","accountNumber":"012345678901",
                 "content":"HOAN %s TK41","transferType":"out","transferAmount":%d,"referenceCode":"OUT-%d"}
                """.formatted(event, code, amount, event).getBytes(StandardCharsets.UTF_8);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        String out = id + "-out";
        db.update("""
                insert into payment_provider_events(id,provider,provider_event_id,provider_txn_id,dedup_key,status,
                    payload_hash,received_at_utc,provider_occurred_at_utc,merchant_account_id,transfer_type,amount,
                    message,next_retry_at_utc,processing_attempts)
                values(?,'SEPAY',?,?,?,'FAILED_RETRYABLE',?,now(),timestamptz '2026-07-18 10:30:00+07',?,'out',?,
                    'Đã nhận sự kiện từ sepay_webhook',now()+interval '1 hour',2)
                """, out, String.valueOf(event), String.valueOf(event), out, digest, sePay.configuredMerchantAccountId(), amount);
        assertNull(refunds.getManualDetails(id).getRefundQrCodeUrl());
        var log = new CopyOnWriteArrayList<String>();
        var written = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var reads = new AtomicInteger();
        var reader = Thread.currentThread();
        var worker = Executors.newSingleThreadExecutor();
        var tx = new TransactionTemplate(transactions);
        var writer = worker.submit(() -> {
            var connection = tx.execute(status -> {
                var c = connection();
                log.add("writer=" + c);
                sePay.handleWebhook(body);
                events.flush();
                assertEquals(code, storedCode(out));
                log.add("uncommitted");
                written.countDown();
                await(finish);
                if (order == Order.ROLLBACK) status.setRollbackOnly();
                return c;
            });
            log.add(order == Order.ROLLBACK ? "rolled back" : "committed");
            return connection;
        });
        // Wrap the actual repository calls without replacing any result. The writer
        // is still uncommitted when the reader starts its own transaction.
        MethodInterceptor observe = invocation -> {
            if (Thread.currentThread() != reader) return invocation.proceed();
            String method = invocation.getMethod().getName();
            boolean hold = method.equals("legacyPayoutHold");
            if (!hold && !method.equals("hasOutgoingRefundEvidence")) return invocation.proceed();
            assertEquals(hold ? 0 : 1, reads.getAndIncrement());
            var current = connection();
            if (hold) log.add("reader=" + current);
            Object result = null;
            if (!hold || order != Order.BEFORE_HOLD) {
                result = invocation.proceed();
                log.add(method + "=" + result);
            }
            if (hold) {
                finish.countDown();
                var other = writer.get(15, TimeUnit.SECONDS);
                assertNotEquals(current.pid(), other.pid());
                assertNotEquals(current.tx(), other.tx());
                if (order == Order.BEFORE_HOLD) {
                    result = invocation.proceed();
                    log.add(method + "=" + result);
                }
            }
            assertEquals(hold ? order != Order.BEFORE_HOLD : order != Order.ROLLBACK, result);
            return result;
        };
        var proxy = (Advised) events;
        try {
            await(written);
            proxy.addAdvice(0, observe);
            var during = tx.execute(status -> {
                assertNull(storedCode(out));
                return refunds.getManualDetails(id);
            });
            assertEquals(2, reads.get());
            assertNotNull(during);
            assertNull(during.getRefundQrCodeUrl());
            assertTrue(during.isPayoutReconciliationRequired());
            assertEquals(original.getPayoutStartedAt(), during.getPayoutStartedAt());
        } finally {
            finish.countDown();
            proxy.removeAdvice(observe);
            worker.shutdown();
            writer.get(15, TimeUnit.SECONDS);
        }
        assertEquals(order == Order.ROLLBACK ? null : code, storedCode(out));
        var after = refunds.getManualDetails(id);
        assertNull(after.getRefundQrCodeUrl());
        assertTrue(after.isPayoutReconciliationRequired());
        assertEquals(original.getPayoutStartedAt(), after.getPayoutStartedAt());
        assertEquals(original.getRefundVersion(), after.getRefundVersion());
        assertEquals(1, db.queryForObject("select count(*) from payment_refunds where id=? and status='PROCESSING' and amount=?",
                Integer.class, id, amount));
        assertEquals(1, db.queryForObject("select count(*) from payment_provider_events where provider_event_id=? and status='FAILED_RETRYABLE'",
                Integer.class, String.valueOf(event)));
        System.out.println("W08 " + n + " " + order + " " + log + " qr=false originalStart=true");
    }

    private String storedCode(String id) {
        return db.queryForObject("select payment_code from payment_provider_events where id=?", String.class, id);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(15, TimeUnit.SECONDS));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }
}
