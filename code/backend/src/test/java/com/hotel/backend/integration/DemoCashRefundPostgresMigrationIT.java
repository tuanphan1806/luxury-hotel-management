package com.hotel.backend.integration;

import com.hotel.backend.config.DemoScenarioSeedService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "app.seed.demo-scenarios-enabled=true",
        "app.seed.add-on-services-enabled=true"
})
class DemoCashRefundPostgresMigrationIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
    }

    @Test
    void seededHandoverBelongsToThePayingCashierAndCannotBeDuplicated(
            @Autowired DemoScenarioSeedService scenarios, @Autowired JdbcTemplate jdbc) {
        assertThat(scenarios.seed().createdRefunds()).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM payment_refunds r
                JOIN cash_movements m ON m.refund_id = r.id
                JOIN cashier_shifts s ON s.id = m.cashier_shift_id
                JOIN users u ON u.id = s.opened_by
                WHERE r.source_key = 'demo-refund:DEMO-FIN-CANCELLED-CASH'
                  AND r.status = 'SUCCEEDED' AND r.payout_started_at IS NOT NULL
                  AND r.cash_claim_user_id = m.created_by AND r.cash_claim_user_id = u.id
                  AND r.payout_started_by = u.username AND r.cash_claim_shift_id = s.id
                  AND s.status = 'CLOSED' AND m.direction = 'OUT' AND m.movement_type = 'CASH_REFUND'
                  AND m.amount = r.amount AND m.amount = r.actual_refund_amount
                """, Integer.class)).isEqualTo(1);
    }
}
