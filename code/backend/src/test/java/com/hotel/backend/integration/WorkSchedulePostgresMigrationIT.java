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
}
