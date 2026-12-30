package com.hotel.backend.integration;

import com.hotel.backend.constant.CleaningStatus;
import com.hotel.backend.constant.RoomStatus;
import com.hotel.backend.constant.UserStatus;
import com.hotel.backend.constant.UserType;
import com.hotel.backend.entity.User;
import com.hotel.backend.entity.Room;
import com.hotel.backend.entity.RoomType;
import com.hotel.backend.repository.RoomRepository;
import com.hotel.backend.repository.RoomTypeRepository;
import com.hotel.backend.repository.ReservationAuditLogRepository;
import com.hotel.backend.entity.UserToken;
import com.hotel.backend.repository.UserRepository;
import com.hotel.backend.repository.UserTokenRepository;
import com.hotel.backend.constant.TokenType;
import com.hotel.backend.service.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Ma trận quyền tối thiểu của dashboard:
 * ADMIN có toàn quyền; STAFF được thao tác vận hành nhưng management chỉ đọc;
 * CUSTOMER không được truy cập API vận hành.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class AuthorizationMatrixIntegrationTest {

    private static final long MISSING_ROOM_ID = 9_999_999L;

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired UserTokenRepository userTokenRepository;
    @Autowired JwtService jwtService;
    @Autowired RoomRepository rooms;
    @Autowired RoomTypeRepository types;
    @Autowired ReservationAuditLogRepository audits;

    private String adminToken;
    private String staffToken;
    private String customerToken;

    @Test
    void oldCancellationFormCanNoLongerLinkBookings() throws Exception {
        String path = "/api/reservation-operations/1/replacement";
        String body = """
                {"cancellationId":1,"code":"RES-TEST","consent":"Khách đồng ý"}
                """;
        for (String token : List.of(staffToken, adminToken)) {
            mockMvc.perform(post(path).header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isGone())
                    .andExpect(jsonPath("$.message").isNotEmpty());
        }
        mockMvc.perform(post(path).header("Authorization", bearer(customerToken)))
                .andExpect(status().isForbidden());
    }

    @Test
    void onlyAdminCanRevealRefundAccountsOrAskForACorrection() throws Exception {
        String base = "/api/reservation-operations/1";
        for (String path : List.of("/refunds/test/recipient-account", "/recipient-history", "/recipient-history/test")) {
            mockMvc.perform(get(base + path)).andExpect(status().isUnauthorized());
            for (String token : List.of(staffToken, customerToken)) {
                mockMvc.perform(get(base + path).header("Authorization", bearer(token))).andExpect(status().isForbidden());
            }
        }
        mockMvc.perform(get(base + "/recipient-history").header("Authorization", bearer(adminToken)))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
        for (String token : List.of(staffToken, customerToken)) {
            mockMvc.perform(post(base + "/refunds/test/recipient-correction").header("Authorization", bearer(token))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"version\":1,\"confirmedUnpaid\":true}"))
                    .andExpect(status().isForbidden());
        }
    }

    @BeforeEach
    void createUsers() {
        adminToken = tokenFor(createUser(UserType.ADMIN), UserType.ADMIN);
        staffToken = tokenFor(createUser(UserType.STAFF), UserType.STAFF);
        customerToken = tokenFor(createUser(UserType.CUSTOMER), UserType.CUSTOMER);
    }

    @Test
    void onlyAdminCanPauseOrResumeRefundContact() throws Exception {
        String path = "/api/reservation-operations/1/refunds/test/recipient-contact";
        for (boolean paused : List.of(true, false)) {
            String body = "{\"version\":0,\"paused\":" + paused + ",\"reason\":\"Khách chưa phản hồi\"}";
            mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isUnauthorized());
            for (String token : List.of(staffToken, customerToken)) {
                mockMvc.perform(post(path).header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
            }
        }
    }

    @Test
    void fullRoomTypeCatalogRequiresAnAuthenticatedAdmin() throws Exception {
        String catalog = "/api/room-types/admin";
        mockMvc.perform(get(catalog).header("Authorization", bearer(adminToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray());
        for (String token : List.of(staffToken, customerToken)) {
            mockMvc.perform(get(catalog).header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden());
        }
        mockMvc.perform(get(catalog)).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/room-types"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray());
    }

    @Test
    void checkoutDiscountRequiresAnOperatorAndWholeNonNegativeVnd() throws Exception {
        String url = "/api/reservations/check-out/9999999/discount";
        String body = """
                {"discountAmount":20000,"expectedTotalAmount":120000,"reservationVersion":1,"paymentRevision":"test"}
                """;
        mockMvc.perform(patch(url).header("Idempotency-Key", UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isUnauthorized());
        mockMvc.perform(patch(url).header("Authorization", bearer(customerToken)).header("Idempotency-Key", UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
        for (String token : List.of(staffToken, adminToken)) {
            for (String value : List.of("-1", "1.5", "null", "10000000000")) {
                mockMvc.perform(patch(url).header("Authorization", bearer(token)).header("Idempotency-Key", UUID.randomUUID())
                                .contentType(MediaType.APPLICATION_JSON).content(body.replace(":20000,", ":" + value + ",")))
                        .andExpect(status().isBadRequest());
            }
        }
    }

    @Test
    void onlyAdminCanChangeRoomSalesAndRetryWithoutDuplicatingHistory() throws Exception {
        var type = types.save(RoomType.builder().typeName("Sale status test").build());
        var room = rooms.saveAndFlush(Room.builder().roomName("SALE-106").roomType(type).floor(1).build());
        String path = "/api/rooms/" + room.getId() + "/sellable?expectedVersion=" + room.getVersion();
        String body = "{\"sellable\":false,\"reason\":\"Cải tạo tầng 1\"}";
        String key = UUID.randomUUID().toString();
        mockMvc.perform(patch(path).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        for (String token : List.of(staffToken, customerToken)) {
            mockMvc.perform(patch(path).header("Authorization", bearer(token))
                            .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isForbidden());
        }
        long initial = audits.count();
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(patch(path).header("Authorization", bearer(adminToken))
                            .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.sellable").value(false))
                    .andExpect(jsonPath("$.decommissionedAt").isNotEmpty())
                    .andExpect(jsonPath("$.roomName").value("SALE-106"));
        }
        assertEquals(initial + 1, audits.count());
        mockMvc.perform(patch(path).header("Authorization", bearer(adminToken))
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sellable\":true}"))
                .andExpect(status().isConflict());
    }

    @Test
    void housekeepingCleansOnlyExplicitDirtyRoomsOnPlanOnceAcrossFloors() throws Exception {
        var type = types.save(RoomType.builder().typeName("Housekeeping test").build());
        var vacant = rooms.save(Room.builder().roomName("CLEAN-101").floor(1).roomType(type)
                .cleaningStatus(CleaningStatus.DIRTY).build());
        var occupied = rooms.save(Room.builder().roomName("CLEAN-201").floor(2).roomType(type)
                .status(RoomStatus.CHECKED_IN).cleaningStatus(CleaningStatus.DIRTY).build());
        var maintenance = rooms.save(Room.builder().roomName("CLEAN-301").floor(3).roomType(type)
                .status(RoomStatus.MAINTENANCE).cleaningStatus(CleaningStatus.DIRTY).build());
        var suspended = rooms.save(Room.builder().roomName("CLEAN-106").floor(1).roomType(type)
                .sellable(false).decommissionedAt(LocalDateTime.now()).cleaningStatus(CleaningStatus.DIRTY).build());
        var cleaning = rooms.saveAndFlush(Room.builder().roomName("CLEAN-202").floor(2).roomType(type)
                .cleaningStatus(CleaningStatus.IN_PROGRESS).build());
        var path = "/api/rooms/cleaning-status/clean-all";
        var key = UUID.randomUUID().toString();
        var body = """
                {"rooms":[{"id":%d,"version":0},{"id":%d,"version":0},{"id":%d,"version":0}]}
                """.formatted(maintenance.getId(), vacant.getId(), occupied.getId());
        mockMvc.perform(patch(path).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(patch(path).header("Authorization", bearer(customerToken))
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        long initial = audits.count();
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(patch(path).header("Authorization", bearer(staffToken))
                            .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.updatedCount").value(3));
        }
        assertEquals(initial + 3, audits.count());
        for (Room room : List.of(vacant, occupied, maintenance)) {
            assertEquals(CleaningStatus.CLEAN, room.getCleaningStatus());
            assertEquals(1L, room.getVersion());
        }
        assertEquals(RoomStatus.CHECKED_IN, occupied.getStatus());
        assertEquals(RoomStatus.MAINTENANCE, maintenance.getStatus());
        assertEquals(CleaningStatus.IN_PROGRESS, cleaning.getCleaningStatus());
        assertEquals(CleaningStatus.DIRTY, suspended.getCleaningStatus());
    }

    @Test
    void staleHousekeepingSnapshotCannotCleanAnyRoom() throws Exception {
        var type = types.save(RoomType.builder().typeName("Stale housekeeping").build());
        var first = rooms.save(Room.builder().roomName("OLD-101").floor(1).roomType(type)
                .cleaningStatus(CleaningStatus.DIRTY).build());
        var second = rooms.saveAndFlush(Room.builder().roomName("OLD-102").floor(1).roomType(type)
                .cleaningStatus(CleaningStatus.DIRTY).build());
        long initial = audits.count();
        mockMvc.perform(patch("/api/rooms/cleaning-status/clean-all")
                        .header("Authorization", bearer(adminToken))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                            {"rooms":[{"id":%d,"version":0},{"id":%d,"version":99}]}
                            """.formatted(first.getId(), second.getId())))
                .andExpect(status().isConflict());
        assertEquals(initial, audits.count());
        assertEquals(CleaningStatus.DIRTY, first.getCleaningStatus());
        assertEquals(CleaningStatus.DIRTY, second.getCleaningStatus());
    }

    /** STAFF chỉ xem cấu hình phòng, không được xóa phòng thuộc management. */
    @Test
    void staffCannotDeleteRoomButAdminCanReachManagementAction() throws Exception {
        mockMvc.perform(delete("/api/rooms/{id}", MISSING_ROOM_ID)
                        .header("Authorization", bearer(staffToken)))
                .andExpect(status().isForbidden());

        // 404 chứng minh ADMIN đã qua lớp authorization và đi tới service.
        mockMvc.perform(delete("/api/rooms/{id}", MISSING_ROOM_ID)
                        .header("Authorization", bearer(adminToken)))
                .andExpect(status().isNotFound());
    }

    /** STAFF được đổi trạng thái vận hành; CUSTOMER phải bị chặn trước service. */
    @Test
    void staffCanReachOperationalRoomActionButCustomerCannot() throws Exception {
        mockMvc.perform(patch("/api/rooms/{id}/status", MISSING_ROOM_ID)
                        .param("status", "AVAILABLE")
                        .header("Authorization", bearer(staffToken)))
                .andExpect(status().isNotFound());

        mockMvc.perform(patch("/api/rooms/{id}/status", MISSING_ROOM_ID)
                        .param("status", "AVAILABLE")
                        .header("Authorization", bearer(customerToken)))
                .andExpect(status().isForbidden());
    }

    /** Danh sách vận hành phòng dành cho lễ tân, không dành cho customer. */
    @Test
    void staffCanReadOperationalRoomListButCustomerCannot() throws Exception {
        mockMvc.perform(get("/api/rooms")
                        .header("Authorization", bearer(staffToken)))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/rooms")
                        .header("Authorization", bearer(customerToken)))
                .andExpect(status().isForbidden());
    }

    /** Audit detail và audit tổng là dữ liệu giám sát chỉ dành cho ADMIN. */
    @Test
    void auditEndpointsAreAdminOnly() throws Exception {
        for (String token : List.of(staffToken, customerToken)) {
            mockMvc.perform(get("/api/admin/audit-logs")
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/admin/monitoring/summary")
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/reservations/{id}/audit-logs", MISSING_ROOM_ID)
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden());
        }

        mockMvc.perform(get("/api/admin/audit-logs")
                        .header("Authorization", bearer(adminToken)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/admin/monitoring/summary")
                        .header("Authorization", bearer(adminToken)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/reservations/{id}/audit-logs", MISSING_ROOM_ID)
                        .header("Authorization", bearer(adminToken)))
                .andExpect(status().isOk());
    }

    /** Hàng đợi correction là ADMIN-only; STAFF chỉ được tạo request ở route reservation. */
    @Test
    void checkoutExceptionQueueIsAdminOnly() throws Exception {
        mockMvc.perform(get("/api/admin/checkout-reconciliation-requests")
                        .header("Authorization", bearer(staffToken)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/admin/checkout-reconciliation-requests")
                        .header("Authorization", bearer(customerToken)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/admin/checkout-reconciliation-requests")
                        .header("Authorization", bearer(adminToken)))
                .andExpect(status().isOk());
    }

    @Test
    void financialStatisticsAreAdminOnly() throws Exception {
        for (String token : List.of(staffToken, customerToken)) {
            mockMvc.perform(get("/api/admin/statistics/overview")
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/admin/statistics/ledger")
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/admin/statistics/cash-flow")
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/admin/statistics/reservations")
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/admin/statistics/money")
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/admin/statistics/money/reservations")
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/admin/statistics/export")
                            .param("report", "money")
                            .param("from", "2026-07-01")
                            .param("to", "2026-07-31")
                            .param("granularity", "day")
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden());
        }
    }

    /** Khóa ngày và journal kế toán chứa dữ liệu tài chính, chỉ ADMIN được đọc. */
    @Test
    void businessDayAccountingIsAdminOnly() throws Exception {
        String previewUrl = "/api/admin/accounting/business-days/2026-07-27/preview";
        for (String token : List.of(staffToken, customerToken)) {
            mockMvc.perform(get(previewUrl)
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/admin/accounting/journal")
                            .param("businessDate", "2026-07-27")
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden());
        }
        mockMvc.perform(get(previewUrl)
                        .header("Authorization", bearer(adminToken)))
                .andExpect(status().isOk());
    }

    /** Ca thu ngân là vận hành: ADMIN/STAFF được dùng, CUSTOMER bị chặn. */
    @Test
    void cashierShiftEndpointsAreOperatorOnly() throws Exception {
        mockMvc.perform(get("/api/accounting/cashier-shifts/current")
                        .header("Authorization", bearer(staffToken)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/accounting/cashier-shifts/current")
                        .header("Authorization", bearer(adminToken)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/accounting/cashier-shifts/current")
                        .header("Authorization", bearer(customerToken)))
                .andExpect(status().isForbidden());
    }

    /** STAFF phải check-in WorkShiftSession; không được mở ca thu ngân độc lập. */
    @Test
    void staffCannotOpenStandaloneCashierShift() throws Exception {
        mockMvc.perform(post("/api/accounting/cashier-shifts")
                        .header("Authorization", bearer(staffToken))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());
    }

    /** Lịch làm việc tách quyền quản lý ADMIN và điểm danh STAFF. */
    @Test
    void workScheduleEndpointsEnforceRoleBoundaryAndIdempotencyHeader() throws Exception {
        mockMvc.perform(get("/api/work-schedules/assignments")
                        .header("Authorization", bearer(staffToken)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/work-schedules/assignments")
                        .header("Authorization", bearer(customerToken)))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/work-schedules/current")
                        .header("Authorization", bearer(staffToken)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/work-schedules/current")
                        .header("Authorization", bearer(adminToken)))
                .andExpect(status().isForbidden());

        String templateRequest = """
                {
                  "code": "TEST_CA",
                  "name": "Ca kiểm thử",
                  "startTime": "07:00:00",
                  "endTime": "15:00:00",
                  "checkInEarlyMinutes": 30,
                  "lateToleranceMinutes": 15,
                  "color": "#0F2A43",
                  "sortOrder": 99,
                  "active": true
                }
                """;
        mockMvc.perform(post("/api/work-schedules/templates")
                        .header("Authorization", bearer(staffToken))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(templateRequest))
                .andExpect(status().isForbidden());

        // ADMIN được phép quản lý nhưng mutation thiếu Idempotency-Key phải bị từ chối.
        mockMvc.perform(post("/api/work-schedules/templates")
                        .header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(templateRequest))
                .andExpect(status().isBadRequest());
    }

    @Test
    void sePayManualRecoveryCandidatesAreAdminOnly() throws Exception {
        mockMvc.perform(get("/api/payments/sepay/recovery-candidates")
                        .header("Authorization", bearer(staffToken)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/payments/sepay/recovery-candidates")
                        .header("Authorization", bearer(customerToken)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/payments/sepay/recovery-candidates")
                        .header("Authorization", bearer(adminToken)))
                .andExpect(status().isOk());
    }

    private User createUser(UserType type) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        return userRepository.save(User.builder()
                .fullName("Authorization " + type)
                .username(type.name().toLowerCase() + "_" + suffix)
                .email(type.name().toLowerCase() + "_" + suffix + "@example.com")
                .phone("08" + Math.abs((type.name() + suffix).hashCode() % 100_000_000))
                .password("encoded-for-authorization-test")
                .type(type)
                .status(UserStatus.ACTIVE)
                .emailVerified(true)
                .build());
    }

    private String tokenFor(User user, UserType type) {
        String token = jwtService.generateAccessToken(
                user.getUsername(),
                List.of("ROLE_" + type.name()),
                user.getSecurityVersion());
        if (type == UserType.ADMIN || type == UserType.STAFF) {
            userTokenRepository.save(UserToken.builder()
                    .userId(user.getId())
                    .accessToken(jwtService.extractJti(token, TokenType.ACCESS_TOKEN))
                    .accessTokenExpiresAt(jwtService.extractExpiration(token, TokenType.ACCESS_TOKEN))
                    .refreshToken("test-refresh-" + UUID.randomUUID())
                    .refreshTokenExpiresAt(jwtService.extractExpiration(token, TokenType.ACCESS_TOKEN))
                    .createdAt(LocalDateTime.now())
                    .build());
        }
        return token;
    }

    private String bearer(String token) {
        return "Bearer " + token;
    }
}
