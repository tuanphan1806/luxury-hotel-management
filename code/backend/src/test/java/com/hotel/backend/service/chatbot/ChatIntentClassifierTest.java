package com.hotel.backend.service.chatbot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ChatIntentClassifierTest {

    private final ChatInputPolicy inputPolicy = new ChatInputPolicy();
    private final ChatIntentClassifier classifier = new ChatIntentClassifier(inputPolicy);

    @ParameterizedTest
    @ValueSource(strings = {
            "Tôi muốn xem các đơn đặt phòng của tôi",
            "Cho mình xem lại những đơn đặt phòng",
            "XEM TAT CA CAC DON DAT PHONG",
            "Đơn đặt phòng của tôi ở đâu?",
            "Chào bạn, cho mình xem lịch sử đặt phòng",
            "Tôi muốn xem các phòng mình đã đặt"
    })
    void viewingExistingBookingsIsAPrivateLookup(String question) {
        assertEquals(ChatIntent.PRIVATE_BOOKING_LOOKUP, classifier.classify(question));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Kiểm tra phòng trống", "Còn phòng trống không?", "Còn phòng không?",
            "Khách sạn còn phòng trống không?", "tra cuu phong trong", "Are there any rooms available?",
            "Chào bạn, còn phòng không?", "Phòng Deluxe còn trống không?", "Khách sạn có phòng không?"
    })
    void availabilityDoesNotRequireTheGuestToIncludeDatesInTheFirstMessage(String question) {
        assertEquals(ChatIntent.AVAILABILITY, classifier.classify(question));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Khách sạn có những loại phòng nào?", "Is Wi-Fi available at the hotel?"})
    void catalogAndFacilityQuestionsStayInTheFaq(String question) {
        assertEquals(ChatIntent.HOTEL_FAQ, classifier.classify(question));
    }

    @Test
    void lookupAndCancellationTakePriorityOverCreateKeywords() {
        assertEquals(ChatIntent.PRIVATE_BOOKING_LOOKUP,
                classifier.classify("Tôi đã đặt phòng, tra cứu mã ở đâu?"));
        assertEquals(ChatIntent.RESERVATION_CANCEL_OR_CHANGE,
                classifier.classify("Tôi muốn hủy đặt phòng"));
        assertEquals(ChatIntent.RESERVATION_CANCEL_OR_CHANGE,
                classifier.classify("Tôi muốn hủy đơn đặt phòng của tôi"));
        assertEquals(ChatIntent.RESERVATION_CANCEL_OR_CHANGE,
                classifier.classify("I need to change my booking"));
    }

    @Test
    void depositPolicyQuestionIsNotAReservationCreationCommand() {
        assertEquals(ChatIntent.HOTEL_FAQ,
                classifier.classify("Đặt phòng có cần cọc không?"));
    }

    @Test
    void numericRoomBookingIsRecognized() {
        assertEquals(ChatIntent.RESERVATION_CREATE,
                classifier.classify("Đặt 1 phòng Deluxe ngày mai"));
        assertEquals(ChatIntent.RESERVATION_CREATE,
                classifier.classify("Tạo đơn đặt phòng cho tôi"));
        assertEquals(ChatIntent.AVAILABILITY,
                classifier.classify("Tôi muốn xem các phòng trống ngày mai"));
    }
}
