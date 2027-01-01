package com.hotel.backend.migration;

import com.hotel.backend.entity.IdempotencyRequest;
import com.hotel.backend.entity.PricingQuote;
import com.hotel.backend.entity.ReservationInvoice;
import com.hotel.backend.entity.StayPolicyVersion;
import com.hotel.backend.entity.WorkShiftTemplate;
import jakarta.persistence.Column;
import jakarta.persistence.EntityManager;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Migration gate for a clean PostgreSQL database. Production starts from the
 * consolidated PostgreSQL V1 baseline and applies the PostgreSQL-only history.
 */
@Testcontainers
class FlywayPostgresMigrationIT {

    private static final String LATEST_VERSION = "47.13";

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("hotelmanagement_migration")
            .withUsername("hotel")
            .withPassword("hotel");

    @Test
    void cleanPostgresDatabaseMigratesAndMatchesHibernateSchema() throws Exception {
        Flyway flyway = flyway();
        flyway.clean();
        flyway.migrate();

        assertThat(flyway.info().current().getVersion().getVersion())
                .isEqualTo(LATEST_VERSION);

        try (Connection connection = POSTGRES.createConnection("")) {
            assertTableExists(connection, "reservation_cancellations");
            assertColumn(connection, "payment_provider_events", "verified_receipt_hash");
            assertColumn(connection, "payment_provider_events", "compact_payload_hash");
            assertColumn(connection, "payment_provider_events", "mixed_refund_hash");
            for (String fact : java.util.List.of("amount", "reference", "time", "direction", "attempt"))
                assertColumn(connection, "payment_provider_events", "supplement_" + fact);
            assertColumn(connection, "reservation_rooms", "settlement_terms");
            assertColumn(connection, "payment_transactions", "stay_tender");
            assertColumn(connection, "payment_transactions", "cash_origin");
            assertColumn(connection, "payment_refunds", "payout_evidence");
            assertColumn(connection, "payment_refunds", "recipient_correction_requested_at");
            assertColumn(connection, "payment_refunds", "recipient_qr_version");
            assertColumn(connection, "payment_refunds", "cash_claim_user_id");
            assertColumn(connection, "payment_refunds", "cash_claim_shift_id");
            assertIndex(connection, "ix_refund_cash_custody");
            assertColumnDefault(connection, "payment_refunds", "recipient_contact_paused", "false");
            assertTableExists(connection, "reservation_restorations");
            assertIndex(connection, "uq_current_reservation_cancellation");
            assertIndex(connection, "uq_pending_restoration");
            assertConstraint(connection, "uq_email_business_key");
            assertConstraintAbsent(connection, "uk_booking_email_delivery");
            assertIndex(connection, "uk_booking_email_delivery");
            assertTableExists(connection, "reservations");
            assertTableExists(connection, "payment_provider_events");
            assertTableExists(connection, "payment_refunds");
            assertTableExists(connection, "checkout_reconciliation_requests");
            assertTableExists(connection, "audit_notification_outbox");
            assertTableExists(connection, "oauth_login_tickets");
            assertTableExists(connection, "oauth_profile_completion_tickets");
            assertTableExists(connection, "facility_images");
            assertTableExists(connection, "room_type_images");
            assertTableExists(connection, "service_catalog");
            assertTableExists(connection, "reservation_services");
            assertTableExists(connection, "stay_policy_versions");
            assertTableExists(connection, "cancellation_debit_decisions");
            assertColumn(connection, "payment_provider_events", "refund_attempt");
            assertColumn(connection, "payment_refunds", "debit_review_sequence");
            assertTableExists(connection, "room_rate_profiles");
            assertTableExists(connection, "reservation_rate_snapshots");
            assertTableExists(connection, "pricing_quotes");
            assertTableExists(connection, "pricing_quote_lines");
            assertTableExists(connection, "pricing_quote_commitments");
            assertTableExists(connection, "cashier_shifts");
            assertTableExists(connection, "cash_movements");
            assertTableExists(connection, "financial_journal_entries");
            assertTableExists(connection, "financial_journal_lines");
            assertTableExists(connection, "business_day_closes");
            assertTableExists(connection, "business_day_close_locks");
            assertTableExists(connection, "work_shift_templates");
            assertTableExists(connection, "work_schedule_assignments");
            assertTableExists(connection, "work_shift_sessions");
            assertTableExists(connection, "work_shift_requirements");
            assertTableExists(connection, "work_shift_registration_requests");
            assertColumn(connection, "room_types", "code");
            assertColumn(connection, "room_types", "active");
            assertColumnAbsent(connection, "room_types", "price");
            assertColumn(connection, "reservations", "pricing_version");
            assertColumn(connection, "reservations", "display_package_summary");
            assertColumn(connection, "reservations", "inventory_protected_until");
            assertColumn(connection, "reservation_room_types", "line_guest_count");
            assertColumn(connection, "reservation_room_types", "minimum_committed_room_charge");
            assertColumn(connection, "reservation_room_types", "max_package_reached");
            assertColumn(connection, "stay_policy_versions", "inventory_protection_mode");
            assertColumn(connection, "stay_policy_versions",
                    "early_morning_overnight_minimum_minutes");
            assertColumn(connection, "stay_policy_versions",
                    "remainder_cycle_starts_at_boundary");
            assertColumn(connection, "stay_policy_versions",
                    "overnight_refund_lock_time");
            assertColumn(connection, "payment_provider_events", "bank_reference_code");
            assertColumn(connection, "payment_refunds", "completion_provider_event_id");
            assertColumn(connection, "payment_refunds", "refund_detail_json");
            assertColumnAbsent(connection, "payment_transactions", "requested_bank_code");
            assertColumnAbsent(connection, "payment_transactions", "provider_create_date");
            assertColumnAbsent(connection, "payment_transactions", "card_token");
            assertColumnAbsent(connection, "payment_refunds", "request_history");
            assertColumnAbsent(connection, "payment_refunds", "transaction_type");
            assertColumnAbsent(connection, "payment_refunds", "original_transaction_date");
            assertColumn(connection, "reservation_audit_logs", "detail_json");
            assertColumn(connection, "reservation_audit_logs", "risk_level");
            assertColumn(connection, "oauth_login_tickets", "token_hash");
            assertColumn(connection, "oauth_login_tickets", "expires_at_utc");
            assertColumn(connection, "oauth_login_tickets", "consumed_at_utc");
            assertColumn(connection, "oauth_profile_completion_tickets", "token_hash");
            assertColumn(connection, "oauth_profile_completion_tickets", "provider_subject");
            assertColumn(connection, "oauth_profile_completion_tickets", "expires_at_utc");
            assertColumn(connection, "oauth_profile_completion_tickets", "consumed_at_utc");
            assertColumn(connection, "reservation_invoices", "add_on_service_amount");
            assertColumn(connection, "reservation_invoices", "extra_guest_charge");
            assertColumn(connection, "reservation_invoices", "pricing_version");
            assertColumn(connection, "work_shift_sessions", "actual_check_in_utc");
            assertColumn(connection, "work_shift_sessions", "actual_check_out_utc");
            assertColumn(connection, "cashier_shifts", "work_shift_session_id");
            assertColumnAbsent(connection, "work_schedule_assignments", "auto_check_out");
            assertColumnAbsent(connection, "cashier_shifts", "work_schedule_assignment_id");
            assertColumnType(connection, "idempotency_requests", "request_hash", "character", 64);
            assertColumnType(connection, "reservation_invoices", "currency", "character", 3);
            assertColumnType(connection, "financial_journal_entries", "currency",
                    "character varying", 3);
            assertColumnType(connection, "business_day_closes", "summary_hash",
                    "character varying", 64);
            assertColumnType(connection, "payment_provider_events", "provider_occurred_at_utc",
                    "timestamp with time zone", null);
            assertColumnType(connection, "reservations", "check_in",
                    "timestamp without time zone", null);
            assertIdentityColumn(connection, "rooms", "id");
            assertIdentityColumn(connection, "pricing_quote_commitments", "id");
            assertIndex(connection, "idx_reservations_status_checkin");
            assertIndex(connection, "idx_payment_transactions_reservation_purpose_status");
            assertIndex(connection, "idx_audit_target_occurred");
            assertIndex(connection, "idx_audit_correlation_id");
            assertIndex(connection, "idx_checkout_reconciliation_pending");
            assertIndex(connection, "idx_audit_notification_due");
            assertIndex(connection, "idx_oauth_login_tickets_expiry");
            assertIndex(connection, "idx_oauth_profile_completion_expiry");
            assertIndex(connection, "idx_oauth_profile_completion_identity");
            assertIndex(connection, "idx_facility_images_facility_order");
            assertIndex(connection, "idx_room_type_images_room_type_order");
            assertIndex(connection, "idx_service_catalog_active_sort");
            assertIndex(connection, "idx_reservation_services_reservation_status");
            assertIndex(connection, "idx_media_assets_owner");
            assertIndex(connection, "uk_stay_policy_open_version");
            assertIndex(connection, "uk_room_rate_profile_open_version");
            assertIndex(connection, "idx_rate_snapshot_line_created");
            assertIndex(connection, "idx_pricing_quotes_expiry");
            assertIndex(connection, "idx_pricing_quote_lines_quote");
            assertIndex(connection, "idx_payment_transactions_paid_at_utc");
            assertIndex(connection, "idx_payment_refunds_succeeded_completed_at_utc");
            assertIndex(connection, "idx_reservation_invoices_issued_at_utc");
            assertIndex(connection, "idx_reservations_created_at_status");
            assertIndex(connection, "idx_reservations_stay_window_status");
            assertIndex(connection, "idx_reservation_room_types_room_type_reservation");
            assertIndex(connection, "idx_provider_events_unlinked_cash_occurred_at");
            assertIndex(connection, "uk_cashier_shift_active_user");
            assertIndex(connection, "idx_cash_movement_shift_occurred");
            assertIndex(connection, "idx_financial_journal_payment_transaction");
            assertIndex(connection, "idx_financial_journal_refund");
            assertIndex(connection, "idx_financial_journal_invoice");
            assertIndex(connection, "idx_financial_journal_provider_event");
            assertIndex(connection, "uk_users_username_case_insensitive");
            assertIndex(connection, "idx_work_schedule_employee_window");
            assertIndex(connection, "idx_work_schedule_status_start");
            assertIndex(connection, "uk_work_shift_session_active_employee");
            assertIndex(connection, "idx_work_shift_session_employee_checkin");
            assertIndex(connection, "idx_work_shift_session_status");
            assertIndex(connection, "uk_cashier_shift_work_session");
            assertIndex(connection, "idx_work_shift_requirement_date");
            assertIndex(connection, "uk_work_shift_registration_pending");
            assertIndex(connection, "idx_work_shift_registration_month");
            assertIndex(connection, "idx_work_shift_registration_employee");
            assertIndex(connection, "idx_work_schedule_active_date_template");
            assertIndex(connection, "idx_work_schedule_shift_template");
            assertIndex(connection, "idx_cash_movement_payment");
            assertIndex(connection, "idx_cash_movement_refund");
            assertIndex(connection, "idx_checkout_reconciliation_requester");
            assertIndex(connection, "idx_checkout_reconciliation_resolver");
            assertIndex(connection, "idx_pricing_quote_lines_room_type");
            assertIndex(connection, "idx_pricing_quote_lines_rate_profile");
            assertIndex(connection, "idx_room_types_active_id");
            assertConstraint(connection, "chk_reservations_date_range");
            assertConstraint(connection, "chk_users_username_not_blank_and_trimmed");
            assertConstraint(connection, "chk_payment_refunds_amounts_nonnegative");
            assertConstraint(connection, "chk_payment_transactions_provider");
            assertConstraint(connection, "chk_payment_transactions_refund_provider");
            assertConstraint(connection, "chk_payment_refunds_provider");
            assertConstraint(connection, "chk_payment_refunds_channel");
            assertConstraint(connection, "chk_payment_refunds_completion_method");
            assertConstraint(connection, "chk_payment_provider_events_provider");
            assertConstraint(connection, "chk_reconciliation_state_provider");
            assertConstraint(connection, "uk_oauth_login_tickets_token_hash");
            assertConstraint(connection, "fk_oauth_login_tickets_user");
            assertConstraint(connection, "uk_oauth_profile_completion_token_hash");
            assertConstraint(connection, "uk_facility_images_url");
            assertConstraint(connection, "uk_room_type_images_url");
            assertConstraint(connection, "chk_facility_images_max_order");
            assertConstraint(connection, "chk_room_type_images_max_order");
            assertConstraint(connection, "uk_room_types_code");
            assertConstraint(connection, "chk_reservations_pricing_version");
            assertConstraint(connection, "chk_invoice_pricing_version");
            assertConstraint(connection, "chk_invoice_extra_guest_charge");
            assertConstraint(connection, "uk_stay_policy_code_version");
            assertConstraint(connection, "chk_stay_policy_inventory_protection");
            assertConstraint(connection, "chk_stay_policy_early_morning_minimum");
            assertConstraint(connection, "uk_room_rate_profile_version");
            assertConstraint(connection, "uk_reservation_rate_snapshot_sequence");
            assertConstraint(connection, "chk_room_rate_profile_monotonic_package_prices");
            assertConstraint(connection, "chk_room_rate_profile_whole_vnd");
            assertConstraint(connection, "chk_service_catalog_whole_vnd");
            assertConstraint(connection, "chk_service_catalog_pricing_unit");
            assertConstraint(connection, "chk_reservation_services_pricing_unit");
            assertConstraintAbsent(connection, "chk_room_types_price_whole_vnd");
            assertConstraint(connection, "chk_rrt_minimum_one_guest_per_room");
            assertConstraint(connection, "chk_pricing_quote_minimum_one_guest_per_room");
            assertConstraint(connection, "chk_rate_snapshot_minimum_one_guest_per_room");
            assertConstraint(connection, "uk_pricing_quote_room_type");
            assertConstraint(connection, "uk_pricing_quote_commitment_quote");
            assertConstraint(connection, "uk_pricing_quote_commitment_reservation");
            assertConstraint(connection, "uk_cash_movement_source");
            assertConstraint(connection, "chk_cash_movement_direction_type");
            assertConstraint(connection, "ex_work_schedule_no_overlap");
            assertConstraint(connection, "uk_work_shift_session_assignment");
            assertConstraint(connection, "chk_work_shift_session_status");
            assertConstraint(connection, "chk_work_shift_session_checkout");
            assertConstraint(connection, "fk_cashier_shift_work_session");
            assertConstraint(connection, "uk_work_shift_requirement");
            assertConstraint(connection, "chk_work_daily_shift_required_staff");
            assertConstraint(connection, "chk_work_daily_shift_status");
            assertConstraint(connection, "chk_work_daily_shift_assignment_policy");
            assertConstraint(connection, "chk_work_daily_shift_time");
            assertConstraint(connection, "chk_work_daily_shift_snapshot_minutes");
            assertConstraint(connection, "chk_work_daily_shift_color");
            assertConstraint(connection, "chk_work_daily_shift_cancelled_fields");
            assertConstraint(connection, "chk_work_daily_shift_completed_fields");
            assertConstraint(connection, "chk_work_shift_registration_status");
            assertConstraint(connection, "chk_work_shift_registration_review");
            assertConstraintAbsent(connection, "uk_media_assets_owner");
            assertColumnDefault(connection, "rooms", "sellable", "true");
            assertColumnDefault(connection, "stay_policy_versions",
                    "early_morning_overnight_minimum_minutes", "0");
            assertColumnDefault(connection, "stay_policy_versions",
                    "remainder_cycle_starts_at_boundary", "true");
            assertScalar(connection, """
                    SELECT overnight_refund_lock_time::text
                    FROM stay_policy_versions
                    WHERE policy_code = 'DEFAULT_MOTEL_POLICY'
                      AND active = true
                      AND effective_to_utc IS NULL
                    ORDER BY policy_version DESC
                    LIMIT 1
                    """, "23:00:00");
            assertScalar(connection,
                    "SELECT count(*)::text FROM work_shift_templates WHERE active = true",
                    "3");
            assertScalar(connection,
                    "SELECT start_time::text || '|' || end_time::text || '|' || color "
                            + "FROM work_shift_templates WHERE code = 'SANG'",
                    "07:00:00|12:00:00|#B8944F");
            assertScalar(connection,
                    "SELECT start_time::text || '|' || end_time::text || '|' || color "
                            + "FROM work_shift_templates WHERE code = 'CHIEU'",
                    "13:00:00|18:00:00|#2F7D78");
            assertScalar(connection,
                    "SELECT start_time::text || '|' || end_time::text || '|' || color "
                            + "FROM work_shift_templates WHERE code = 'TOI'",
                    "18:00:00|22:00:00|#4E5D8C");
            assertScalar(connection,
                    "SELECT count(*)::text FROM pg_constraint "
                            + "WHERE connamespace = 'public'::regnamespace AND NOT convalidated",
                    "0");
        }

        assertCanonicalFixedWidthMappings();
        assertHibernateSchemaValidation();
    }

    @Test
    void earlyDevelopmentV26SchemaConvergesThroughCurrentMigrations() throws Exception {
        Flyway v26 = flyway("26");
        v26.clean();
        v26.migrate();

        try (Connection connection = POSTGRES.createConnection("");
             var statement = connection.createStatement()) {
            statement.execute("""
                    ALTER TABLE financial_journal_entries
                        DROP CONSTRAINT chk_financial_journal_currency
                    """);
            statement.execute("""
                    ALTER TABLE financial_journal_entries
                        ALTER COLUMN currency TYPE CHAR(3) USING currency::CHAR(3)
                    """);
            statement.execute("""
                    ALTER TABLE financial_journal_entries
                        ADD CONSTRAINT chk_financial_journal_currency
                        CHECK (currency = 'VND')
                    """);
            statement.execute("""
                    ALTER TABLE business_day_closes
                        ALTER COLUMN summary_hash TYPE CHAR(64) USING summary_hash::CHAR(64)
                    """);
            statement.execute("""
                    DROP TRIGGER trg_financial_journal_entry_open_day
                        ON financial_journal_entries
                    """);
            statement.execute("""
                    DROP TRIGGER trg_financial_journal_line_open_day
                        ON financial_journal_lines
                    """);
            statement.execute("DROP FUNCTION prevent_posting_to_closed_business_day() ");
        }

        Flyway latest = flyway();
        latest.migrate();

        assertThat(latest.info().current().getVersion().getVersion()).isEqualTo(LATEST_VERSION);
        try (Connection connection = POSTGRES.createConnection("")) {
            assertColumnType(connection, "financial_journal_entries", "currency",
                    "character varying", 3);
            assertColumnType(connection, "business_day_closes", "summary_hash",
                    "character varying", 64);
            assertScalar(connection, """
                    SELECT COUNT(*)::text
                    FROM pg_trigger
                    WHERE NOT tgisinternal
                      AND tgname IN (
                          'trg_financial_journal_entry_open_day',
                          'trg_financial_journal_line_open_day')
                    """, "2");
        }
    }

    @Test
    void existingV3DataMigratesToV4WithoutRewriteOrLoss() throws Exception {
        Flyway v3 = flyway("3");
        v3.clean();
        v3.migrate();

        long legacyAuditId;
        try (Connection connection = POSTGRES.createConnection("");
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO reservation_audit_logs (
                         action, action_code, actor_name, actor_role, details,
                         metadata_json, occurred_at_utc
                     ) VALUES ('CANCEL', 'CANCEL', 'legacy-operator', 'STAFF',
                         'legacy detail', '{"source":"v3"}', CURRENT_TIMESTAMP)
                     RETURNING id
                     """)) {
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                legacyAuditId = resultSet.getLong(1);
            }
        }

        Flyway latest = flyway();
        latest.migrate();

        try (Connection connection = POSTGRES.createConnection("");
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT actor_name, details, metadata_json, risk_level,
                            old_value_json, new_value_json, detail_json
                     FROM reservation_audit_logs WHERE id = ?
                     """)) {
            statement.setLong(1, legacyAuditId);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                assertThat(resultSet.getString("actor_name")).isEqualTo("legacy-operator");
                assertThat(resultSet.getString("details")).isEqualTo("legacy detail");
                assertThat(resultSet.getString("metadata_json")).contains("v3");
                assertThat(resultSet.getString("risk_level")).isEqualTo("NORMAL");
                assertThat(resultSet.getObject("old_value_json")).isNull();
                assertThat(resultSet.getObject("new_value_json")).isNull();
                assertThat(resultSet.getObject("detail_json")).isNull();
            }
        }
    }

    @Test
    void existingV8CatalogueBackfillsOrderedMultiImageRows() throws Exception {
        Flyway v8 = flyway("8");
        v8.clean();
        v8.migrate();

        try (Connection connection = POSTGRES.createConnection("");
             var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO facilities (
                        facility_name, facility_name_en, type, image_url
                    ) VALUES
                        ('Hồ bơi', 'Swimming Pool', 'PUBLIC',
                         'https://cdn.example/static/facilities/fasilitas-1.jpg'),
                        ('Spa & chăm sóc sức khỏe', 'Spa & Wellness', 'PUBLIC',
                         'https://cdn.example/facilities/spa-managed.webp')
                    """);
            statement.executeUpdate("""
                    INSERT INTO room_types (
                        type_name, type_name_en, price, max_guests, image_url
                    ) VALUES
                        ('Phòng tiêu chuẩn', 'Standard', 50000, 2,
                         'https://cdn.example/static/room_types/room-standard-main.webp'),
                        ('Phòng Executive', 'Executive Room', 65000, 2,
                         'https://cdn.example/room_types/executive-managed.webp')
                    """);
        }

        Flyway latest = flyway();
        latest.migrate();

        try (Connection connection = POSTGRES.createConnection("")) {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT string_agg(fi.image_url, '|' ORDER BY fi.display_order)
                    FROM facility_images fi
                    JOIN facilities f ON f.id = fi.facility_id
                    WHERE f.facility_name = 'Spa & chăm sóc sức khỏe'
                    """);
                 ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                assertThat(resultSet.getString(1)).isEqualTo(
                        "https://cdn.example/facilities/spa-managed.webp"
                                + "|https://cdn.example/static/facilities/facility-spa-detail.webp");
            }

            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT string_agg(rti.image_url, '|' ORDER BY rti.display_order)
                    FROM room_type_images rti
                    JOIN room_types rt ON rt.id = rti.room_type_id
                    WHERE rt.type_name = 'Phòng Executive'
                    """);
                 ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                assertThat(resultSet.getString(1)).isEqualTo(
                        "https://cdn.example/room_types/executive-managed.webp"
                                + "|https://cdn.example/static/room_types/room-executive-work.webp"
                                + "|https://cdn.example/static/room_types/room-executive-bathroom.webp");
            }
        }
    }

    @Test
    void existingV13DataGetsCompatibilitySafePricingV2Foundation() throws Exception {
        Flyway v13 = flyway("13");
        v13.clean();
        v13.migrate();

        long canonicalRoomTypeId;
        long familyRoomTypeId;
        long customRoomTypeId;
        long reservationId;
        try (Connection connection = POSTGRES.createConnection("")) {
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO room_types (
                        type_name, type_name_en, price, max_guests
                    ) VALUES
                        ('Phòng tiêu chuẩn', 'Standard', 70000, 2),
                        ('Phòng gia đình', 'Family Room', 80000, 2),
                        ('Phòng hướng hồ', 'Lake View', 95000, 3)
                    RETURNING id
                    """)) {
                try (ResultSet resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    canonicalRoomTypeId = resultSet.getLong(1);
                    assertThat(resultSet.next()).isTrue();
                    familyRoomTypeId = resultSet.getLong(1);
                    assertThat(resultSet.next()).isTrue();
                    customRoomTypeId = resultSet.getLong(1);
                }
            }

            try (var statement = connection.createStatement()) {
                statement.executeUpdate("""
                        INSERT INTO customer_profiles (full_name, source)
                        VALUES ('Pricing V2 compatibility guest', 'STAFF_CREATED')
                        """);
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO reservations (
                        check_in, check_out, discount_amount, guest_count,
                        late_checkout_fee, reservation_code, status, tax_amount,
                        total_amount, required_initial_payment, customer_profile_id,
                        cancellation_fee, refundable_amount,
                        early_checkout_adjustment, checkout_additional_fee
                    )
                    SELECT
                        TIMESTAMP '2026-07-28 20:00:00',
                        TIMESTAMP '2026-07-29 08:00:00',
                        0, 1, 0, 'RES-PRICING-V2-COMPAT', 'PENDING', 0,
                        170000, 85000, id, 0, 170000, 0, 0
                    FROM customer_profiles
                    WHERE full_name = 'Pricing V2 compatibility guest'
                    RETURNING id
                    """)) {
                try (ResultSet resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    reservationId = resultSet.getLong(1);
                }
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO reservation_room_types (
                        reservation_id, room_type_id, quantity, room_price, subtotal
                    ) VALUES (?, ?, 1, 170000, 170000)
                    """)) {
                statement.setLong(1, reservationId);
                statement.setLong(2, canonicalRoomTypeId);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO reservation_invoices (
                        created_at, invoice_number, issued_at, snapshot_json,
                        total_amount, currency, reservation_id,
                        add_on_service_amount
                    ) VALUES (
                        CURRENT_TIMESTAMP, 'INV-PRICING-V2-COMPAT',
                        CURRENT_TIMESTAMP, '{}', 170000, 'VND', ?, 0
                    )
                    """)) {
                statement.setLong(1, reservationId);
                statement.executeUpdate();
            }
        }

        flyway().migrate();

        try (Connection connection = POSTGRES.createConnection("")) {
            assertScalar(connection,
                    "SELECT code FROM room_types WHERE id = " + canonicalRoomTypeId,
                    "STANDARD");
            assertScalar(connection,
                    "SELECT code FROM room_types WHERE id = " + customRoomTypeId,
                    "ROOM_TYPE_" + customRoomTypeId);
            assertScalar(connection,
                    "SELECT max_guests::text FROM room_types WHERE id = " + familyRoomTypeId,
                    "7");
            assertScalar(connection, """
                    SELECT included_guests::text
                    FROM room_rate_profiles
                    WHERE room_type_id = %d
                      AND active = true
                      AND effective_to_utc IS NULL
                    """.formatted(familyRoomTypeId), "6");
            assertScalar(connection,
                    "SELECT pricing_version FROM reservations WHERE id = " + reservationId,
                    "LEGACY_V1");
            assertScalar(connection,
                    "SELECT extra_guest_charge::text FROM reservation_invoices "
                            + "WHERE reservation_id = " + reservationId,
                    "0.00");
            assertScalar(connection,
                    "SELECT pricing_version FROM reservation_invoices "
                            + "WHERE reservation_id = " + reservationId,
                    "LEGACY_V1");
            assertScalar(connection,
                    "SELECT count(*)::text FROM reservation_rate_snapshots",
                    "0");
            assertScalar(connection,
                    "SELECT grace_minutes::text FROM stay_policy_versions "
                            + "WHERE policy_code = 'DEFAULT_MOTEL_POLICY' "
                            + "AND active = true AND effective_to_utc IS NULL",
                    "15");
            assertScalar(connection,
                    "SELECT inventory_protection_mode FROM stay_policy_versions "
                            + "WHERE policy_code = 'DEFAULT_MOTEL_POLICY' "
                            + "AND active = true AND effective_to_utc IS NULL",
                    "PACKAGE_ENTITLEMENT");
            assertScalar(connection,
                    "SELECT effective_from_utc::date::text FROM stay_policy_versions "
                            + "WHERE policy_code = 'DEFAULT_MOTEL_POLICY' "
                            + "AND policy_version = 1",
                    "2026-01-01");
            assertScalar(connection,
                    "SELECT overnight_early_morning_end::text "
                            + "FROM stay_policy_versions "
                            + "WHERE policy_code = 'DEFAULT_MOTEL_POLICY' "
                            + "AND active = true AND effective_to_utc IS NULL",
                    "05:00:00");
            assertScalar(connection,
                    "SELECT early_morning_overnight_minimum_minutes::text "
                            + "FROM stay_policy_versions "
                            + "WHERE policy_code = 'DEFAULT_MOTEL_POLICY' "
                            + "AND active = true AND effective_to_utc IS NULL",
                    "0");
            assertScalar(connection,
                    "SELECT remainder_cycle_starts_at_boundary::text "
                            + "FROM stay_policy_versions "
                            + "WHERE policy_code = 'DEFAULT_MOTEL_POLICY' "
                            + "AND active = true AND effective_to_utc IS NULL",
                    "true");
            assertScalar(connection,
                    "SELECT concat_ws('|', "
                            + "early_morning_overnight_minimum_minutes, "
                            + "remainder_cycle_starts_at_boundary) "
                            + "FROM stay_policy_versions "
                            + "WHERE policy_code = 'DEFAULT_MOTEL_POLICY' "
                            + "AND policy_version = 1",
                    "0|f");
            assertScalar(connection, """
                    SELECT count(*)::text
                    FROM room_rate_profiles
                    WHERE room_type_id = %d
                    """.formatted(canonicalRoomTypeId), "5");
            assertScalar(connection, """
                    SELECT first_block_price::text
                    FROM room_rate_profiles
                    WHERE room_type_id = %d
                      AND active = true
                      AND effective_to_utc IS NULL
                    """.formatted(canonicalRoomTypeId), "70000.00");
            assertScalar(connection, """
                    SELECT count(*)::text
                    FROM room_rate_profiles
                    WHERE room_type_id = %d
                    """.formatted(customRoomTypeId), "0");
            assertScalar(connection,
                    "SELECT active::text FROM room_types WHERE id = " + canonicalRoomTypeId,
                    "true");
            assertScalar(connection,
                    "SELECT active::text FROM room_types WHERE id = " + customRoomTypeId,
                    "false");

            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT line_guest_count, minimum_committed_room_charge,
                           max_package_reached
                    FROM reservation_room_types
                    WHERE reservation_id = ?
                    """)) {
                statement.setLong(1, reservationId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    assertThat(resultSet.getObject("line_guest_count")).isNull();
                    assertThat(resultSet.getBigDecimal("minimum_committed_room_charge")).isNull();
                    assertThat(resultSet.getString("max_package_reached")).isNull();
                }
            }
        }
    }

    @Test
    void pricingConfigurationIsVersionedAndCapacitySafe() throws Exception {
        Flyway flyway = flyway();
        flyway.clean();
        flyway.migrate();

        long roomTypeId;
        long profileId;
        try (Connection connection = POSTGRES.createConnection("")) {
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO room_types (code, type_name, max_guests)
                    VALUES ('VERSIONED_RATE_TEST', 'Versioned rate test', 2)
                    RETURNING id
                    """);
                 ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                roomTypeId = resultSet.getLong(1);
            }

            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO room_rate_profiles (
                        room_type_id, stay_policy_version_id, profile_version,
                        included_guests, first_block_minutes, first_block_price,
                        extra_unit_minutes, extra_unit_price, overnight_price,
                        daily_price, extra_guest_price, extra_guest_billing_mode,
                        effective_from_utc, active, created_at_utc
                    )
                    SELECT ?, id, 1, 2, 120, 70000, 60, 20000, 170000,
                           300000, 50000, 'PER_PACKAGE_CYCLE',
                           TIMESTAMPTZ '2026-07-27 00:00:00+00', true,
                           TIMESTAMPTZ '2026-07-27 00:00:00+00'
                    FROM stay_policy_versions
                    WHERE policy_code = 'DEFAULT_MOTEL_POLICY'
                      AND policy_version = 1
                    RETURNING id
                    """)) {
                statement.setLong(1, roomTypeId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    profileId = resultSet.getLong(1);
                }
            }
        }

        assertThatThrownBy(() -> executeSql("""
                UPDATE room_rate_profiles
                SET first_block_price = 1
                WHERE id = %d
                """.formatted(profileId)))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("create a new version");
        assertThatThrownBy(() -> executeSql("""
                UPDATE room_types
                SET max_guests = 1
                WHERE id = %d
                """.formatted(roomTypeId)))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("active included guests");
        assertThatThrownBy(() -> executeSql("""
                INSERT INTO room_rate_profiles (
                    room_type_id, stay_policy_version_id, profile_version,
                    included_guests, first_block_minutes, first_block_price,
                    extra_unit_minutes, extra_unit_price, overnight_price,
                    daily_price, extra_guest_price, extra_guest_billing_mode,
                    effective_from_utc, effective_to_utc, active, created_at_utc
                )
                SELECT %d, id, 2, 3, 120, 70000, 60, 20000, 170000,
                       300000, 50000, 'PER_PACKAGE_CYCLE',
                       TIMESTAMPTZ '2026-07-26 00:00:00+00',
                       TIMESTAMPTZ '2026-07-26 12:00:00+00', false,
                       TIMESTAMPTZ '2026-07-26 00:00:00+00'
                FROM stay_policy_versions
                WHERE policy_code = 'DEFAULT_MOTEL_POLICY'
                  AND policy_version = 1
                """.formatted(roomTypeId)))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("exceeds room type capacity");
        assertThatThrownBy(() -> executeSql("""
                INSERT INTO room_rate_profiles (
                    room_type_id, stay_policy_version_id, profile_version,
                    included_guests, first_block_minutes, first_block_price,
                    extra_unit_minutes, extra_unit_price, overnight_price,
                    daily_price, extra_guest_price, extra_guest_billing_mode,
                    effective_from_utc, effective_to_utc, active, created_at_utc
                )
                SELECT %d, id, 3, 2, 120, 200000, 60, 20000, 170000,
                       300000, 50000, 'PER_PACKAGE_CYCLE',
                       TIMESTAMPTZ '2026-07-25 00:00:00+00',
                       TIMESTAMPTZ '2026-07-25 12:00:00+00', false,
                       TIMESTAMPTZ '2026-07-25 00:00:00+00'
                FROM stay_policy_versions
                WHERE policy_code = 'DEFAULT_MOTEL_POLICY'
                  AND policy_version = 1
                """.formatted(roomTypeId)))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("chk_room_rate_profile_monotonic_package_prices");

        executeSql("""
                UPDATE room_rate_profiles
                SET active = false,
                    effective_to_utc = TIMESTAMPTZ '2026-07-28 00:00:00+00'
                WHERE id = %d
                """.formatted(profileId));
        assertThatThrownBy(() -> executeSql(
                "DELETE FROM room_rate_profiles WHERE id = " + profileId))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("cannot be deleted");
        assertThatThrownBy(() -> executeSql("""
                UPDATE stay_policy_versions
                SET grace_minutes = 16
                WHERE policy_code = 'DEFAULT_MOTEL_POLICY'
                  AND policy_version = 1
                """))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("create a new version");
        assertThatThrownBy(() -> executeSql("""
                UPDATE stay_policy_versions
                SET early_morning_overnight_minimum_minutes = 121
                WHERE policy_code = 'DEFAULT_MOTEL_POLICY'
                  AND active = true
                  AND effective_to_utc IS NULL
                """))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("create a new version");
        assertThatThrownBy(() -> executeSql("""
                UPDATE stay_policy_versions
                SET remainder_cycle_starts_at_boundary = false
                WHERE policy_code = 'DEFAULT_MOTEL_POLICY'
                  AND active = true
                  AND effective_to_utc IS NULL
                """))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("create a new version");
        assertThatThrownBy(() -> executeSql("""
                UPDATE stay_policy_versions
                SET overnight_refund_lock_time = TIME '22:30:00'
                WHERE policy_code = 'DEFAULT_MOTEL_POLICY'
                  AND active = true
                  AND effective_to_utc IS NULL
                """))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("create a new version");

        // A rate profile is immutable and cannot be deleted directly. An unused,
        // inactive room type can still be removed as one aggregate; its private
        // pricing history must be removed by the parent FK cascade.
        executeSql("UPDATE room_types SET active = false WHERE id = " + roomTypeId);
        executeSql("DELETE FROM room_types WHERE id = " + roomTypeId);
        try (Connection connection = POSTGRES.createConnection("")) {
            assertScalar(connection,
                    "SELECT count(*)::text FROM room_types WHERE id = " + roomTypeId,
                    "0");
            assertScalar(connection,
                    "SELECT count(*)::text FROM room_rate_profiles WHERE id = " + profileId,
                    "0");
        }
    }

    @Test
    void canonicalPricingMasterDataMatchesTheApprovedTariff() throws Exception {
        Flyway flyway = flyway("16");
        flyway.clean();
        flyway.migrate();
        executeSql("""
                INSERT INTO room_types (code, type_name, max_guests)
                VALUES ('STANDARD', 'Standard', 2),
                       ('DELUXE', 'Deluxe', 3),
                       ('EXECUTIVE', 'Executive', 3),
                       ('SUITE', 'Suite', 4),
                       ('FAMILY', 'Family', 6),
                       ('PRESIDENTIAL', 'Presidential', 6)
                """);
        flyway().migrate();

        try (Connection connection = POSTGRES.createConnection("")) {
            assertActiveRate(
                    connection,
                    "STANDARD",
                    "3|2|120|70000.00|60|20000.00|170000.00|300000.00|50000.00");
            assertActiveRate(
                    connection,
                    "DELUXE",
                    "4|3|120|100000.00|60|25000.00|220000.00|400000.00|50000.00");
            assertActiveRate(
                    connection,
                    "EXECUTIVE",
                    "4|3|120|120000.00|60|30000.00|270000.00|480000.00|50000.00");
            assertActiveRate(
                    connection,
                    "SUITE",
                    "5|4|120|150000.00|60|35000.00|350000.00|600000.00|50000.00");
            assertActiveRate(
                    connection,
                    "FAMILY",
                    "7|6|120|130000.00|60|30000.00|330000.00|550000.00|50000.00");
            assertActiveRate(
                    connection,
                    "PRESIDENTIAL",
                    "7|6|120|200000.00|60|50000.00|450000.00|850000.00|50000.00");
            assertScalar(connection, """
                    SELECT concat_ws('|', grace_minutes,
                            overnight_start_time::text,
                            overnight_early_morning_end::text,
                            early_morning_overnight_minimum_minutes,
                            overnight_hard_checkout_time::text,
                            overnight_maximum_minutes,
                            daily_threshold_minutes,
                            daily_duration_minutes,
                            turnover_buffer_minutes,
                            remainder_cycle_starts_at_boundary)
                    FROM stay_policy_versions
                    WHERE policy_code = 'DEFAULT_MOTEL_POLICY'
                      AND active = true
                      AND effective_to_utc IS NULL
                    """,
                    "15|20:00:00|05:00:00|0|10:00:00|720|1200|1440|30|t");
        }
    }

    @Test
    void v39VersionsIncludedGuestsWhenHardCapacityWasAlreadyRaised() throws Exception {
        Flyway v38 = flyway("38");
        v38.clean();
        v38.migrate();

        long roomTypeId;
        long originalProfileId;
        try (Connection connection = POSTGRES.createConnection("")) {
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO room_types (code, type_name, max_guests)
                    VALUES ('STANDARD', 'Standard pre-upgraded capacity', 3)
                    RETURNING id
                    """)) {
                try (ResultSet resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    roomTypeId = resultSet.getLong(1);
                }
            }

            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO room_rate_profiles (
                        room_type_id, stay_policy_version_id, profile_version,
                        included_guests, first_block_minutes, first_block_price,
                        extra_unit_minutes, extra_unit_price, overnight_price,
                        daily_price, extra_guest_price, extra_guest_billing_mode,
                        effective_from_utc, active, created_at_utc
                    )
                    SELECT ?, policy.id, 1, 1, 120, 70000, 60, 20000,
                           170000, 300000, 50000, 'PER_PACKAGE_CYCLE',
                           CURRENT_TIMESTAMP - INTERVAL '1 day', true,
                           CURRENT_TIMESTAMP - INTERVAL '1 day'
                    FROM stay_policy_versions policy
                    WHERE policy.policy_code = 'DEFAULT_MOTEL_POLICY'
                      AND policy.active = true
                      AND policy.effective_to_utc IS NULL
                    RETURNING id
                    """)) {
                statement.setLong(1, roomTypeId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    originalProfileId = resultSet.getLong(1);
                }
            }
        }

        flyway().migrate();

        try (Connection connection = POSTGRES.createConnection("")) {
            assertScalar(connection,
                    "SELECT max_guests::text FROM room_types WHERE id = " + roomTypeId,
                    "3");
            assertScalar(connection, """
                    SELECT included_guests::text
                    FROM room_rate_profiles
                    WHERE room_type_id = %d
                      AND active = true
                      AND effective_to_utc IS NULL
                    """.formatted(roomTypeId), "2");
            assertScalar(connection, """
                    SELECT concat_ws('|', included_guests, active,
                            effective_to_utc IS NOT NULL)
                    FROM room_rate_profiles
                    WHERE id = %d
                    """.formatted(originalProfileId), "1|f|t");
            assertScalar(connection,
                    "SELECT count(*)::text FROM room_rate_profiles WHERE room_type_id = "
                            + roomTypeId,
                    "2");
        }
    }

    @Test
    void pricingBoundaryPolicyVersioningPreservesFiniteAndScheduledRates()
            throws Exception {
        Flyway v20 = flyway("20");
        v20.clean();
        v20.migrate();

        executeSql("""
                WITH room_type AS (
                    INSERT INTO room_types (code, type_name, max_guests)
                    VALUES ('FINITE_RATE_CHAIN', 'Finite rate chain', 2)
                    RETURNING id
                ),
                policy AS (
                    SELECT id
                    FROM stay_policy_versions
                    WHERE policy_code = 'DEFAULT_MOTEL_POLICY'
                      AND active = true
                      AND effective_to_utc IS NULL
                    ORDER BY policy_version DESC
                    LIMIT 1
                )
                INSERT INTO room_rate_profiles (
                    room_type_id, stay_policy_version_id, profile_version,
                    included_guests, first_block_minutes, first_block_price,
                    extra_unit_minutes, extra_unit_price, overnight_price,
                    daily_price, extra_guest_price, extra_guest_billing_mode,
                    effective_from_utc, effective_to_utc, active,
                    created_at_utc
                )
                SELECT
                    room_type.id,
                    policy.id,
                    rate.profile_version,
                    1,
                    120,
                    rate.first_block_price,
                    60,
                    20000,
                    170000,
                    300000,
                    50000,
                    'PER_PACKAGE_CYCLE',
                    rate.effective_from_utc,
                    rate.effective_to_utc,
                    true,
                    CURRENT_TIMESTAMP
                FROM room_type
                CROSS JOIN policy
                CROSS JOIN (
                    VALUES
                        (
                            1,
                            71000::numeric,
                            CURRENT_TIMESTAMP - INTERVAL '1 day',
                            CURRENT_TIMESTAMP + INTERVAL '1 day'
                        ),
                        (
                            2,
                            72000::numeric,
                            CURRENT_TIMESTAMP + INTERVAL '1 day',
                            CURRENT_TIMESTAMP + INTERVAL '2 days'
                        )
                ) AS rate(
                    profile_version,
                    first_block_price,
                    effective_from_utc,
                    effective_to_utc
                )
                """);

        flyway().migrate();

        try (Connection connection = POSTGRES.createConnection("")) {
            assertScalar(connection, """
                    SELECT count(*)::text
                    FROM room_rate_profiles profile
                    JOIN room_types room_type
                      ON room_type.id = profile.room_type_id
                    JOIN stay_policy_versions policy
                      ON policy.id = profile.stay_policy_version_id
                    WHERE room_type.code = 'FINITE_RATE_CHAIN'
                      AND profile.active = true
                      AND policy.active = true
                      AND policy.overnight_early_morning_end = TIME '05:00'
                      AND policy.early_morning_overnight_minimum_minutes = 0
                      AND policy.overnight_hard_checkout_time = TIME '10:00'
                      AND policy.remainder_cycle_starts_at_boundary = true
                    """, "2");
            assertScalar(connection, """
                    SELECT string_agg(
                        profile.first_block_price::text,
                        ',' ORDER BY profile.effective_from_utc)
                    FROM room_rate_profiles profile
                    JOIN room_types room_type
                      ON room_type.id = profile.room_type_id
                    WHERE room_type.code = 'FINITE_RATE_CHAIN'
                      AND profile.active = true
                    """, "71000.00,72000.00");
            assertScalar(connection, """
                    SELECT string_agg(
                        profile.profile_version::text,
                        ',' ORDER BY profile.profile_version)
                    FROM room_rate_profiles profile
                    JOIN room_types room_type
                      ON room_type.id = profile.room_type_id
                    WHERE room_type.code = 'FINITE_RATE_CHAIN'
                      AND profile.active = true
                    """, "5,6");
            assertScalar(connection, """
                    SELECT count(*)::text
                    FROM room_rate_profiles profile
                    JOIN room_types room_type
                      ON room_type.id = profile.room_type_id
                    WHERE room_type.code = 'FINITE_RATE_CHAIN'
                      AND profile.active = true
                      AND profile.effective_from_utc <= CURRENT_TIMESTAMP
                      AND (
                          profile.effective_to_utc IS NULL
                          OR profile.effective_to_utc > CURRENT_TIMESTAMP
                      )
                    """, "1");
            assertScalar(connection, """
                    SELECT count(*)::text
                    FROM room_rate_profiles profile
                    JOIN room_types room_type
                      ON room_type.id = profile.room_type_id
                    WHERE room_type.code = 'FINITE_RATE_CHAIN'
                      AND profile.active = true
                      AND profile.effective_from_utc
                            <= CURRENT_TIMESTAMP + INTERVAL '36 hours'
                      AND profile.effective_to_utc
                            > CURRENT_TIMESTAMP + INTERVAL '36 hours'
                    """, "1");
            assertScalar(connection, """
                    SELECT count(*)::text
                    FROM room_rate_profiles profile
                    JOIN room_types room_type
                      ON room_type.id = profile.room_type_id
                    JOIN stay_policy_versions policy
                      ON policy.id = profile.stay_policy_version_id
                    WHERE room_type.code = 'FINITE_RATE_CHAIN'
                      AND profile.active = false
                      AND policy.early_morning_overnight_minimum_minutes = 0
                    """, "2");
        }
    }

    @Test
    void legacyCatalogNightUnitBecomesCanonicalAndNewCatalogRejectsAlias()
            throws Exception {
        Flyway v21 = flyway("21");
        v21.clean();
        v21.migrate();

        executeSql("""
                INSERT INTO service_catalog (
                    code, name, category, price, pricing_unit,
                    booking_enabled, in_stay_enabled, is_active, sort_order
                ) VALUES (
                    'LEGACY_PACKAGE_SERVICE',
                    'Legacy package service',
                    'AMENITY',
                    200000,
                    'PER_NIGHT',
                    true,
                    true,
                    true,
                    1
                )
                """);

        flyway().migrate();

        try (Connection connection = POSTGRES.createConnection("")) {
            assertScalar(connection, """
                    SELECT pricing_unit
                    FROM service_catalog
                    WHERE code = 'LEGACY_PACKAGE_SERVICE'
                    """, "PER_PACKAGE_CYCLE");
        }

        assertThatThrownBy(() -> executeSql("""
                INSERT INTO service_catalog (
                    code, name, category, price, pricing_unit,
                    booking_enabled, in_stay_enabled, is_active, sort_order
                ) VALUES (
                    'NEW_LEGACY_UNIT',
                    'New legacy unit',
                    'AMENITY',
                    1,
                    'PER_NIGHT',
                    true,
                    true,
                    true,
                    2
                )
                """))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("chk_service_catalog_pricing_unit");
    }

    @Test
    void pricingValidityWindowsCannotOverlapButAdjacentVersionsAreAllowed()
            throws Exception {
        Flyway flyway = flyway();
        flyway.clean();
        flyway.migrate();

        long roomTypeId;
        try (Connection connection = POSTGRES.createConnection("");
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO room_types (code, type_name, max_guests)
                     VALUES ('RATE_WINDOW_TEST', 'Rate window test', 2)
                     RETURNING id
                     """)) {
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                roomTypeId = resultSet.getLong(1);
            }
        }

        executeSql(rateWindowInsert(roomTypeId, 1,
                "2030-01-01 00:00:00+00", "2030-02-01 00:00:00+00"));
        executeSql(rateWindowInsert(roomTypeId, 2,
                "2030-02-01 00:00:00+00", "2030-03-01 00:00:00+00"));

        assertThatThrownBy(() -> executeSql(rateWindowInsert(
                roomTypeId,
                3,
                "2030-01-15 00:00:00+00",
                "2030-02-15 00:00:00+00")))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("room-rate validity window overlaps");

        assertThatThrownBy(() -> executeSql("""
                INSERT INTO stay_policy_versions (
                    policy_code, policy_version, grace_minutes,
                    overnight_start_time, overnight_early_morning_end,
                    overnight_hard_checkout_time, overnight_maximum_minutes,
                    daily_threshold_minutes, daily_duration_minutes,
                    turnover_buffer_minutes, inventory_protection_mode,
                    effective_from_utc, effective_to_utc, active,
                    created_at_utc
                )
                SELECT policy_code, 999, grace_minutes,
                       overnight_start_time, overnight_early_morning_end,
                       overnight_hard_checkout_time, overnight_maximum_minutes,
                       daily_threshold_minutes, daily_duration_minutes,
                       turnover_buffer_minutes, inventory_protection_mode,
                       effective_from_utc + INTERVAL '1 second',
                       NULL, true, CURRENT_TIMESTAMP
                FROM stay_policy_versions
                WHERE policy_code = 'DEFAULT_MOTEL_POLICY'
                  AND active = true
                ORDER BY policy_version DESC
                LIMIT 1
                """))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("stay-policy validity window overlaps");
    }

    @Test
    void existingV14SeedDateRepairIsScopedToCanonicalFoundationRows() throws Exception {
        Flyway v14 = flyway("14");
        v14.clean();
        v14.migrate();

        try (Connection connection = POSTGRES.createConnection("");
             var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO room_types (code, type_name, max_guests)
                    VALUES
                        ('STANDARD', 'Foundation standard', 2),
                        ('CUSTOM_RATE', 'Custom rate', 2)
                    """);
            statement.executeUpdate("""
                    INSERT INTO room_rate_profiles (
                        room_type_id, stay_policy_version_id, profile_version,
                        included_guests, first_block_minutes, first_block_price,
                        extra_unit_minutes, extra_unit_price, overnight_price,
                        daily_price, extra_guest_price, extra_guest_billing_mode,
                        effective_from_utc, active, created_at_utc
                    )
                    SELECT room_type.id, policy.id, 1, 1, 120, 70000,
                           60, 20000, 170000, 300000, 50000,
                           'PER_PACKAGE_CYCLE',
                           TIMESTAMPTZ '2026-07-27 00:00:00+00', true,
                           TIMESTAMPTZ '2026-07-27 00:00:00+00'
                    FROM room_types room_type
                    CROSS JOIN stay_policy_versions policy
                    WHERE room_type.code IN ('STANDARD', 'CUSTOM_RATE')
                      AND policy.policy_code = 'DEFAULT_MOTEL_POLICY'
                      AND policy.policy_version = 1
                    """);
        }

        flyway().migrate();

        try (Connection connection = POSTGRES.createConnection("")) {
            assertScalar(connection, """
                    SELECT effective_from_utc::date::text
                    FROM room_rate_profiles profile
                    JOIN room_types room_type ON room_type.id = profile.room_type_id
                    WHERE room_type.code = 'STANDARD'
                    """, "2026-01-01");
            assertScalar(connection, """
                    SELECT effective_from_utc::date::text
                    FROM room_rate_profiles profile
                    JOIN room_types room_type ON room_type.id = profile.room_type_id
                    WHERE room_type.code = 'CUSTOM_RATE'
                    """, "2026-07-27");
        }
    }

    @Test
    void pricingRateSeedFillsMissingCanonicalProfilesWithoutOverwritingExistingRates()
            throws Exception {
        Flyway v16 = flyway("16");
        v16.clean();
        v16.migrate();

        try (Connection connection = POSTGRES.createConnection("");
             var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO room_types (code, type_name, max_guests)
                    VALUES
                        ('STANDARD', 'Standard migration seed', 2),
                        ('DELUXE', 'Deluxe operator rate', 3)
                    """);
            statement.executeUpdate("""
                    INSERT INTO room_rate_profiles (
                        room_type_id, stay_policy_version_id, profile_version,
                        included_guests, first_block_minutes, first_block_price,
                        extra_unit_minutes, extra_unit_price, overnight_price,
                        daily_price, extra_guest_price, extra_guest_billing_mode,
                        effective_from_utc, active, created_at_utc
                    )
                    SELECT room_type.id, policy.id, 7, 2, 120, 111000,
                           60, 27000, 233000, 411000, 55000,
                           'PER_PACKAGE_CYCLE',
                           TIMESTAMPTZ '2026-01-01 00:00:00+00', true,
                           TIMESTAMPTZ '2026-07-26 00:00:00+00'
                    FROM room_types room_type
                    CROSS JOIN stay_policy_versions policy
                    WHERE room_type.code = 'DELUXE'
                      AND policy.policy_code = 'DEFAULT_MOTEL_POLICY'
                      AND policy.policy_version = 1
                    """);
        }

        flyway().migrate();

        try (Connection connection = POSTGRES.createConnection("")) {
            assertScalar(connection, """
                    SELECT count(*)::text
                    FROM room_rate_profiles profile
                    JOIN room_types room_type ON room_type.id = profile.room_type_id
                    WHERE room_type.code = 'STANDARD'
                    """, "5");
            assertScalar(connection, """
                    SELECT first_block_price::text
                    FROM room_rate_profiles profile
                    JOIN room_types room_type ON room_type.id = profile.room_type_id
                    WHERE room_type.code = 'STANDARD'
                      AND profile.active = true
                      AND profile.effective_to_utc IS NULL
                    """, "70000.00");
            assertScalar(connection, """
                    SELECT count(*)::text
                    FROM room_rate_profiles profile
                    JOIN room_types room_type ON room_type.id = profile.room_type_id
                    WHERE room_type.code = 'DELUXE'
                    """, "5");
            assertScalar(connection, """
                    SELECT profile_version::text || ':' || first_block_price::text
                    FROM room_rate_profiles profile
                    JOIN room_types room_type ON room_type.id = profile.room_type_id
                    WHERE room_type.code = 'DELUXE'
                      AND profile.active = true
                      AND profile.effective_to_utc IS NULL
                    """, "11:111000.00");
        }
    }

    @Test
    void pricingRateSeedDoesNotAttachRatesToAnInactivePolicy()
            throws Exception {
        Flyway v16 = flyway("16");
        v16.clean();
        v16.migrate();

        try (Connection connection = POSTGRES.createConnection("");
             var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    UPDATE stay_policy_versions
                    SET active = false
                    WHERE policy_code = 'DEFAULT_MOTEL_POLICY'
                      AND policy_version = 1
                    """);
            statement.executeUpdate("""
                    INSERT INTO room_types (code, type_name, max_guests)
                    VALUES ('STANDARD', 'Inactive policy safety', 2)
                    """);
        }

        flyway().migrate();

        try (Connection connection = POSTGRES.createConnection("")) {
            assertScalar(connection, """
                    SELECT count(*)::text
                    FROM room_rate_profiles profile
                    JOIN room_types room_type ON room_type.id = profile.room_type_id
                    WHERE room_type.code = 'STANDARD'
                    """, "0");
        }
    }

    @Test
    void pricingQuoteEvidenceRejectsUpdateAndDeletesWithItsLines() throws Exception {
        Flyway flyway = flyway();
        flyway.clean();
        flyway.migrate();

        String quoteId = "6f9619ff-8b86-d011-b42d-00cf4fc964ff";
        long quoteLineId;
        try (Connection connection = POSTGRES.createConnection("");
             PreparedStatement statement = connection.prepareStatement("""
                     WITH room_type AS (
                         INSERT INTO room_types (code, type_name, max_guests)
                         VALUES ('QUOTE_TEST', 'Quote test', 2)
                         RETURNING id
                     ),
                     profile AS (
                         INSERT INTO room_rate_profiles (
                             room_type_id, stay_policy_version_id, profile_version,
                             included_guests, first_block_minutes, first_block_price,
                             extra_unit_minutes, extra_unit_price, overnight_price,
                             daily_price, extra_guest_price, extra_guest_billing_mode,
                             effective_from_utc, active, created_at_utc
                         )
                         SELECT room_type.id, policy.id, 1, 1, 120, 70000,
                                60, 20000, 170000, 300000, 50000,
                                'PER_PACKAGE_CYCLE',
                                TIMESTAMPTZ '2026-01-01 00:00:00+00', true,
                                TIMESTAMPTZ '2026-01-01 00:00:00+00'
                         FROM room_type
                         CROSS JOIN stay_policy_versions policy
                         WHERE policy.policy_code = 'DEFAULT_MOTEL_POLICY'
                           AND policy.policy_version = 1
                         RETURNING id, room_type_id, stay_policy_version_id
                     ),
                     quote AS (
                         INSERT INTO pricing_quotes (
                             id, stay_policy_version_id, pricing_algorithm_version,
                             check_in, check_out, guest_count, room_charge,
                             extra_guest_charge, service_charge, total_amount,
                             inventory_protected_until, request_hash, quote_hash,
                             request_json, response_json, created_at_utc, expires_at_utc
                         )
                         SELECT
                             ?::uuid, profile.stay_policy_version_id,
                             'MOTEL_PACKAGE_V2',
                             TIMESTAMP '2026-08-01 10:00:00',
                             TIMESTAMP '2026-08-01 12:00:00',
                             1, 70000, 0, 0, 70000,
                             TIMESTAMP '2026-08-01 12:30:00',
                             repeat('a', 64), repeat('b', 64),
                             '{}'::jsonb, '{}'::jsonb,
                             TIMESTAMPTZ '2026-07-27 00:00:00+00',
                             TIMESTAMPTZ '2026-07-27 00:15:00+00'
                         FROM profile
                         RETURNING id
                     )
                     INSERT INTO pricing_quote_lines (
                         pricing_quote_id, room_type_id, rate_profile_id,
                         room_type_code_snapshot, rate_profile_version,
                         room_quantity, line_guest_count, stay_classification,
                         applied_package, transition_reason,
                         package_included_checkout, room_charge,
                         extra_guest_charge, line_total_before_services,
                         breakdown_json
                     )
                     SELECT quote.id, profile.room_type_id, profile.id,
                            'QUOTE_TEST', 1, 1, 1, 'DAY_STAY',
                            'HOURLY', 'HOURLY_WINDOW',
                            TIMESTAMP '2026-08-01 12:00:00',
                            70000, 0, 70000, '{}'::jsonb
                     FROM quote, profile
                     RETURNING id
                     """)) {
            statement.setString(1, quoteId);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                quoteLineId = resultSet.getLong(1);
            }
        }

        assertThatThrownBy(() -> executeSql("""
                UPDATE pricing_quotes
                SET total_amount = 1
                WHERE id = '%s'::uuid
                """.formatted(quoteId)))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("immutable");
        assertThatThrownBy(() -> executeSql("""
                UPDATE pricing_quote_lines
                SET room_charge = 1
                WHERE id = %d
                """.formatted(quoteLineId)))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("immutable");

        executeSql("DELETE FROM pricing_quotes WHERE id = '" + quoteId + "'::uuid");
        try (Connection connection = POSTGRES.createConnection("")) {
            assertScalar(connection,
                    "SELECT count(*)::text FROM pricing_quote_lines WHERE id = " + quoteLineId,
                    "0");
        }
    }

    @Test
    void v11RefusesToRelabelHistoricalVnpayFinancialRows() throws Exception {
        Flyway v10 = flyway("10");
        v10.clean();
        v10.migrate();

        try (Connection connection = POSTGRES.createConnection("");
             var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO customer_profiles (
                        full_name, source
                    ) VALUES (
                        'VNPay migration preflight', 'STAFF_CREATED'
                    )
                    """);
            statement.executeUpdate("""
                    INSERT INTO reservations (
                        check_in, check_out, discount_amount, guest_count,
                        late_checkout_fee, reservation_code, status, tax_amount,
                        total_amount, required_initial_payment, customer_profile_id,
                        cancellation_fee, refundable_amount,
                        early_checkout_adjustment, checkout_additional_fee
                    ) VALUES (
                        CURRENT_TIMESTAMP, CURRENT_TIMESTAMP + INTERVAL '1 day',
                        0, 1, 0, 'RES-VNPAY-MIGRATION', 'PENDING', 0,
                        100000, 50000,
                        (SELECT id FROM customer_profiles
                         WHERE full_name = 'VNPay migration preflight'),
                        0, 100000, 0, 0
                    )
                    """);
            statement.executeUpdate("""
                    INSERT INTO payment_transactions (
                        id, amount, currency, provider, status, txn_ref,
                        reservation_id, purpose, version
                    )
                    SELECT
                        'pay-vnpay-migration', 100000, 'VND', 'VNPAY',
                        'SUCCESS', 'VNPAY-MIGRATION-REF', id,
                        'DEPOSIT', 0
                    FROM reservations
                    WHERE reservation_code = 'RES-VNPAY-MIGRATION'
                    """);
        }

        Flyway latest = flyway();
        assertThatThrownBy(latest::migrate)
                .hasMessageContaining("V11 cannot remove VNPay")
                .hasMessageContaining("payment_transactions");

        try (Connection connection = POSTGRES.createConnection("");
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT provider
                     FROM payment_transactions
                     WHERE id = 'pay-vnpay-migration'
                     """);
             ResultSet resultSet = statement.executeQuery()) {
            assertThat(resultSet.next()).isTrue();
            assertThat(resultSet.getString("provider")).isEqualTo("VNPAY");
        }
    }

    @Test
    void upgradeIndexesOnlyUnresolvedConflictingRefundRevisions() throws Exception {
        var previous = flyway("47.11");
        previous.clean();
        previous.migrate();
        try (var connection = POSTGRES.createConnection(""); var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO payment_provider_events
                        (id,provider,provider_event_id,dedup_key,status,payload_hash,compact_payload_hash,
                         amount,transfer_type,payment_code,last_error)
                    SELECT name,'SEPAY',name,name,state,repeat('a',64),repeat('b',64),
                           35000,direction,'RF1234567890123456',reason
                    FROM (VALUES
                        ('conflict','REVIEW_REQUIRED','out','SEPAY_RECEIPT_CONFLICT'),
                        ('known','REVIEW_REQUIRED','out','SEPAY_RECEIPT_CONFLICT'),
                        ('inbound','REVIEW_REQUIRED','in','SEPAY_RECEIPT_CONFLICT'),
                        ('partial','REVIEW_REQUIRED','out','SEPAY_INVALID_WEBHOOK'),
                        ('paid','PROCESSED','out','SEPAY_RECEIPT_CONFLICT')
                    ) AS v(name,state,direction,reason)
                    """);
            statement.executeUpdate("INSERT INTO sepay_disputed_refunds VALUES ('known','RF1234567890123456')");
            flyway().migrate();
            try (var row = statement.executeQuery("""
                    SELECT string_agg(event_id, ',' ORDER BY event_id) FROM sepay_disputed_refunds
                    WHERE refund_code='RF1234567890123456'
                    """)) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("conflict,known");
            }
        }
    }

    @Test
    void upgradeDoesNotCertifyHistoricalProviderAmounts() throws Exception {
        var previous = flyway("47.9");
        previous.clean();
        previous.migrate();
        try (var connection = POSTGRES.createConnection(""); var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO payment_provider_events
                    (id,provider,provider_event_id,dedup_key,status,payload_hash,amount,transfer_type)
                    VALUES ('old-in','SEPAY','1234','old-key','PROCESSING',repeat('a',64),50000,'in')
                    """);
            flyway().migrate();
            try (var row = statement.executeQuery("""
                    SELECT amount, status, payload_hash, verified_receipt_hash, compact_payload_hash
                    FROM payment_provider_events WHERE id='old-in'
                    """)) {
                assertThat(row.next()).isTrue();
                assertThat(row.getLong(1)).isEqualTo(50000L);
                assertThat(row.getString(2)).isEqualTo("PROCESSING");
                assertThat(row.getString(3)).isEqualTo("a".repeat(64));
                assertThat(row.getString(4)).isNull();
                assertThat(row.getString(5)).isNull();
            }
        }
    }

    @Test
    void upgradePreservesHistoryAndFitsEveryAuditAction() throws Exception {
        var previous = flyway("47.8");
        previous.clean();
        previous.migrate();
        try (var connection = POSTGRES.createConnection("");
             var insert = connection.prepareStatement("""
                     INSERT INTO reservation_audit_logs
                     (action, action_code, actor_name, actor_role, details, occurred_at_utc)
                     VALUES (?, ?, 'test', 'SYSTEM', 'same history', CURRENT_TIMESTAMP)
                     """)) {
            insert.setString(1, "CANCEL");
            insert.setString(2, "CANCEL");
            insert.executeUpdate();
            var automatic = com.hotel.backend.constant.ReservationAuditAction
                    .CHECKOUT_RECONCILIATION_RESOLVED_AUTOMATICALLY.name();
            insert.setString(1, automatic);
            insert.setString(2, automatic);
            assertThatThrownBy(insert::executeUpdate).isInstanceOf(SQLException.class)
                    .hasMessageContaining("character varying(40)");
            flyway().migrate();
            var actions = com.hotel.backend.constant.ReservationAuditAction.values();
            for (var action : actions) {
                insert.setString(1, action.name());
                insert.setString(2, action.name());
                insert.executeUpdate();
            }
            try (var rows = connection.createStatement().executeQuery(
                    "SELECT count(*) FROM reservation_audit_logs WHERE action = action_code AND details = 'same history'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(actions.length + 1);
            }
        }
    }

    @Test
    void auditTrailRejectsUpdateDeleteAndTruncate() throws Exception {
        Flyway flyway = flyway();
        flyway.clean();
        flyway.migrate();

        long auditId;
        try (Connection connection = POSTGRES.createConnection("");
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO reservation_audit_logs (
                         action, action_code, actor_name, actor_role, details,
                         occurred_at_utc
                     ) VALUES ('CANCEL', 'CANCEL', 'test-admin', 'ADMIN',
                         'immutable evidence', CURRENT_TIMESTAMP)
                     RETURNING id
                     """)) {
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                auditId = resultSet.getLong(1);
            }
        }

        assertThatThrownBy(() -> executeAuditMutation(
                "UPDATE reservation_audit_logs SET details = 'tampered' WHERE id = " + auditId))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> executeAuditMutation(
                "DELETE FROM reservation_audit_logs WHERE id = " + auditId))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> executeAuditMutation("TRUNCATE reservation_audit_logs CASCADE"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("append-only");

        try (Connection connection = POSTGRES.createConnection("");
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT details FROM reservation_audit_logs WHERE id = ?")) {
            statement.setLong(1, auditId);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                assertThat(resultSet.getString(1)).isEqualTo("immutable evidence");
            }
        }
    }

    @Test
    void pricingSnapshotsRejectUpdateDeleteAndTruncate() throws Exception {
        Flyway flyway = flyway();
        flyway.clean();
        flyway.migrate();

        long snapshotId;
        try (Connection connection = POSTGRES.createConnection("");
             PreparedStatement statement = connection.prepareStatement("""
                     WITH room_type AS (
                         INSERT INTO room_types (code, type_name, max_guests)
                         VALUES ('SNAPSHOT_TEST', 'Snapshot test', 2)
                         RETURNING id
                     ),
                     customer AS (
                         INSERT INTO customer_profiles (full_name, source)
                         VALUES ('Pricing snapshot guest', 'STAFF_CREATED')
                         RETURNING id
                     ),
                     reservation AS (
                         INSERT INTO reservations (
                             check_in, check_out, discount_amount, guest_count,
                             late_checkout_fee, reservation_code, status, tax_amount,
                             total_amount, required_initial_payment, customer_profile_id,
                             cancellation_fee, refundable_amount,
                             early_checkout_adjustment, checkout_additional_fee,
                             pricing_version
                         )
                         SELECT
                             TIMESTAMP '2026-07-28 20:00:00',
                             TIMESTAMP '2026-07-29 08:00:00',
                             0, 1, 0, 'RES-PRICING-SNAPSHOT', 'PENDING', 0,
                             170000, 85000, customer.id, 0, 170000, 0, 0,
                             'MOTEL_PACKAGE_V2'
                         FROM customer
                         RETURNING id
                     ),
                     reservation_line AS (
                         INSERT INTO reservation_room_types (
                             reservation_id, room_type_id, quantity,
                             room_price, subtotal, line_guest_count,
                             minimum_committed_room_charge, max_package_reached
                         )
                         SELECT reservation.id, room_type.id, 1,
                                170000, 170000, 1, 170000, 'OVERNIGHT'
                         FROM reservation, room_type
                         RETURNING id
                     ),
                     profile AS (
                         INSERT INTO room_rate_profiles (
                             room_type_id, stay_policy_version_id, profile_version,
                             included_guests, first_block_minutes, first_block_price,
                             extra_unit_minutes, extra_unit_price, overnight_price,
                             daily_price, extra_guest_price, extra_guest_billing_mode,
                             effective_from_utc, active, created_at_utc
                         )
                         SELECT room_type.id, policy.id, 1, 1, 120, 70000,
                                60, 20000, 170000, 300000, 50000,
                                'PER_PACKAGE_CYCLE',
                                TIMESTAMPTZ '2026-07-27 00:00:00+00', true,
                                TIMESTAMPTZ '2026-07-27 00:00:00+00'
                         FROM room_type
                         CROSS JOIN stay_policy_versions policy
                         WHERE policy.policy_code = 'DEFAULT_MOTEL_POLICY'
                           AND policy.policy_version = 1
                         RETURNING id, stay_policy_version_id
                     )
                     INSERT INTO reservation_rate_snapshots (
                         reservation_room_type_id, snapshot_sequence, snapshot_stage,
                         stay_policy_version_id, rate_profile_id,
                         pricing_algorithm_version, committed_check_in,
                         committed_check_out, stay_classification, initial_package,
                         applied_package, max_package_reached, transition_reason,
                         included_guests, max_guests_snapshot, line_guest_count,
                         room_quantity, extra_guest_count, first_block_minutes,
                         first_block_price, extra_unit_minutes, extra_unit_price,
                         grace_minutes, overnight_price, overnight_included_checkout,
                         daily_price, daily_duration_minutes, full_days,
                         remainder_minutes, charged_extra_units,
                         minimum_committed_room_charge, final_room_charge,
                         extra_guest_charge, allocated_service_charge,
                         adjustment_amount, breakdown_json, snapshot_hash,
                         created_at_utc
                     )
                     SELECT
                         reservation_line.id, 1, 'COMMITMENT',
                         profile.stay_policy_version_id, profile.id,
                         'MOTEL_PACKAGE_V2',
                         TIMESTAMP '2026-07-28 20:00:00',
                         TIMESTAMP '2026-07-29 08:00:00',
                         'NIGHT_STAY', 'OVERNIGHT', 'OVERNIGHT', 'OVERNIGHT',
                         'INITIAL_QUOTE', 1, 2, 1, 1, 0, 120, 70000,
                         60, 20000, 15, 170000,
                         TIMESTAMP '2026-07-29 08:00:00',
                         300000, 1440, 0, 720, 0, 170000, 170000,
                         0, 0, 0, '{"roomCharge":170000}'::jsonb,
                         repeat('a', 64), TIMESTAMPTZ '2026-07-27 00:00:00+00'
                     FROM reservation_line, profile
                     RETURNING id
                     """)) {
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                snapshotId = resultSet.getLong(1);
            }
        }

        assertThatThrownBy(() -> executeSql("""
                UPDATE reservation_rate_snapshots
                SET final_room_charge = 1
                WHERE id = %d
                """.formatted(snapshotId)))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> executeSql(
                "DELETE FROM reservation_rate_snapshots WHERE id = " + snapshotId))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> executeSql(
                "TRUNCATE reservation_rate_snapshots"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("append-only");
    }

    private void executeAuditMutation(String sql) throws SQLException {
        try (Connection connection = POSTGRES.createConnection("");
             var statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    @Test
    void postCutoverFinalizationReseedsImportedIdentityValues() throws Exception {
        Flyway flyway = flyway();
        flyway.clean();
        flyway.migrate();

        try (Connection connection = POSTGRES.createConnection("")) {
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO room_types (id, code, type_name, max_guests)
                    VALUES (?, ?, ?, ?)
                    """)) {
                statement.setLong(1, 900_000L);
                statement.setString(2, "IMPORTED_LEGACY");
                statement.setString(3, "Imported legacy room type");
                statement.setInt(4, 2);
                statement.executeUpdate();
            }

            String finalizationSql = Files.readString(
                    Path.of("db", "postgres", "post-cutover-finalize.sql"),
                    StandardCharsets.UTF_8);
            try (var statement = connection.createStatement()) {
                statement.execute(finalizationSql);
            }

            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO room_types (code, type_name, max_guests)
                    VALUES (?, ?, ?)
                    RETURNING id
                    """)) {
                statement.setString(1, "FIRST_POSTGRES");
                statement.setString(2, "First PostgreSQL-created room type");
                statement.setInt(3, 2);
                try (ResultSet resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    assertThat(resultSet.getLong(1)).isEqualTo(900_001L);
                }
            }
        }
    }

    @Test
    void usernameMigrationRemediatesLegacyCollisionsAndEnforcesCaseInsensitiveUniqueness()
            throws Exception {
        Flyway v28 = flyway("28");
        v28.clean();
        v28.migrate();

        long customerId;
        long adminId;
        long blankUsernameId;
        try (Connection connection = POSTGRES.createConnection("")) {
            customerId = insertMigrationUser(
                    connection,
                    "legacy-customer@example.com",
                    "Legacy customer",
                    "CUSTOMER",
                    "ACTIVE",
                    " SharedLogin ");
            adminId = insertMigrationUser(
                    connection,
                    "legacy-admin@example.com",
                    "Legacy admin",
                    "ADMIN",
                    "ACTIVE",
                    "sharedlogin");
            blankUsernameId = insertMigrationUser(
                    connection,
                    "legacy-blank@example.com",
                    "Legacy blank",
                    "CUSTOMER",
                    "ACTIVE",
                    "   ");
        }

        Flyway latest = flyway();
        latest.migrate();

        try (Connection connection = POSTGRES.createConnection("")) {
            assertThat(queryUsername(connection, adminId)).isEqualTo("sharedlogin");
            assertThat(queryUsername(connection, customerId))
                    .startsWith("SharedLogin__legacy_" + customerId);
            assertThat(queryUsername(connection, blankUsernameId))
                    .startsWith("user__legacy_" + blankUsernameId);

            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT count(*)
                    FROM reservation_audit_logs
                    WHERE action_code = 'USERNAME_CONFLICT_REMEDIATED'
                      AND target_type = 'USER'
                      AND target_id IN (?, ?)
                    """)) {
                statement.setString(1, String.valueOf(customerId));
                statement.setString(2, String.valueOf(blankUsernameId));
                try (ResultSet resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    assertThat(resultSet.getLong(1)).isEqualTo(2L);
                }
            }
        }

        assertThatThrownBy(() -> executeSql("""
                INSERT INTO users(email, email_verified, full_name, status, type, username)
                VALUES ('duplicate-case@example.com', TRUE, 'Duplicate case',
                        'ACTIVE', 'CUSTOMER', 'SharedLogin')
                """))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("uk_users_username_case_insensitive");

        assertThatThrownBy(() -> executeSql("""
                INSERT INTO users(email, email_verified, full_name, status, type, username)
                VALUES ('padded-username@example.com', TRUE, 'Padded username',
                        'ACTIVE', 'CUSTOMER', ' padded-login ')
                """))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("chk_users_username_not_blank_and_trimmed");
    }

    @Test
    void dynamicDailyShiftMigrationBackfillsOnlyConfiguredOrReferencedSlots()
            throws Exception {
        Flyway v33 = flyway("33");
        v33.clean();
        v33.migrate();

        LocalDate configuredDate = LocalDate.of(2026, 8, 11);
        LocalDate referencedDate = LocalDate.of(2026, 8, 12);
        LocalDate unopenedDate = LocalDate.of(2026, 8, 13);
        long adminId;
        long staffId;
        long templateId;
        try (Connection connection = POSTGRES.createConnection("")) {
            adminId = insertMigrationUser(
                    connection,
                    "daily-shift-admin@example.com",
                    "Daily shift admin",
                    "ADMIN",
                    "ACTIVE",
                    "daily-shift-admin");
            staffId = insertMigrationUser(
                    connection,
                    "daily-shift-staff@example.com",
                    "Daily shift staff",
                    "STAFF",
                    "ACTIVE",
                    "daily-shift-staff");
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT id FROM work_shift_templates WHERE code = 'SANG'")) {
                try (ResultSet resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    templateId = resultSet.getLong(1);
                }
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO work_shift_requirements(
                        shift_template_id, work_date, required_staff, note, updated_by)
                    VALUES (?, ?, 0, 'Legacy requirement', ?)
                    """)) {
                statement.setLong(1, templateId);
                statement.setObject(2, configuredDate);
                statement.setLong(3, adminId);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO work_schedule_assignments(
                        employee_id, employee_name_snapshot, shift_template_id,
                        shift_code_snapshot, shift_name_snapshot, shift_color_snapshot,
                        check_in_early_minutes_snapshot, late_tolerance_minutes_snapshot,
                        work_date, scheduled_start_utc, scheduled_end_utc,
                        status, created_by)
                    VALUES (?, 'Daily shift staff', ?, 'SANG', 'Ca sáng', '#B8944F',
                            30, 15, ?, '2026-08-11 23:00:00+00',
                            '2026-08-12 07:00:00+00', 'SCHEDULED', ?)
                    """)) {
                statement.setLong(1, staffId);
                statement.setLong(2, templateId);
                statement.setObject(3, referencedDate);
                statement.setLong(4, adminId);
                statement.executeUpdate();
            }
        }

        Flyway latest = flyway();
        latest.migrate();

        try (Connection connection = POSTGRES.createConnection("");
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT work_date, required_staff, status,
                            shift_code_snapshot, shift_name_snapshot,
                            registration_open, assignment_policy_snapshot
                     FROM work_shift_requirements
                     WHERE shift_template_id = ?
                       AND work_date BETWEEN ? AND ?
                     ORDER BY work_date
                     """)) {
            statement.setLong(1, templateId);
            statement.setObject(2, configuredDate);
            statement.setObject(3, unopenedDate);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                assertThat(resultSet.getObject("work_date", LocalDate.class))
                        .isEqualTo(configuredDate);
                assertThat(resultSet.getInt("required_staff")).isEqualTo(1);
                assertThat(resultSet.getString("status")).isEqualTo("OPEN");
                assertThat(resultSet.getString("shift_code_snapshot")).isEqualTo("SANG");
                assertThat(resultSet.getString("shift_name_snapshot")).isEqualTo("Ca sáng");
                assertThat(resultSet.getBoolean("registration_open")).isTrue();
                assertThat(resultSet.getString("assignment_policy_snapshot"))
                        .isEqualTo("MANUAL_APPROVAL");

                assertThat(resultSet.next()).isTrue();
                assertThat(resultSet.getObject("work_date", LocalDate.class))
                        .isEqualTo(referencedDate);
                assertThat(resultSet.getInt("required_staff")).isEqualTo(1);

                // A template alone must not create three implicit shifts on every day.
                assertThat(resultSet.next()).isFalse();
            }
        }
    }

    private long insertMigrationUser(
            Connection connection,
            String email,
            String fullName,
            String type,
            String status,
            String username) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO users(email, email_verified, full_name, status, type, username)
                VALUES (?, TRUE, ?, ?, ?, ?)
                RETURNING id
                """)) {
            statement.setString(1, email);
            statement.setString(2, fullName);
            statement.setString(3, status);
            statement.setString(4, type);
            statement.setString(5, username);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                return resultSet.getLong(1);
            }
        }
    }

    private String queryUsername(Connection connection, long userId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT username FROM users WHERE id = ?")) {
            statement.setLong(1, userId);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                return resultSet.getString(1);
            }
        }
    }

    @Test
    void v40PreservesPendingAndSentButQuarantinesLegacyUncertainAttempts() throws Exception {
        Flyway previous = flyway("39");
        previous.clean();
        previous.migrate();
        try (Connection connection = POSTGRES.createConnection(""); var statement = connection.createStatement()) {
            statement.execute("""
                    WITH audit AS (
                        INSERT INTO reservation_audit_logs (action, action_code, actor_name, actor_role, details, occurred_at_utc)
                        VALUES ('CANCEL', 'CANCEL', 'test', 'ADMIN', 'email migration', CURRENT_TIMESTAMP) RETURNING id
                    )
                    INSERT INTO audit_notification_outbox (audit_log_id, notification_type, recipient_email, status, payload_json)
                    SELECT audit.id, 'HIGH_RISK_AUDIT', s.status || '@example.test', s.status, '{}'::jsonb
                    FROM audit CROSS JOIN (VALUES ('PENDING'), ('SENT'), ('FAILED'), ('PROCESSING')) s(status)
                    """);
        }
        flyway().migrate();
        try (Connection connection = POSTGRES.createConnection(""); var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("SELECT recipient_email, status, acceptance_uncertain FROM audit_notification_outbox")) {
                int count = 0;
                while (rows.next()) {
                    String before = rows.getString(1).split("@")[0];
                    boolean uncertain = before.equals("FAILED") || before.equals("PROCESSING");
                    assertThat(rows.getString(2)).isEqualTo(uncertain ? "REVIEW_REQUIRED" : before);
                    assertThat(rows.getBoolean(3)).isEqualTo(uncertain);
                    count++;
                }
                assertThat(count).isEqualTo(4);
            }
            assertThatThrownBy(() -> statement.execute("""
                    INSERT INTO audit_notification_outbox (notification_type, recipient_email, payload_json)
                    VALUES ('BOOKING_CONFIRMATION', 'guest@example.test', '{}'::jsonb)
                    """)).isInstanceOf(SQLException.class).hasMessageContaining("chk_email_origin");
            assertColumn(connection, "audit_notification_outbox", "encrypted_message");
            assertColumn(connection, "audit_notification_outbox", "provider_message_id");
        }
        assertHibernateSchemaValidation();
    }

    @Test
    void historicalCancellationUpgradesThroughRecipientHistoryAndRecoveryWithoutFinancialChanges() throws Exception {
        var old = flyway("40");
        old.clean();
        old.migrate();
        try (var c = POSTGRES.createConnection(""); var sql = c.createStatement()) {
            sql.executeUpdate("""
                    INSERT INTO customer_profiles(id, full_name, source) VALUES (9071, 'QA upgrade', 'STAFF_CREATED');
                    INSERT INTO room_types(id,code,type_name,max_guests) VALUES (9071,'QAUP','QA upgrade',2);
                    INSERT INTO reservations(id, reservation_code, check_in, check_out, status, discount_amount,
                        late_checkout_fee,tax_amount,total_amount,required_initial_payment,customer_profile_id,cancellation_fee,
                        refundable_amount,early_checkout_adjustment,checkout_additional_fee,guest_count,cancellation_reason_code)
                    VALUES (9071,'RES-QA-UP',CURRENT_TIMESTAMP + interval '4 days',CURRENT_TIMESTAMP + interval '5 days',
                        'CONFIRMED',0,0,0,70000,35000,9071,0,35000,0,0,1,'REFUND_PENDING:STAFF_CANCELLED');
                    INSERT INTO reservation_room_types(id,reservation_id,room_type_id,quantity,room_price,subtotal,line_guest_count)
                        VALUES (9071,9071,9071,1,70000,70000,1);
                    INSERT INTO room_holds(reservation_room_type_id,status,expires_at)
                        VALUES (9071,'CONVERTED',CURRENT_TIMESTAMP + interval '1 day');
                    INSERT INTO payment_transactions(id,reservation_id,amount,accepted_amount,received_amount,
                        currency,provider,status,txn_ref) VALUES ('qa-pay',9071,35000,35000,35000,'VND','SEPAY','SUCCESS','qa-pay-ref');
                    INSERT INTO payment_refunds(id,reservation_id,payment_transaction_id,provider,channel,status,
                        amount,requested_amount,request_id,refund_code,source_type,source_key,manual_fallback_opened_at_utc)
                        VALUES ('qa-ref',9071,'qa-pay','SEPAY','MANUAL_BANK_TRANSFER','REQUESTED',35000,35000,
                        'QAUPREQ','RFQAUP','ACCEPTED_ALLOCATION','reservation-cancellation:9071:qa-pay',CURRENT_TIMESTAMP);
                    INSERT INTO refund_recipients(id,reservation_id,payment_refund_id,method,bank_code,bank_name,account_number_ciphertext,
                        account_number_last4,account_holder_ciphertext,encryption_key_version,status,provided_by,provided_at)
                        VALUES ('old-recipient',9071,'qa-ref','BANK_ACCOUNT','VCB','QA','encrypted-test','1234',
                                'encrypted-holder','v1','SUBMITTED','qa',CURRENT_TIMESTAMP);
                    UPDATE payment_refunds SET recipient_id='old-recipient' WHERE id='qa-ref';
                    INSERT INTO audit_notification_outbox(reservation_id,notification_type,recipient_email,status,payload_json)
                        VALUES (9071,'BOOKING_CONFIRMATION','qa@example.test','SENT','{}');
                    """);
        }
        flyway("43").migrate();
        try (var c = POSTGRES.createConnection(""); var sql = c.createStatement()) {
            sql.executeUpdate("""
                    INSERT INTO refund_recipients(id,reservation_id,payment_refund_id,method,bank_code,bank_name,account_number_ciphertext,
                        account_number_last4,account_holder_ciphertext,encryption_key_version,status,provided_by,provided_at)
                        SELECT 'new-recipient',reservation_id,payment_refund_id,method,bank_code,bank_name,'new-encrypted','5678',
                               account_holder_ciphertext,encryption_key_version,status,provided_by,provided_at FROM refund_recipients;
                    UPDATE payment_refunds SET recipient_id='new-recipient' WHERE id='qa-ref';
                    """);
        }
        flyway("44").migrate();
        try (var c = POSTGRES.createConnection("")) {
            assertScalar(c, "select count(*) from reservation_cancellations", "0");
            assertScalar(c, "select business_key from audit_notification_outbox where reservation_id=9071", "booking:9071");
        }
        flyway("45").migrate();
        flyway("46").migrate();
        flyway().migrate();
        flyway().validate();
        try (var c = POSTGRES.createConnection("")) {
            assertScalar(c, "select count(*) from refund_recipients where payment_refund_id='qa-ref'", "2");
            assertScalar(c, "select count(*) from payment_refunds where reservation_id=9071", "1");
            assertScalar(c, "select recipient_id from payment_refunds where id='qa-ref'", "new-recipient");
            assertScalar(c, "select count(*) from payment_refunds where id='qa-ref' and recipient_contact_paused = false", "1");
            assertScalar(c, "select count(*) from payment_refunds where id='qa-ref' and recipient_correction_requested_at is null and recipient_qr_version is null", "1");
            assertScalar(c, "select status from room_holds where reservation_room_type_id=9071", "CONVERTED");
            assertScalar(c, "select accepted_amount from payment_transactions where id='qa-pay'", "35000");
            assertScalar(c, "select amount from payment_refunds where id='qa-ref' and actual_refund_amount is null and payout_reconciliation_required", "35000");
            assertScalar(c, "select status from audit_notification_outbox where reservation_id=9071", "SENT");
        }
    }

    @Test
    void v47CashHandoverHoldsOnlyTheMatchingDrawerWithoutGuessingTheOwner() throws Exception {
        var old = flyway("47");
        old.clean();
        old.migrate();
        try (var c = POSTGRES.createConnection(""); var sql = c.createStatement()) {
            sql.executeUpdate("""
                    INSERT INTO users(id,email,email_verified,full_name,status,type,username) VALUES
                        (9072,'drawer@example.test',true,'QA cashier','ACTIVE','STAFF','qa-drawer');
                    INSERT INTO cashier_shifts(id,shift_code,business_date,status,opened_by,opened_by_name,
                        opened_by_role,opened_at_utc,opening_cash_amount) VALUES
                        (9072,'QA-CS',CURRENT_DATE,'OPEN',9072,'QA cashier','STAFF',now() - interval '1 hour',0);
                    INSERT INTO customer_profiles(id, full_name, source) VALUES (9072, 'QA drawer', 'STAFF_CREATED');
                    INSERT INTO reservations(id, reservation_code, check_in, check_out, status, discount_amount,
                        late_checkout_fee,tax_amount,total_amount,required_initial_payment,customer_profile_id,cancellation_fee,
                        refundable_amount,early_checkout_adjustment,checkout_additional_fee,guest_count)
                    VALUES (9072,'RES-QA-CS',now() - interval '1 day',now() + interval '1 day',
                        'CHECKED_IN',0,0,0,70000,35000,9072,0,35000,0,0,1);
                    INSERT INTO payment_transactions(id,reservation_id,amount,accepted_amount,received_amount,
                        currency,provider,status,txn_ref) VALUES ('qa-cs',9072,70000,70000,70000,'VND','CASH','SUCCESS','qa-cs');
                    INSERT INTO payment_refunds(id,reservation_id,payment_transaction_id,provider,channel,status,
                        amount,requested_amount,request_id,refund_code,source_type,source_key,payout_started_at,payout_started_by)
                        VALUES ('qa-active',9072,'qa-cs','CASH','CASH_AT_COUNTER','REQUESTED',35000,35000,
                        'QA-A','RFQAA','ACCEPTED_ALLOCATION','qa-active',now(),'qa-drawer'),
                        ('qa-earlier',9072,'qa-cs','CASH','CASH_AT_COUNTER','REQUESTED',35000,35000,
                        'QA-B','RFQAB','ACCEPTED_ALLOCATION','qa-earlier',now() - interval '2 hours','qa-drawer');
                    """);
        }
        flyway().migrate();
        flyway().validate();
        try (var c = POSTGRES.createConnection("")) {
            assertScalar(c, "select cash_claim_shift_id from payment_refunds where id='qa-active'", "9072");
            assertScalar(c, "select count(*) from payment_refunds where id='qa-earlier' and cash_claim_shift_id is null", "1");
            assertScalar(c, "select sum(amount) from payment_refunds where reservation_id=9072 and cash_claim_user_id is null"
                    + " and actual_refund_amount is null and status='REQUESTED'", "70000");
            assertScalar(c, "select count(*) from cash_movements where cashier_shift_id=9072", "0");
        }
    }

    private Flyway flyway() {
        return flyway(null);
    }

    private Flyway flyway(String target) {
        var configuration = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration-postgres")
                .cleanDisabled(false)
                .baselineOnMigrate(false);
        if (target != null) configuration.target(target);
        return configuration.load();
    }

    private void assertHibernateSchemaValidation() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());

        LocalContainerEntityManagerFactoryBean entityManagerFactory =
                new LocalContainerEntityManagerFactoryBean();
        entityManagerFactory.setDataSource(dataSource);
        entityManagerFactory.setPackagesToScan("com.hotel.backend.entity");
        entityManagerFactory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());

        Properties properties = new Properties();
        properties.setProperty("hibernate.hbm2ddl.auto", "validate");
        properties.setProperty("hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect");
        properties.setProperty("hibernate.jdbc.time_zone", "UTC");
        properties.setProperty(
                "hibernate.physical_naming_strategy",
                "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy");
        entityManagerFactory.setJpaProperties(properties);

        try {
            entityManagerFactory.afterPropertiesSet();
            EntityManager entityManager = entityManagerFactory.getObject().createEntityManager();
            try {
                entityManager.getTransaction().begin();
                StayPolicyVersion policy = entityManager.createQuery("""
                        select p from StayPolicyVersion p
                        where p.policyCode = 'DEFAULT_MOTEL_POLICY'
                          and p.active = true and p.effectiveToUtc is null
                        """, StayPolicyVersion.class).getSingleResult();
                assertThat(policy.getOvernightRefundLockTime()).isEqualTo(LocalTime.of(23, 0));
                assertThat(policy.getOvernightHardCheckoutTime()).isEqualTo(LocalTime.of(10, 0));

                WorkShiftTemplate morningShift = entityManager.createQuery(
                                "select template from WorkShiftTemplate template where template.code = :code",
                                WorkShiftTemplate.class)
                        .setParameter("code", "SANG")
                        .getSingleResult();
                assertThat(morningShift.getStartTime()).isEqualTo(LocalTime.of(7, 0));
                assertThat(morningShift.getEndTime()).isEqualTo(LocalTime.of(12, 0));

                // Check the raw TIME values too. Opposite conversions on write and read can cancel out.
                LocalTime start = LocalTime.of(23, 59, 59, 123_456_000);
                morningShift.setStartTime(start);
                morningShift.setEndTime(LocalTime.MIDNIGHT);
                entityManager.flush();
                entityManager.clear();
                assertThat(entityManager.createNativeQuery("""
                        select start_time = time '23:59:59.123456' and end_time = time '00:00:00'
                        from work_shift_templates where code = 'SANG'
                        """).getSingleResult()).isEqualTo(true);
                WorkShiftTemplate reloaded = entityManager.find(WorkShiftTemplate.class, morningShift.getId());
                assertThat(reloaded.getStartTime()).isEqualTo(start);
                assertThat(reloaded.getEndTime()).isEqualTo(LocalTime.MIDNIGHT);
            } finally {
                if (entityManager.getTransaction().isActive()) {
                    entityManager.getTransaction().rollback();
                }
                entityManager.close();
            }
        } finally {
            entityManagerFactory.destroy();
        }
    }

    private void assertCanonicalFixedWidthMappings() throws NoSuchFieldException {
        assertColumnDefinition(IdempotencyRequest.class, "requestHash", "CHAR(64)");
        assertColumnDefinition(PricingQuote.class, "requestHash", "CHAR(64)");
        assertColumnDefinition(PricingQuote.class, "quoteHash", "CHAR(64)");
        assertColumnDefinition(ReservationInvoice.class, "currency", "CHAR(3)");
        assertColumnDefinition(ReservationInvoice.class, "snapshotHash", "CHAR(64)");
    }

    private void assertTableExists(Connection connection, String tableName) throws SQLException {
        String sql = """
                SELECT 1 FROM information_schema.tables
                WHERE table_schema = 'public' AND table_name = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tableName);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).as("table %s exists", tableName).isTrue();
            }
        }
    }

    private void assertColumn(Connection connection, String tableName, String columnName)
            throws SQLException {
        String sql = """
                SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tableName);
            statement.setString(2, columnName);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next())
                        .as("column %s.%s exists", tableName, columnName)
                        .isTrue();
            }
        }
    }

    private void assertColumnAbsent(Connection connection, String tableName, String columnName)
            throws SQLException {
        String sql = """
                SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tableName);
            statement.setString(2, columnName);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next())
                        .as("column %s.%s is absent", tableName, columnName)
                        .isFalse();
            }
        }
    }

    private void assertColumnType(Connection connection, String tableName, String columnName,
                                  String expectedType, Integer expectedLength) throws SQLException {
        String sql = """
                SELECT data_type, character_maximum_length
                FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tableName);
            statement.setString(2, columnName);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).as("column %s.%s exists", tableName, columnName).isTrue();
                assertThat(resultSet.getString("data_type")).isEqualToIgnoringCase(expectedType);
                if (expectedLength != null) {
                    assertThat(resultSet.getInt("character_maximum_length")).isEqualTo(expectedLength);
                }
            }
        }
    }

    private void assertColumnDefault(Connection connection, String tableName, String columnName,
                                     String expectedDefault) throws SQLException {
        String sql = """
                SELECT column_default
                FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tableName);
            statement.setString(2, columnName);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).as("column %s.%s exists", tableName, columnName).isTrue();
                assertThat(resultSet.getString("column_default"))
                        .isEqualToIgnoringCase(expectedDefault);
            }
        }
    }

    private void assertIdentityColumn(Connection connection, String tableName, String columnName)
            throws SQLException {
        String sql = """
                SELECT is_identity FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tableName);
            statement.setString(2, columnName);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                assertThat(resultSet.getString(1)).isEqualTo("YES");
            }
        }
    }

    private void assertIndex(Connection connection, String indexName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM pg_indexes WHERE schemaname = 'public' AND indexname = ?")) {
            statement.setString(1, indexName);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).as("index %s exists", indexName).isTrue();
            }
        }
    }

    private void assertConstraint(Connection connection, String constraintName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM pg_constraint WHERE connamespace = 'public'::regnamespace AND conname = ?")) {
            statement.setString(1, constraintName);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).as("constraint %s exists", constraintName).isTrue();
            }
        }
    }

    private void assertConstraintAbsent(Connection connection, String constraintName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM pg_constraint WHERE connamespace = 'public'::regnamespace AND conname = ?")) {
            statement.setString(1, constraintName);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).as("constraint %s is absent", constraintName).isFalse();
            }
        }
    }

    private void assertColumnDefinition(Class<?> entityClass, String fieldName,
                                        String expectedDefinition) throws NoSuchFieldException {
        Column column = entityClass.getDeclaredField(fieldName).getAnnotation(Column.class);
        assertThat(column)
                .as("@Column exists on %s.%s", entityClass.getSimpleName(), fieldName)
                .isNotNull();
        assertThat(column.columnDefinition()).isEqualToIgnoringCase(expectedDefinition);
    }

    private void executeSql(String sql) throws SQLException {
        try (Connection connection = POSTGRES.createConnection("");
             var statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private String rateWindowInsert(
            long roomTypeId,
            int profileVersion,
            String effectiveFrom,
            String effectiveTo) {
        return """
                INSERT INTO room_rate_profiles (
                    room_type_id, stay_policy_version_id, profile_version,
                    included_guests, first_block_minutes, first_block_price,
                    extra_unit_minutes, extra_unit_price, overnight_price,
                    daily_price, extra_guest_price, extra_guest_billing_mode,
                    effective_from_utc, effective_to_utc, active,
                    created_at_utc
                )
                SELECT %d, policy.id, %d, 1, 120, 70000,
                       60, 20000, 170000, 300000, 50000,
                       'PER_PACKAGE_CYCLE',
                       TIMESTAMPTZ '%s', TIMESTAMPTZ '%s', true,
                       CURRENT_TIMESTAMP
                FROM stay_policy_versions policy
                WHERE policy.policy_code = 'DEFAULT_MOTEL_POLICY'
                  AND policy.active = true
                ORDER BY policy.policy_version DESC
                LIMIT 1
                """.formatted(
                        roomTypeId,
                        profileVersion,
                        effectiveFrom,
                        effectiveTo);
    }

    private void assertScalar(Connection connection, String sql, String expected)
            throws SQLException {
        try (var statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            assertThat(resultSet.next()).isTrue();
            assertThat(resultSet.getString(1)).isEqualTo(expected);
        }
    }

    private void assertActiveRate(
            Connection connection,
            String roomTypeCode,
            String expected) throws SQLException {
        assertScalar(connection, """
                SELECT concat_ws('|', room_type.max_guests,
                        profile.included_guests,
                        profile.first_block_minutes,
                        profile.first_block_price::text,
                        profile.extra_unit_minutes,
                        profile.extra_unit_price::text,
                        profile.overnight_price::text,
                        profile.daily_price::text,
                        profile.extra_guest_price::text)
                FROM room_rate_profiles profile
                JOIN room_types room_type
                  ON room_type.id = profile.room_type_id
                JOIN stay_policy_versions policy
                  ON policy.id = profile.stay_policy_version_id
                WHERE room_type.code = '%s'
                  AND profile.active = true
                  AND profile.effective_to_utc IS NULL
                  AND policy.active = true
                  AND policy.effective_to_utc IS NULL
                """.formatted(roomTypeCode), expected);
    }
}
