package com.hotel.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.backend.constant.ExtraGuestBillingMode;
import com.hotel.backend.constant.InventoryProtectionMode;
import com.hotel.backend.dto.request.ChatBookingStateRequest;
import com.hotel.backend.dto.request.RoomTypeItemRequest;
import com.hotel.backend.dto.response.ChatReservationPayload;
import com.hotel.backend.entity.RoomRateProfile;
import com.hotel.backend.entity.RoomType;
import com.hotel.backend.entity.StayPolicyVersion;
import com.hotel.backend.pricing.PricingDefinitionFactory;
import com.hotel.backend.repository.RoomRateProfileRepository;
import com.hotel.backend.service.chatbot.SpringChatbotPublicDataGateway;
import com.hotel.backend.pricing.MotelPackagePricingEngine;
import com.hotel.backend.pricing.RoomRateDefinition;
import com.hotel.backend.pricing.StayPolicyDefinition;
import com.hotel.backend.service.chatbot.ChatbotPublicDataGateway.StayRate;
import com.hotel.backend.dto.request.ChatRequest;
import com.hotel.backend.dto.request.ChatTurnRequest;
import com.hotel.backend.dto.response.AvailabilityResponse;
import com.hotel.backend.dto.response.ChatResponse;
import com.hotel.backend.dto.response.FacilityResponse;
import com.hotel.backend.dto.response.RoomTypeResponse;
import com.hotel.backend.service.chatbot.ChatClockTimes;
import com.hotel.backend.service.chatbot.ChatInputPolicy;
import com.hotel.backend.service.chatbot.ChatIntentClassifier;
import com.hotel.backend.service.chatbot.ChatPrivacyRedactor;
import com.hotel.backend.service.chatbot.ChatResponsePolicy;
import com.hotel.backend.service.chatbot.ChatSemanticBookingFallback;
import com.hotel.backend.service.chatbot.ChatbotPublicDataGateway;
import com.hotel.backend.service.chatbot.GeminiChatClient;
import com.hotel.backend.service.chatbot.GeminiChatResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ChatGuestQuestionsTest {
    @Test
    void clockSeparatorsPreservePeriodsMinutesAndReadingBoundaries() {
        String gap = " ".repeat(512);
        String text = "nhan 8 gio" + gap + "toi tra 9h" + gap + "30 phut" + gap + "sang";
        var clock = ChatClockTimes.read(text);
        assertThat(clock.times()).containsExactly(LocalTime.of(20, 0), LocalTime.of(9, 30));
        assertThat(clock.readings().get(0).end()).isEqualTo(text.indexOf(" tra"));
        assertThat(clock.readings().get(1).end()).isEqualTo(text.length());
        assertThat(ChatClockTimes.read("luc 8h" + gap).readings().get(0).end()).isEqualTo(6);
        assertThat(ChatClockTimes.read("luc 8:" + gap + "toi").invalid()).isTrue();
    }

    private final ChatbotPublicDataGateway data = mock(ChatbotPublicDataGateway.class);
    private final GeminiChatClient ai = mock(GeminiChatClient.class);
    private final ChatInputPolicy input = new ChatInputPolicy();
    private final ChatPrivacyRedactor redactor = new ChatPrivacyRedactor();
    private final ChatBotService bot = new ChatBotService(input, new ChatIntentClassifier(input), redactor,
            new ChatResponsePolicy(), new ChatSemanticBookingFallback(ai, input, redactor, new ObjectMapper(), true),
            ai, data, Clock.fixed(Instant.parse("2026-12-27T03:00:00Z"), ZoneOffset.UTC));

    @Test
    void onlyAUniqueRateForAPublicRoomCanSupplyAnExample() {
        var rooms = mock(RoomTypeService.class);
        var rates = mock(RoomRateProfileRepository.class);
        var definitions = mock(PricingDefinitionFactory.class);
        var gateway = new SpringChatbotPublicDataGateway(rooms, mock(FacilityService.class), mock(GalleryService.class),
                mock(ReservationService.class), rates, definitions, new MotelPackagePricingEngine());
        when(rooms.getAll()).thenReturn(List.of(RoomTypeResponse.builder().id(5L).build()));
        var room = new RoomType();
        room.setId(5L);
        room.setTypeName("Phòng tiêu chuẩn");
        var profile = new RoomRateProfile();
        profile.setRoomType(room);
        profile.setStayPolicyVersion(new StayPolicyVersion());
        var example = exampleRate(10);
        when(definitions.roomRate(profile)).thenReturn(example.rate());
        when(definitions.stayPolicy(profile.getStayPolicyVersion())).thenReturn(example.policy());
        when(rates.findEffectiveByRoomTypeIds(eq(List.of(5L)), any(Instant.class)))
                .thenReturn(List.of(profile)).thenReturn(List.of(profile, profile)).thenReturn(List.of());

        var published = gateway.getStayRates();
        assertThat(published).hasSize(1);
        assertThat(published.get(0).name()).isEqualTo("Phòng tiêu chuẩn");
        assertThat(published.get(0).preview(LocalDateTime.of(2026, 12, 30, 21, 0),
                LocalDateTime.of(2026, 12, 31, 9, 0)).packageIncludedCheckout().getHour()).isEqualTo(9);
        assertThat(gateway.getStayRates()).isEmpty();
        assertThat(gateway.getStayRates()).isEmpty();
        verify(definitions, times(1)).roomRate(profile);
    }

    private StayRate exampleRate(int limitHour) {
        var policy = new StayPolicyDefinition(15, LocalTime.of(20, 0), LocalTime.of(5, 0), 0, LocalTime.of(23, 0),
                LocalTime.of(limitHour, 0), 720, 1200, 1440, 30, true, InventoryProtectionMode.PACKAGE_ENTITLEMENT);
        var rate = new RoomRateDefinition("STANDARD", 1, 2, 120, BigDecimal.valueOf(70000), 60,
                BigDecimal.valueOf(20000), BigDecimal.valueOf(170000), BigDecimal.valueOf(300000),
                BigDecimal.valueOf(50000), ExtraGuestBillingMode.PER_PACKAGE_CYCLE);
        return new StayRate("Phòng tiêu chuẩn", "Standard", rate, policy, new MotelPackagePricingEngine());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "vi|Mấy giờ nhận phòng và trả phòng?|Nghỉ theo giờ|Qua đêm|24 giờ",
            "vi|May gio nhan phong va tra phong?|20:00 → 08:00|21:00 → 09:00|23:00 → 10:00",
            "vi|Phân biệt nghỉ giờ, qua đêm và ngày đêm|Nghỉ theo giờ|Qua đêm|Ngày đêm",
            "en|What are the check-in and check-out times?|Hourly|Overnight|24 hours",
            "vi|Tôi nhận phòng lúc 21h tối thì gói qua đêm trả mấy giờ sáng mai?|Qua đêm|21:00 → 09:00|10:00",
            "vi|Thuê qua ngày từ 9h sáng thì ngày mai phải trả lúc mấy giờ?|24 giờ|09:00 → 09:00|hôm sau",
            "vi|Nhận phòng lúc 15:00 ngày 30/12/2026, trả 15:00 ngày 31/12/2026 tính gói nào?|Ngày đêm|15:00|24 giờ",
            "vi|Nhận phòng 22h trả lúc 10h sáng mai có tính thêm không?|Qua đêm|10:00|Không tính thêm",
            "vi|Gói qua đêm nhận lúc 20:00 và trả lúc 09:00 hôm sau có phụ thu không?|Qua đêm|08:00|Có tính thêm",
            "vi|Phòng tiêu chuẩn qua đêm 20h đến 9h hôm sau có tính thêm không?|Qua đêm|08:00|190.000",
            "vi|02h sáng đến 06h có tính qua đêm không?|Qua đêm|02:00 → 06:00|10:00",
            "vi|4h59 sáng vào, 6h sáng ra có tính qua đêm không?|Qua đêm|04:59|10:00",
            "vi|5h sáng vào, 7h sáng ra có tính qua đêm không?|Nghỉ theo giờ|05:00|07:00",
            "vi|20h đến 22h có tính qua đêm không?|Nghỉ theo giờ|20:00|22:00",
            "vi|Qua đêm từ 22:00 đến 10:15 hôm sau có tính thêm không?|Qua đêm|10:00|Không tính thêm",
            "vi|Qua đêm từ 22:00 đến 10:16 hôm sau có tính thêm không?|Qua đêm|10:00|Có tính thêm",
            "en|If I check in at 9 PM on an overnight stay, what time must I leave?|21:00 → 09:00|Overnight|10:00",
            "en|Can I stay for two hours from 2 AM?|02:00 → 04:00|Overnight|10:00"
    })
    void answersFromActiveRatesWithoutBookingOrCallingAi(String locale, String question, String a, String b, String c) {
        when(data.getStayRates()).thenReturn(List.of(exampleRate(10)));
        ChatResponse response = ask(question, locale);
        assertThat(response.getAction()).isNull();
        assertThat(response.getAnswer()).contains(a, b, c).doesNotContain("14:00", "12:00");
        verify(data).getStayRates();
        verifyNoMoreInteractions(data, ai);
    }

    @Test
    void policyChangeIsObservedAndFailureCannotFallBackToGenericTimes() {
        when(data.getStayRates()).thenReturn(List.of(exampleRate(9))).thenReturn(List.of())
                .thenThrow(new IllegalStateException("internal details"));
        assertThat(ask("Còn gói qua đêm thì sao?", "vi").getAnswer()).contains("23:00 → 09:00").doesNotContain("10:00");
        for (int i = 0; i < 2; i++) {
            assertThat(ask("Mấy giờ nhận phòng và trả phòng?", "vi").getAnswer())
                    .contains("lễ tân").doesNotContain("14:00", "12:00", "internal details");
        }
        verifyNoInteractions(ai);
    }

    @Test
    void policyFollowUpUsesTheNewArrivalOnly() {
        when(data.getStayRates()).thenReturn(List.of(exampleRate(10)));
        var result = ask("Nếu mình đến lúc 22h thì sao?", "vi", "Gói qua đêm nhận lúc 21h?", "21:00 → 09:00");
        assertThat(result.getAnswer()).contains("22:00 → 10:00").doesNotContain("21:00");
        verifyNoInteractions(ai);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Đổi giờ trả phòng thành 09:00 ngày 31/12/2026", "Đổi giờ trả phòng thành 09:00",
            "Change checkout to 9 AM"
    })
    void explicitCheckoutEditIsNotAnFaqAndPreservesTheOtherDraftFields(String edit) {
        var start = LocalDateTime.of(2026, 12, 30, 20, 0);
        var end = LocalDateTime.of(2026, 12, 31, 9, 0);
        when(data.getAvailability(start, end)).thenReturn(List.of(AvailabilityResponse.builder()
                .roomTypeId(2L).roomTypeName("Phòng Deluxe").availableRooms(1).totalRooms(5).maxGuestsPerRoom(3).build()));
        var draft = new ChatBookingStateRequest();
        draft.setCheckIn(start);
        draft.setCheckOut(end.minusHours(1));
        draft.setAdults(2);
        draft.setChildren(0);
        draft.setRoomTypes(List.of(RoomTypeItemRequest.builder().roomTypeId(2L).quantity(1).build()));
        draft.setContext("Tôi muốn đặt 1 phòng cho 2 người");
        var request = new ChatRequest();
        request.setBookingState(draft);
        request.setQuestion(edit);
        var response = bot.askWithAction(request, "date-edit");
        assertThat(response.getAction()).isEqualTo("CREATE_RESERVATION_CONFIRM");
        var payload = (ChatReservationPayload) response.getPayload();
        assertThat(payload.getCheckIn()).isEqualTo(start);
        assertThat(payload.getCheckOut()).isEqualTo(end);
        assertThat(payload.getAdults()).isEqualTo(2);
        assertThat(payload.getRoomTypes()).singleElement().satisfies(room -> assertThat(room.getRoomTypeId()).isEqualTo(2L));
        verify(data, never()).getStayRates();
        verifyNoInteractions(ai);
    }

    private ChatBookingStateRequest draft() {
        var state = new ChatBookingStateRequest();
        state.setCheckIn(LocalDateTime.of(2026, 12, 30, 20, 0));
        state.setCheckOut(LocalDateTime.of(2026, 12, 31, 8, 0));
        state.setRoomTypes(List.of(RoomTypeItemRequest.builder().roomTypeId(2L).quantity(1).build()));
        state.setAdults(2);
        state.setChildren(0);
        state.setContext("Đặt 1 phòng Deluxe cho 2 người");
        return state;
    }

    private ChatResponse update(String question, ChatBookingStateRequest state) {
        var req = new ChatRequest();
        req.setQuestion(question);
        req.setBookingState(state);
        return bot.askWithAction(req, "draft");
    }

    private void available() {
        when(data.getAvailability(any(), any())).thenReturn(List.of(AvailabilityResponse.builder()
                .roomTypeId(2L).roomTypeName("Phòng Deluxe").availableRooms(1).totalRooms(3).maxGuestsPerRoom(3).build()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Đổi giờ trả thành 9h30 tối|20:00|21:30", "Đổi giờ trả thành 8 giờ 25 phút tối|20:00|20:25",
            "Đổi giờ nhận thành 8:45 tối|20:45|08:00", "Đổi giờ trả phòng sang 9 giờ sáng|20:00|09:00",
            "Đổi giờ nhận thành 21h và giờ trả thành 09h|21:00|09:00",
            "Đổi giờ trả sang 12 giờ đêm|20:00|00:00", "Tôi muốn ở thêm 1 giờ|20:00|09:00",
            "Tôi muốn trả lúc 10h sáng|20:00|10:00", "Đổi giờ trả sang 12 giờ trưa|20:00|12:00"
    })
    void timeEditsMustPreserveDayAndUseGuestClock(String change, String arrival, String departure) {
        available();
        var response = update(change, draft());
        assertThat(response.getAction()).isEqualTo("CREATE_RESERVATION_CONFIRM");
        var payload = (ChatReservationPayload) response.getPayload();
        assertThat(payload.getCheckIn()).isEqualTo("2026-12-30T" + arrival);
        assertThat(payload.getCheckOut()).isEqualTo("2026-12-31T" + departure);
        verify(data).getAvailability(payload.getCheckIn(), payload.getCheckOut());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Không đặt phòng nữa nhé", "Mình muốn hủy phòng", "Tôi muốn hủy đơn đặt phòng trước đó",
            "Đổi giờ trả thành 25:00", "Đổi giờ trả thành 9:65 tối", "Đổi giờ nhận thành 23h sáng"})
    void invalidTimesAndCancellationsNeverReconfirmAnOldDraft(String text) {
        var r = update(text, draft());
        assertThat(r.getAction()).isNotEqualTo("CREATE_RESERVATION_CONFIRM");
        verify(data, never()).getAvailability(any(), any());
        verifyNoInteractions(ai);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "tôi cần mang CCCD không?|giấy tờ", "tôi muốn xuất hóa đơn|hóa đơn",
            "thanh toán tiền mặt được không?|tiền mặt", "có bãi đỗ xe không?|xe",
            "thanh toán cọc như thế nào?|nhân viên"
    })
    void combinedRequestsKeepTheDraftAndAnswerTheSecondQuestion(String extra, String subject) {
        available();
        var response = ask("Đặt 1 phòng Deluxe cho 2 người từ 30/12/2026 8h30 tối tới 31/12/2026 9h30 sáng, " + extra, "vi");
        assertThat(response.getAnswer()).containsIgnoringCase(subject);
        assertThat(response.getAction()).isEqualTo("CREATE_RESERVATION_CONFIRM");
        var payload = (ChatReservationPayload) response.getPayload();
        assertThat(payload.getCheckIn()).isEqualTo("2026-12-30T20:30");
        assertThat(payload.getCheckOut()).isEqualTo("2026-12-31T09:30");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Gói qua đêm từ 8h30 tối đến 8h30 sáng hôm sau?|20:30 → 08:30|Qua đêm",
            "Ngày mai từ 9h tới 11h có tính qua đêm không?|09:00 → 11:00|Nghỉ theo giờ",
            "Qua đêm nhận lúc 12 giờ đêm trả lúc mấy giờ?|00:00|10:00",
            "Gói qua đêm từ 8:30 tối đến 9:30 sáng mai?|20:30|Có tính thêm",
            "Nhận 20h trả 8h hôm sau là gói nào?|20:00|Qua đêm",
            "Nhận phòng 12 giờ trưa, trả lúc 2 giờ chiều tính gói nào?|12:00 → 14:00|Nghỉ theo giờ",
            "Phòng tiêu chuẩn qua đêm từ 21h đến 9h cho 2 người giá bao nhiêu?|220.000|50.000",
            "Phòng tiêu chuẩn qua đêm từ 21h đến 9h cho 3 người giá bao nhiêu?|tối đa|2 khách"
    })
    void policyAndPriceUseActualStayInputs(String question, String first, String second) {
        when(data.getStayRates()).thenReturn(List.of(exampleRate(10)));
        var r = ask(question, "vi");
        assertThat(r.getAnswer()).containsIgnoringCase(first).containsIgnoringCase(second);
        assertThat(r.getAction()).isNull();
        verifyNoInteractions(ai);
    }

    @Test
    void followUpRetainsThePackageAndRejectsImpossibleRanges() {
        when(data.getStayRates()).thenReturn(List.of(exampleRate(10)));
        assertThat(ask("Nếu nhận phòng lúc 9h thì mấy giờ phải trả?", "vi", "Gói qua ngày tính thế nào?", "24 giờ")
                .getAnswer()).contains("09:00 → 09:00").doesNotContain("Qua đêm");
        assertThat(ask("Gói qua đêm từ 21h đến 8h sáng cùng ngày?", "vi").getAnswer()).doesNotContain("hôm sau");
        assertThat(ask("Gói qua đêm từ 25h đến 9h?", "vi").getAnswer()).contains("không hợp lệ");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Tạo đơn đặt phòng có giữ phòng luôn không?|QR",
            "Tôi chuyển dư tiền cọc thì sao?|đối soát",
            "Tôi chuyển rồi thì QR hết hạn và đơn bị hủy?|đối soát",
            "Tôi chưa thanh toán, có thể chia tiền cọc làm 2 lần không?|một lần",
            "Đã thanh toán đủ 100% thì có tự xác nhận đặt phòng chưa?|nhân viên",
            "Gói qua đêm có bao gồm bữa sáng không?|bữa sáng",
            "Khách sạn thu tiền cọc bao nhiêu khi đặt qua đêm?|50%",
            "Chào bạn, mấy giờ nhận phòng?|Qua đêm"
    })
    void resolveTheMainSubjectBeforeStartingABooking(String question, String marker) {
        when(data.getStayRates()).thenReturn(List.of(exampleRate(10)));
        var response = ask(question, "vi");
        assertThat(response.getAnswer()).containsIgnoringCase(marker);
        assertThat(response.getAction()).isNotIn("CONTINUE_RESERVATION", "CREATE_RESERVATION_CONFIRM");
        verify(data, never()).getAvailability(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Đổi giờ trả thành 9h hoặc 10h sáng", "Đổi giờ trả thành 7h tối chứ không phải 7h sáng",
            "Giờ trả đổi thành 9", "Đổi giờ trả sang 19h sáng", "Đổi giờ nhận sang 9:77"})
    void ambiguousCorrectionsRequireClarificationBeforeAnyHandoff(String correction) {
        var result = update(correction, draft());
        assertThat(result.getAction()).isNotEqualTo("CREATE_RESERVATION_CONFIRM");
        assertThat(result.getAnswer()).contains("giờ");
        verifyNoInteractions(data, ai);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Trả 9h sáng, nhận 8h tối|2026-12-30T20:00|2026-12-31T09:00",
            "Đổi giờ trả thành 9h tối cùng ngày|2026-12-30T20:00|2026-12-30T21:00",
            "Đổi giờ nhận thành 8 giờ rưỡi tối và trả 9h sáng|2026-12-30T20:30|2026-12-31T09:00"
    })
    void calendarAndLabelsWinOverWordOrder(String question, String start, String end) {
        available();
        var result = update(question, draft());
        assertThat(result.getAction()).isEqualTo("CREATE_RESERVATION_CONFIRM");
        var line = (ChatReservationPayload) result.getPayload();
        assertThat(line.getCheckIn()).isEqualTo(start);
        assertThat(line.getCheckOut()).isEqualTo(end);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Đặt phòng qua ngày thì mấy giờ trả phòng?|24 giờ",
            "Đặt 1 phòng qua đêm thì mấy giờ được nhận phòng?|20:00 → 08:00",
            "Đặt phòng nhận 8h30 tối, trả 8h30 sáng hôm sau thì tính gói nào?|20:30 → 08:30",
            "Gói qua đêm trả 9h sáng nếu nhận lúc 8h tối có phụ thu không?|20:00 → 09:00",
            "Gói qua đêm 20h-09h có tính phí không?|20:00 → 09:00",
            "Qua đêm nhận 8h tối, 8h tôi trả sáng hôm sau tính gói nào?|20:00 → 08:00",
            "Qua đêm lúc 12 giờ đêm thì trả lúc mấy giờ?|00:00 → 10:00"
    })
    void timingQuestionsAreNotCommandsEvenWithTheWordsBookARoom(String question, String detail) {
        when(data.getStayRates()).thenReturn(List.of(exampleRate(10)));
        var result = ask(question, "vi");
        assertThat(result.getAction()).isNull();
        assertThat(result.getAnswer()).contains(detail);
        verify(data, never()).getAvailability(any(), any());
        verifyNoInteractions(ai);
    }

    @Test
    void pricingAnExtraHourDoesNotMoveTheBooking() {
        var state = draft();
        when(data.getStayRates()).thenReturn(List.of(exampleRate(10)));
        when(data.getRoomTypes()).thenReturn(List.of(RoomTypeResponse.builder().id(2L).typeName("Phòng tiêu chuẩn").build()));
        var estimate = update("Ở thêm 1 giờ thì bao nhiêu tiền?", state);
        assertThat(estimate.getAnswer()).contains("20:00 → 09:00", "240.000", "20.000", "giữ nguyên");
        assertThat(estimate.getAction()).isNull();
        assertThat(state.getCheckOut()).isEqualTo("2026-12-31T08:00");
        verify(data, never()).getAvailability(any(), any());
        verifyNoInteractions(ai);
    }

    @Test
    void failedChangeKeepsValidLinesButDoesNotReuseARejectedQuantity() {
        var state = draft();
        state.setRoomTypes(List.of(state.getRoomTypes().get(0),
                RoomTypeItemRequest.builder().roomTypeId(3L).quantity(1).build()));
        when(data.getAvailability(any(), any())).thenReturn(List.of(
                AvailabilityResponse.builder().roomTypeId(2L).roomTypeName("Phòng Deluxe").availableRooms(1).totalRooms(3).maxGuestsPerRoom(3).build(),
                AvailabilityResponse.builder().roomTypeId(3L).roomTypeName("Phòng Suite").availableRooms(1).totalRooms(2).maxGuestsPerRoom(3).build()));
        var shortage = update("Đổi thành 2 phòng Deluxe", state);
        assertThat(shortage.getAction()).isEqualTo("CONTINUE_RESERVATION");
        var pending = (ChatReservationPayload) shortage.getPayload();
        assertThat(pending.getPendingRoomTypeIds()).containsExactly(2L);
        assertThat(pending.getRoomTypes()).extracting(RoomTypeItemRequest::getRoomTypeId).containsExactly(3L);
        state.setRoomTypes(pending.getRoomTypes());
        state.setPendingRoomTypeIds(pending.getPendingRoomTypeIds());
        var next = update("Đổi thành 3 người", state);
        assertThat(next.getAction()).isEqualTo("CONTINUE_RESERVATION");
        assertThat(next.getAnswer()).contains("3 khách", "bao nhiêu phòng", "Deluxe");
        verifyNoInteractions(ai);
    }

    @Test
    void bookingOnOneDateCanIncludeAPolicyQuestion() {
        available();
        var response = ask("Đặt 1 phòng Deluxe cho 2 người ngày mai từ 9h đến 11h, cần mang giấy tờ gì?", "vi");
        assertThat(response.getAnswer()).contains("giấy tờ");
        assertThat(response.getAction()).isEqualTo("CREATE_RESERVATION_CONFIRM");
        var line = (ChatReservationPayload) response.getPayload();
        assertThat(line.getCheckIn()).isEqualTo("2026-12-28T09:00");
        assertThat(line.getCheckOut()).isEqualTo("2026-12-28T11:00");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Gói qua đêm từ 8 giờ 30 tối đến 9 giờ 30 sáng hôm sau của phòng tiêu chuẩn tốn bao nhiêu tiền?|1 phòng|190.000",
            "Gói qua đêm từ 20h30 đến 9h30 sáng hôm sau phòng tiêu chuẩn giá bao nhiêu?|1 phòng|190.000",
            "Giá cho sáu phòng tiêu chuẩn, 6 khách qua đêm từ 21h đến 9h?|6 phòng|1.020.000",
            "Qua đêm cho hai người phòng tiêu chuẩn từ 21h đến 9h giá bao nhiêu?|1 phòng|220.000"
    })
    void countsRequireARoomUnitAndAreIndependentOfDateAndGuestWords(String text, String rooms, String total) {
        when(data.getStayRates()).thenReturn(List.of(exampleRate(10)));
        var answer = ask(text, "vi");
        assertThat(answer.getAnswer()).contains(rooms, total);
        assertThat(answer.getAction()).isNull();
        verifyNoInteractions(ai);
    }

    private ChatResponse ask(String question, String locale, String... previous) {
        ChatRequest request = new ChatRequest();
        request.setQuestion(question);
        request.setLocale(locale);
        for (String text : previous) {
            ChatTurnRequest turn = new ChatTurnRequest();
            turn.setRole(request.getHistory().size() % 2 == 0 ? "user" : "assistant");
            turn.setContent(text);
            request.getHistory().add(turn);
        }
        return bot.askWithAction(request, "faq-test");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Nhận phòng cần mang giấy tờ gì?|giấy tờ",
            "Co can CCCD khong?|giấy tờ",
            "Khách sạn cho mang vật nuôi không?|thú cưng",
            "Có xuất hóa đơn VAT không?|VAT",
            "Số tiền cọc tối thiểu là bao nhiêu?|50%",
            "Tôi chưa đặt phòng, có thanh toán bằng tiền mặt được không?|tiền mặt",
            "Thanh toán tiền mặt khi nhận phòng được không?|tiền mặt",
            "Tôi để quên đồ trong phòng, phải liên hệ ai?|lễ tân",
            "Tôi đặt phòng cho 2 người lớn và 1 trẻ em thì có phụ thu không?|trẻ em",
            "Tôi muốn xem thông tin đặt phòng của khách khác|khách khác"
    })
    void preciseSubjectWinsOverAmbiguousKeywords(String question, String expected) {
        ChatResponse response = ask(question, "vi");
        assertThat(response.getAnswer()).containsIgnoringCase(expected).doesNotContain("14:00");
        assertThat(response.getAction()).isNull();
        verifyNoInteractions(ai);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Đã chuyển khoản nhưng hệ thống chưa báo thành công, tôi có chuyển lại không?|chưa",
            "Chuyển khoản thiếu tiền đặt cọc thì sao?|thiếu",
            "Tôi lỡ quét QR và chuyển tiền hai lần thì làm thế nào?|hai"
    })
    void uncertainTransfersNeverSuggestAnotherPayment(String question, String expected) {
        var answer = ask(question, "vi");
        assertThat(answer.getAnswer()).containsIgnoringCase(expected).contains("chứng từ", "đối soát")
                .containsIgnoringCase("không chuyển");
        assertThat(answer.getAction()).isNull();
        verifyNoInteractions(ai, data);
    }

    @Test
    void cancellationGuidanceKeepsTheCanonicalHistoryLink() {
        var result = ask("Chính sách hủy phòng và hoàn cọc thế nào?", "vi");
        assertThat(result.getAction()).isEqualTo("OPEN_MY_BOOKINGS");
        assertThat(result.getAnswer()).contains("chờ xác nhận", "đã xác nhận", "hoàn");
    }

    @Test
    void parkingChecksTheActualHotelFacilities() {
        when(data.getFacilities()).thenReturn(List.of(FacilityResponse.builder().facilityName("Chỗ đậu xe")
                .description("Bãi xe tầng một").build()));
        assertThat(ask("Khách sạn có chỗ đậu xe không?", "vi").getAnswer()).contains("Bãi xe tầng một");
        verifyNoInteractions(ai);
    }

    @Test
    void answersCapacityAndCarriesOnlyAnUnambiguousRoomIntoTheNextPriceQuestion() {
        when(data.getRoomTypes()).thenReturn(List.of(RoomTypeResponse.builder().id(2L).typeName("Phòng Deluxe")
                .includedGuests(2).maxGuests(3).overnightPrice(new BigDecimal("220000"))
                .dailyPrice(new BigDecimal("400000")).firstBlockMinutes(120).firstBlockPrice(new BigDecimal("100000")).build()));
        String question = "Phòng Deluxe cho tối đa bao nhiêu khách?";
        String answer = ask(question, "vi").getAnswer();
        assertThat(answer).contains("tối đa 3 khách").doesNotContain("220.000");
        assertThat(ask("Thế qua đêm giá bao nhiêu?", "vi", question, answer).getAnswer()).contains("220.000");
        assertThat(ask("Nghỉ 2 giờ Phòng Deluxe bao nhiêu tiền?", "vi").getAnswer()).contains("100.000");
        verifyNoInteractions(ai);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Tôi muốn đặt 1 phòng cho 2 người|Phòng Deluxe từ 30/12/2026 20:00 đến 31/12/2026 08:00|true",
            "Khách sạn còn phòng trống không?|Từ 30/12/2026 20:00 đến 31/12/2026 08:00|false"
    })
    void alreadyRequestedDatesBypassAmbiguousSemanticFallback(String first, String next, boolean booking) {
        when(ai.generate(any())).thenReturn(GeminiChatResult.failure(GeminiChatResult.Status.NOT_CONFIGURED));
        when(data.getAvailability(any(), any())).thenReturn(List.of(AvailabilityResponse.builder()
                .roomTypeId(2L).roomTypeName("Phòng Deluxe").availableRooms(1).totalRooms(5).maxGuestsPerRoom(3).build()));
        String prompt = ask(first, "vi").getAnswer();
        ChatRequest req = new ChatRequest();
        req.setBookingContext(first);
        req.setQuestion(next);
        ChatTurnRequest turn = new ChatTurnRequest();
        turn.setRole("assistant");
        turn.setContent(prompt);
        req.getHistory().add(turn);
        var result = bot.askWithAction(req, "qa");
        assertThat(result.getAnswer()).contains("còn 1/5 phòng");
        assertThat(result.getAction()).isEqualTo(booking ? "CREATE_RESERVATION_CONFIRM" : null);
        verifyNoInteractions(ai);
    }
}
