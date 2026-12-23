package com.hotel.backend.integration;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.hotel.backend.service.WorkScheduleService;
import com.hotel.backend.service.PaymentProviderEventService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

@org.junit.jupiter.api.TestMethodOrder(org.junit.jupiter.api.MethodOrderer.OrderAnnotation.class)
@ActiveProfiles("test")
@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate",
        "app.scheduling.enabled=false"})
class WorkSchedulePostgresMigrationIT {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
    }

    @Autowired com.hotel.backend.repository.PaymentProviderEventRepository providerEvents;
    @Autowired JdbcTemplate db;

    @Test
    void incompleteDebitBlocksOnlyAnAlreadyOpenedBankPayout() {
        db.execute("""
                INSERT INTO payment_provider_events(id, provider, provider_event_id, dedup_key, status,
                        payload_hash, received_at_utc,transfer_type,amount,last_error)
                VALUES('old-out','SEPAY','old-out','old-out','REVIEW_REQUIRED',repeat('1',64),now()-interval '1 hour',
                        'out',35000,'SEPAY_LEGACY_DEBIT_NEEDS_ORIGINAL')
                """);
        var original = com.hotel.backend.entity.PaymentRefund.builder().amount(35000L)
                .channel(com.hotel.backend.constant.RefundChannel.MANUAL_BANK_TRANSFER)
                .payoutStartedAt(java.time.Instant.now().minusSeconds(7200)).build();
        assertTrue(providerEvents.legacyPayoutHold(original));
        original.setPayoutStartedAt(java.time.Instant.now());
        assertFalse(providerEvents.legacyPayoutHold(original));
        original.setPayoutStartedAt(null);
        original.setManualFallbackOpenedAtUtc(java.time.Instant.now().minusSeconds(7200));
        assertTrue(providerEvents.legacyPayoutHold(original));
        original.setChannel(com.hotel.backend.constant.RefundChannel.CASH_AT_COUNTER);
        assertFalse(providerEvents.legacyPayoutHold(original));
    }
    @Autowired WorkScheduleService schedules;
    @Autowired PaymentProviderEventService events;
    @Autowired PlatformTransactionManager transactions;

    @Test
    void liveRowLockWinsOverDeadlineAndOtherEventsCanProceed() {
        db.execute("""
                INSERT INTO payment_provider_events(id, provider, provider_event_id, dedup_key, status,
                        payload_hash, last_attempt_at_utc, processing_attempts)
                SELECT 'lock-'||i, 'SEPAY', 'lock-'||i, 'lock-'||i, 'PROCESSING', repeat('0',64),
                       now() - (4-i)*interval '1 minute', 1 FROM generate_series(1,2) i
                """);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            db.queryForObject("SELECT id FROM payment_provider_events WHERE id='lock-1' FOR UPDATE",String.class);
            assertEquals("lock-2", events.claimInterrupted().orElseThrow().getId());
            assertTrue(events.claimInterrupted().isEmpty());
        });
        assertEquals("lock-1", events.claimInterrupted().orElseThrow().getId());
        assertTrue(events.claimInterrupted().isEmpty());
    }

    private int count(String sql) {
        return db.queryForObject("SELECT count(*) FROM " + sql, Integer.class);
    }


    @Autowired com.hotel.backend.service.MoneyReportService money;
    @Autowired com.hotel.backend.service.ReservationAuditService audit;

    @Test
    @org.springframework.transaction.annotation.Transactional
    void historicalCountsAndOverlappingShiftWindowsAreIndependent() {
        // Reporting-only fixtures. One automatic zero, one evidenced physical zero.
        db.execute("""
                INSERT INTO users(id,username,email,email_verified,full_name,type,status)
                SELECT i,'report'||i,'report'||i||'@example.invalid',true,'Report QA',
                       CASE WHEN i=90603 THEN 'ADMIN' ELSE 'STAFF' END,'ACTIVE'
                FROM generate_series(90601,90603) i;
                INSERT INTO cashier_shifts(id,shift_code,business_date,status,opened_by,opened_by_name,
                    opened_by_role,opened_at_utc,closed_at_utc,opening_cash_amount,expected_cash_amount,
                    counted_cash_amount,variance_amount)
                VALUES (90601,'QA90601','2026-06-01','CLOSED',90601,'Night','STAFF',
                        '2026-06-01 22:00+07','2026-06-02 06:00+07',0,0,0,0),
                       (90602,'QA90602','2026-06-01','CLOSED',90602,'Short','STAFF',
                        '2026-06-01 23:00+07','2026-06-02 00:00+07',0,0,0,0);
                INSERT INTO customer_profiles(id,full_name,source,created_at)
                VALUES (90601,'Report QA','WALK_IN','2026-06-01 09:00');
                INSERT INTO reservations(id,created_at,check_in,check_out,discount_amount,
                    late_checkout_fee,reservation_code,status,tax_amount,total_amount,
                    required_initial_payment,customer_profile_id,cancellation_fee,refundable_amount,
                    early_checkout_adjustment,checkout_additional_fee,guest_count,pricing_version)
                VALUES (90601,'2026-06-01 09:00','2026-06-02 20:00','2026-06-03 08:00',0,0,
                        'RES-CA90601','DRAFT',0,2400000,600000,90601,0,0,0,0,1,'MOTEL_PACKAGE_V2');
                INSERT INTO payment_transactions(id,amount,expected_amount,received_amount,accepted_amount,
                    refund_required_amount,currency,provider,status,txn_ref,reservation_id,purpose,paid_at_utc,created_at)
                SELECT 'PAY-CA-'||n,600000,600000,600000,600000,0,'VND','SEPAY','SUCCESS',
                       'TXN-CA-'||n,90601,'DEPOSIT',paid::timestamptz,'2026-06-01 09:00'
                FROM (VALUES (1,'2026-06-01 22:00+07'), (2,'2026-06-01 23:30+07'),
                             (3,'2026-06-02 00:00+07'), (4,'2026-06-02 06:00+07')) v(n,paid);
                INSERT INTO payment_refunds(id,payment_transaction_id,source_type,source_key,
                    provider,channel,status,amount,requested_amount,request_id,refund_code,completed_at_utc,created_at)
                VALUES ('REF-CA-1','PAY-CA-1','LEGACY','CA-1','SEPAY','MANUAL_BANK_TRANSFER',
                        'SUCCEEDED',100000,100000,'REQ-CA-1','RF-CA-1','2026-06-01 23:35+07','2026-06-01 22:30'),
                       ('REF-CA-2','PAY-CA-2','LEGACY','CA-2','SEPAY','MANUAL_BANK_TRANSFER',
                        'SUCCEEDED',550000,550000,'REQ-CA-2','RF-CA-2','2026-06-01 23:40+07','2026-06-01 23:31')
                """);
        var admin = users.findById(90603L).orElseThrow();
        var action = com.hotel.backend.constant.ReservationAuditAction.CASHIER_SHIFT_CLOSED;
        audit.recordTargetForUser(admin, "CASHIER_SHIFT", "90601", action, "Automatic",
                java.util.Map.of("trackingMode", "AUTOMATIC", "cashNetAmount", 0));
        audit.recordTargetForUser(admin, "CASHIER_SHIFT", "90602", action, "Counted",
                java.util.Map.of("expectedCashAmount", 0, "countedCashAmount", 0, "varianceAmount", 0));
        // Other migration fixtures can fill the first page with lower shift IDs.
        var list = drawers.list(org.springframework.data.domain.PageRequest.of(0, 50,
                org.springframework.data.domain.Sort.by("id").descending()), admin);
        for (long id : new long[]{90601, 90602}) {
            var detail = drawers.get(id, admin);
            var listed = list.stream().filter(row -> row.id() == id).findFirst().orElseThrow();
            assertEquals(detail.countedCashAmount(), listed.countedCashAmount());
            assertEquals(detail.varianceAmount(), listed.varianceAmount());
            assertEquals(0, detail.netAmount().compareTo(listed.netAmount()));
            assertEquals(0, detail.expectedCashAmount().signum());
            assertEquals(0, detail.movementCount());
            assertEquals(650000L, detail.transferRefundAmount().longValueExact());
            if (id == 90601) {
                assertNull(detail.countedCashAmount());
                assertNull(detail.varianceAmount());
                assertEquals(1150000L, detail.netAmount().longValueExact());
            } else {
                assertEquals(0, detail.countedCashAmount().signum());
                assertEquals(0, detail.varianceAmount().signum());
                assertEquals(-50000L, detail.netAmount().longValueExact());
            }
        }
        var date = java.time.LocalDate.of(2026, 6, 1);
        var report = money.report(date, date.plusDays(1), "day");
        assertEquals(550000L, report.periods().get(0).amounts().netRevenue().longValueExact());
        assertEquals(1200000L, report.periods().get(1).amounts().netRevenue().longValueExact());
        assertEquals(4, report.totals().paymentCount());
        assertEquals(2, report.totals().refundCount());
        assertEquals(1750000L, report.totals().netRevenue().longValueExact());
        assertEquals(2, count("cashier_shifts WHERE id IN (90601,90602) AND counted_cash_amount = 0 AND variance_amount = 0"));
    }

    @Test
    @org.junit.jupiter.api.Order(Integer.MAX_VALUE)
    void aRefundOnlyShiftClosesOnceWithSignedNetAndNoFictitiousCount() {
        db.execute("""
                INSERT INTO users(id,username,email,email_verified,full_name,type,status)
                    VALUES(90401,'net90401','net90401@example.invalid',true,'QA net','STAFF','ACTIVE');
                INSERT INTO work_shift_templates(id,code,name,start_time,end_time)
                    VALUES(90401,'QA_NET','QA','22:00','06:00');
                INSERT INTO work_schedule_assignments(id,employee_id,employee_name_snapshot,shift_template_id,
                    shift_code_snapshot,shift_name_snapshot,shift_color_snapshot,check_in_early_minutes_snapshot,
                    late_tolerance_minutes_snapshot,work_date,scheduled_start_utc,scheduled_end_utc,created_by)
                    VALUES(90401,90401,'QA net',90401,'QA_NET','QA','#0F2A43',30,15,current_date-5,
                        now()-interval '5 days',now()-interval '4 days',90401);
                INSERT INTO work_shift_sessions(id,assignment_id,employee_id,status,actual_check_in_utc,check_in_by)
                    VALUES(90401,90401,90401,'ACTIVE',now()-interval '5 days',90401);
                INSERT INTO cashier_shifts(id,shift_code,business_date,status,opened_by,opened_by_name,opened_by_role,
                    opened_at_utc,opening_cash_amount,work_shift_session_id)
                    VALUES(90401,'QA90401',current_date-5,'OPEN',90401,'QA net','STAFF',now()-interval '5 days',0,90401);
                INSERT INTO cash_movements(cashier_shift_id,movement_type,direction,amount,source_type,source_id,
                    created_by,created_by_name,created_by_role,occurred_at_utc)
                    VALUES(90401,'CASH_REFUND','OUT',37000,'PAYMENT_REFUND','qa-net-90401',
                        90401,'QA net','STAFF',now()-interval '4 days 1 hour');
                """);
        // Exercise the checks while the drawer is still open. A closed
        // drawer has a separate immutability trigger that would mask them.
        String close = "UPDATE cashier_shifts SET status='CLOSED', closed_at_utc=now(), ";
        var negativeCount = assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                db.update(close + "expected_cash_amount=0,counted_cash_amount=-37000 WHERE id=90401"));
        assertTrue(negativeCount.getMostSpecificCause().getMessage().contains("chk_cashier_shift_counted_cash"));
        var falseCount = assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                db.update(close + "expected_cash_amount=-37000,counted_cash_amount=0,variance_amount=0 WHERE id=90401"));
        assertTrue(falseCount.getMostSpecificCause().getMessage().contains("chk_cashier_shift_expected_cash"));
        assertEquals(1, schedules.autoCloseForgottenAssignments(30));
        assertEquals(0, schedules.autoCloseForgottenAssignments(30));
        assertEquals(1, count("""
                cashier_shifts d JOIN work_shift_sessions s ON s.id=d.work_shift_session_id
                WHERE d.id=90401 AND s.status='AUTO_CLOSED' AND d.status='CLOSED'
                  AND d.expected_cash_amount=-37000 AND d.counted_cash_amount IS NULL AND d.variance_amount IS NULL
                """));
        assertEquals(1, count("cash_movements WHERE cashier_shift_id=90401"));
    }

    @Test
    void oneBrokenDrawerOrAHundredOutstandingCashHandoffsCannotStarveOtherShifts() {
        db.execute("""
                INSERT INTO users(id,username,email,email_verified,full_name,type,status)
                SELECT i,'desk'||i,'qa'||i||'@example.invalid',true,'QA '||i,'STAFF','ACTIVE'
                FROM generate_series(90001,90207) i;
                INSERT INTO work_shift_templates(id,code,name,start_time,end_time)
                VALUES(90999,'QA_NIGHT','QA','22:00','06:00');
                INSERT INTO work_schedule_assignments(id, employee_id,employee_name_snapshot,shift_template_id,
                    shift_code_snapshot,shift_name_snapshot,shift_color_snapshot,check_in_early_minutes_snapshot,
                    late_tolerance_minutes_snapshot,work_date,scheduled_start_utc,scheduled_end_utc,created_by)
                SELECT i,i,'QA '||i,90999,'QA_NIGHT','QA','#0F2A43',30,15,current_date-3,
                    (current_date-3+time '22:00') AT TIME ZONE 'Asia/Ho_Chi_Minh',
                    CASE WHEN i=90206 THEN now()+interval '1 hour'
                         ELSE (current_date-2+time '06:00') AT TIME ZONE 'Asia/Ho_Chi_Minh' END, i
                FROM generate_series(90001,90207) i;
                INSERT INTO work_shift_sessions(id,assignment_id,employee_id,status,actual_check_in_utc,
                    actual_check_out_utc,check_in_by)
                SELECT id,id,id,CASE WHEN id=90207 THEN 'CLOSED' ELSE 'ACTIVE' END,
                    scheduled_start_utc,CASE WHEN id=90207 THEN scheduled_end_utc END,id
                FROM work_schedule_assignments WHERE id BETWEEN 90001 AND 90207;
                INSERT INTO cashier_shifts(id,shift_code,business_date,status,opened_by,opened_by_name,opened_by_role,
                    opened_at_utc,opening_cash_amount,work_shift_session_id,closed_at_utc)
                SELECT id,'QA'||id,current_date-3,CASE WHEN id=90207 THEN 'CLOSED' ELSE 'OPEN' END,id,
                       'QA '||id,'STAFF',actual_check_in_utc,0,id,actual_check_out_utc FROM work_shift_sessions
                WHERE id BETWEEN 90001 AND 90207 AND id<>90101;
                INSERT INTO payment_provider_events(id, provider, provider_event_id, dedup_key, status, payload_hash,amount)
                SELECT 'qa-'||i,'SEPAY','qa-'||i,'qa-'||i,'PROCESSED',repeat('1',64),35000 FROM generate_series(90001,90100) i;
                INSERT INTO payment_refunds(id,refund_code,provider,channel,status,amount,requested_amount,request_id,
                    payout_started_at,payout_started_by,cash_claim_user_id,cash_claim_shift_id,provider_event_id)
                SELECT 'qr-'||i,'RF'||lpad(i::text,16,'0'),'CASH','CASH_AT_COUNTER','REQUESTED',35000,35000,'req-'||i,
                       now(),'desk'||i,i,CASE WHEN i=90001 THEN i END,'qa-'||i FROM generate_series(90001,90100) i;
                CREATE FUNCTION qa_bad_drawer() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN IF NEW.id=90102 THEN RAISE EXCEPTION 'QA drawer unavailable' USING ERRCODE='23514'; END IF;
                    RETURN NEW; END; $$;
                CREATE TRIGGER qa_bad_drawer BEFORE UPDATE ON cashier_shifts FOR EACH ROW EXECUTE FUNCTION qa_bad_drawer()
                """);
        // Only the first has a shift claim. The other 99 legacy user claims
        // plus the missing drawer occupy the first 100 candidates after SQL filtering.
        assertEquals(100, schedules.autoCloseForgottenAssignments(30));
        assertEquals(3, schedules.autoCloseForgottenAssignments(30));
        assertEquals(0, schedules.autoCloseForgottenAssignments(30));
        assertEquals(103,count("""
                work_shift_sessions s JOIN work_schedule_assignments a ON s.assignment_id=a.id
                JOIN cashier_shifts d ON d.work_shift_session_id=s.id
                WHERE s.id BETWEEN 90103 AND 90205 AND s.status='AUTO_CLOSED' AND a.status='FULFILLED'
                  AND s.actual_check_out_utc=a.scheduled_end_utc AND d.status='CLOSED' AND d.expected_cash_amount=0
                """));
        assertEquals(102,count("work_shift_sessions WHERE id BETWEEN 90001 AND 90102 AND status='ACTIVE'"));
        assertEquals(1,count("work_shift_sessions WHERE id=90206 AND status='ACTIVE'"));
        assertEquals(1,count("work_shift_sessions WHERE id=90207 AND status='CLOSED'"));
        // Simulate a completed handoff to the active, not-yet-due drawer. The money is still owed.
        db.execute("""
                DROP TRIGGER qa_bad_drawer ON cashier_shifts;
                UPDATE payment_refunds SET cash_claim_user_id=90206,cash_claim_shift_id=90206,
                    payout_started_by='desk90206' WHERE id='qr-90001'
                """);
        assertEquals(2, schedules.autoCloseForgottenAssignments(30));
        assertEquals(0, schedules.autoCloseForgottenAssignments(30));
        assertEquals(2,count("work_shift_sessions WHERE id IN (90001,90102) AND status='AUTO_CLOSED'"));
        assertEquals(105,count("reservation_audit_logs WHERE action='WORK_SHIFT_AUTO_CHECKED_OUT'"));
        assertEquals(100,count("payment_refunds WHERE id LIKE 'qr-%' AND status='REQUESTED' AND amount=35000"));
    }

    @Autowired com.hotel.backend.service.PaymentRefundService refunds;
    @Autowired com.hotel.backend.service.CashierShiftService drawers;
    @Autowired com.hotel.backend.repository.UserRepository users;
    @Autowired com.hotel.backend.repository.CashierShiftRepository drawerRows;

    @Test
    @org.junit.jupiter.api.Order(Integer.MAX_VALUE - 1)
    void dueDrawersRespectNewCashClaimAndAtomicTakeover() {
        db.execute("""
                INSERT INTO users(id,username,email,email_verified,full_name,type,status)
                SELECT i,'nt'||i,'qa'||i||'@example.invalid',true,'QA '||i,
                    CASE WHEN i=90503 THEN 'ADMIN' ELSE 'STAFF' END,'ACTIVE' FROM generate_series(90501,90503) i;
                INSERT INTO work_shift_templates(id,code,name,start_time,end_time)
                    VALUES(90501,'QA_NT4','QA','22:00','06:00');
                INSERT INTO work_schedule_assignments(id,employee_id,employee_name_snapshot,shift_template_id,
                    shift_code_snapshot,shift_name_snapshot,shift_color_snapshot,check_in_early_minutes_snapshot,
                    late_tolerance_minutes_snapshot,work_date,scheduled_start_utc,scheduled_end_utc,created_by)
                SELECT i,i,'QA '||i,90501,'QA_NT4','QA','#0F2A43',30,15,current_date-1,
                    now()-interval '9 hours',now()-interval '1 hour',90503 FROM generate_series(90501,90502) i;
                INSERT INTO work_shift_sessions(id,assignment_id,employee_id,status,actual_check_in_utc,check_in_by)
                SELECT id,id,id,'ACTIVE',scheduled_start_utc,id FROM work_schedule_assignments WHERE id IN (90501,90502);
                INSERT INTO cashier_shifts(id,shift_code,business_date,status,opened_by,opened_by_name,opened_by_role,
                    opened_at_utc,opening_cash_amount,work_shift_session_id)
                SELECT id,'QA'||id,current_date-1,'OPEN',id,'QA '||id,'STAFF',actual_check_in_utc,0,id
                    FROM work_shift_sessions WHERE id IN (90501,90502);
                INSERT INTO payment_provider_events(id,provider,provider_event_id,dedup_key,status,payload_hash,amount)
                SELECT 'nt-'||i,'SEPAY','nt-'||i,'nt-'||i,'PROCESSED',repeat('2',64),100000 FROM generate_series(90501,90502) i;
                INSERT INTO payment_refunds(id,refund_code,provider,channel,status,amount,requested_amount,request_id,
                    provider_event_id,source_type)
                SELECT 'nt-'||i,'RF'||lpad(i::text,16,'0'),'CASH','CASH_AT_COUNTER','REQUESTED',100000,100000,
                    'nt-'||i,'nt-'||i,'UNMATCHED_TRANSFER' FROM generate_series(90501,90502) i
                """);
        var a = users.findById(90501L).orElseThrow();
        var b = users.findById(90502L).orElseThrow();
        var admin = users.findById(90503L).orElseThrow();
        var in = new com.hotel.backend.dto.request.CashMovementRequest();
        in.setAmount(java.math.BigDecimal.valueOf(100000));
        in.setReason("Simulated cash from safe");
        in.setExternalHandoverConfirmed(true);
        in.setFundingReference("QA-NT4-90501");
        drawers.addCashIn(90501L, in, "QA-NT4-90501", admin);
        var screen = java.util.UUID.randomUUID().toString();
        var other = java.util.UUID.randomUUID().toString();
        var first = refunds.cashStatus("nt-90501", screen, a);
        var empty = refunds.cashStatus("nt-90502", other, b);
        var held = refunds.beginCashPayout("nt-90501", new com.hotel.backend.dto.request.CashDeskRequest(
                first.getRefundVersion(), screen, null, false, null, first.getCashDrawer()), a);
        assertTrue(held.isMayHandOver());
        var insufficient = assertThrows(com.hotel.backend.exception.AppException.class, () ->
                refunds.beginCashPayout("nt-90502", new com.hotel.backend.dto.request.CashDeskRequest(
                        empty.getRefundVersion(), other, null, false, null, empty.getCashDrawer()), b));
        assertTrue(insufficient.getMessage().contains("còn thiếu"));
        assertEquals(2, count("work_schedule_assignments WHERE id IN (90501,90502) AND scheduled_end_utc < now()-interval '30 minutes'"));
        assertEquals(1, schedules.autoCloseForgottenAssignments(30));
        String linked = "cashier_shifts d JOIN work_shift_sessions w ON w.id=d.work_shift_session_id WHERE d.id=";
        String open = "90501 AND d.status='OPEN' AND w.status='ACTIVE' AND w.actual_check_out_utc IS NULL";
        String closed = " AND d.status='CLOSED' AND w.status='AUTO_CLOSED'"
                + " AND d.counted_cash_amount IS NULL AND d.variance_amount IS NULL";
        assertEquals(1, count(linked + open));
        assertEquals(1, count(linked + "90502" + closed + " AND d.expected_cash_amount=0"));
        assertEquals(1, count("payment_refunds WHERE id='nt-90502' AND status='REQUESTED' AND cash_claim_user_id IS NULL AND payout_started_at IS NULL"));
        assertEquals(100000L, drawerRows.reservedForHandover(90501L, 90501L, a.getUsername(), "none"));

        var dest = java.util.UUID.randomUUID().toString();
        var take = new com.hotel.backend.dto.request.CashDeskRequest(held.getRefundVersion(), dest,
                "OFF_SHIFT", true, "QA staff stopped, no payment in flight", null);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            refunds.releaseCashPayout("nt-90501", take, admin);
            assertEquals(1, count("payment_refunds WHERE id='nt-90501' AND cash_claim_user_id=90503 AND cash_claim_shift_id IS NULL"));
            assertEquals(0L, drawerRows.reservedForHandover(90501L, 90501L, a.getUsername(), "none"));
            tx.setRollbackOnly();
        });
        assertEquals(1, count(linked + open));
        var restored = refunds.cashStatus("nt-90501", screen, a);
        assertTrue(restored.isMayHandOver());
        assertEquals(held.getRefundVersion(), restored.getRefundVersion());
        assertEquals(100000L, drawerRows.reservedForHandover(90501L, 90501L, a.getUsername(), "none"));
        assertEquals(0, schedules.autoCloseForgottenAssignments(30));
        refunds.releaseCashPayout("nt-90501", take, admin);
        assertEquals(0L, drawerRows.reservedForHandover(90501L, 90501L, a.getUsername(), "none"));
        assertEquals(1, schedules.autoCloseForgottenAssignments(30));
        assertEquals(1, count(linked + "90501" + closed + " AND d.expected_cash_amount=100000"));
        assertEquals(1, count("payment_refunds WHERE id='nt-90501' AND status='REQUESTED' AND cash_claim_user_id=90503 AND cash_source='OFF_SHIFT' AND actual_refund_amount IS NULL"));
        assertEquals(0, count("cash_movements WHERE cashier_shift_id IN (90501,90502) AND direction='OUT'"));
    }
}
