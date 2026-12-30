package com.hotel.backend.service;

import com.hotel.backend.dto.response.ReservationRoomTypeResponse;
import com.hotel.backend.entity.Reservation;
import com.hotel.backend.entity.User;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.repository.ReservationRepository;
import com.hotel.backend.repository.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.time.LocalDateTime;
import java.time.Year;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static com.hotel.backend.util.SecurityTokenHasher.sha256;

@Service
@Slf4j(topic = "EMAIL-SERVICE")
public class EmailService {

    private static final DateTimeFormatter STAY_TIME_FORMAT =
            DateTimeFormatter.ofPattern("HH:mm · dd/MM/yyyy", Locale.forLanguageTag("vi-VN"));

    @Value("${app.email.from-email:${spring.sendgrid.from-email:}}")
    private String verificationFrom;

    @Value("${app.transactional-email.from-email:${spring.sendgrid.from-email:}}")
    private String transactionalFrom;

    @Value("${spring.sendgrid.templateId:}")
    private String templateId;

    @Value("${app.transactional-email.templates.password-reset:}")
    private String passwordResetTemplateId;

    @Value("${app.transactional-email.templates.booking-confirmation:}")
    private String bookingConfirmationTemplateId;

    @Value("${app.transactional-email.templates.contact-reply:}")
    private String contactReplyTemplateId;

    @Value("${app.transactional-email.templates.audit-alert:}")
    private String auditAlertTemplateId;

    @Value("${spring.sendgrid.verificationLink}")
    private String verificationLink;

    @Value("${app.frontend-base-url:http://localhost:3000}")
    private String frontendBaseUrl;

    @Value("${app.hotel-name:Luxury Hotel}")
    private String hotelName = "Luxury Hotel";

    @Value("${app.hotel-email:}")
    private String hotelEmail = "";

    @Value("${app.email-verification-ttl-hours:48}")
    private long verificationTtlHours;

    private final EmailDeliveryGateway verificationDeliveryGateway;
    private final EmailDeliveryGateway transactionalDeliveryGateway;
    private final UserRepository userRepository;
    private final ReservationRepository reservationRepository;
    private final HotelEmailTemplateRenderer templateRenderer;

    public EmailService(
            @Qualifier("verificationEmailDeliveryGateway")
            EmailDeliveryGateway verificationDeliveryGateway,
            @Qualifier("transactionalEmailDeliveryGateway")
            EmailDeliveryGateway transactionalDeliveryGateway,
            UserRepository userRepository,
            ReservationRepository reservationRepository,
            HotelEmailTemplateRenderer templateRenderer) {
        this.verificationDeliveryGateway = verificationDeliveryGateway;
        this.transactionalDeliveryGateway = transactionalDeliveryGateway;
        this.userRepository = userRepository;
        this.reservationRepository = reservationRepository;
        this.templateRenderer = templateRenderer;
    }

    /**
     * Compatibility entry point for operator-authored notifications. The input
     * remains plain text; it is escaped and wrapped in the shared branded shell.
     */
    public void send(String to, String subject, String text) {
        sendTransactional(to, subject, templateRenderer.generic(subject, text), "generic");
    }

    public void sendContactReply(String to, String guestName, String subject, String replyMessage) {
        String safeSubject = normalizeSubject(subject, "Phản hồi yêu cầu hỗ trợ");
        Map<String, Object> dynamicData = commonDynamicData();
        dynamicData.put("guest_name", normalizedName(guestName));
        dynamicData.put("subject", safeSubject);
        dynamicData.put("message_paragraphs", templateParagraphs(replyMessage));
        dynamicData.put("support_url", normalizedFrontendBaseUrl() + "/support");

        sendTransactionalTemplate(
                to,
                guestName,
                safeSubject,
                contactReplyTemplateId,
                dynamicData,
                templateRenderer.contactReply(guestName, replyMessage),
                "contact_reply");
    }

    public void sendPasswordReset(String to, String name, String resetLink, long ttlMinutes) {
        Map<String, Object> dynamicData = commonDynamicData();
        dynamicData.put("name", normalizedName(name));
        dynamicData.put("reset_link", resetLink);
        dynamicData.put("reset_ttl_minutes", ttlMinutes);

        sendTransactionalTemplate(
                to,
                name,
                "Đặt lại mật khẩu " + hotelName,
                passwordResetTemplateId,
                dynamicData,
                templateRenderer.passwordReset(name, resetLink, ttlMinutes),
                "password_reset");
    }

    public void sendAuditAlert(String to, String subject, String body) {
        String safeSubject = normalizeSubject(subject, "Cảnh báo vận hành");
        Map<String, Object> dynamicData = commonDynamicData();
        dynamicData.put("subject", safeSubject);
        dynamicData.put("body_paragraphs", templateParagraphs(body));
        dynamicData.put("audit_url", normalizedFrontendBaseUrl() + "/dashboard/audit-logs");

        sendTransactionalTemplate(
                to,
                "Quản trị viên",
                safeSubject,
                auditAlertTemplateId,
                dynamicData,
                templateRenderer.auditAlert(body),
                "audit_alert");
    }

    // The registration or change of address has already committed in the event listener.
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW,
            rollbackFor = Exception.class)
    public void emailVerification(Long userId) throws IOException {
        User user = userRepository.findLockedById(userId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy tài khoản"));
        issueVerification(user, user.getEmail(), user.getFullName());
    }

    @Transactional(rollbackFor = Exception.class)
    public void emailVerification(String to, String name) throws IOException {
        User user = userRepository.findLockedByEmailIgnoreCase(to)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy tài khoản"));
        issueVerification(user, user.getEmail(), name);
    }

    private void issueVerification(User user, String to, String name) throws IOException {
        if (user.isEmailVerified() || user.getStatus() != com.hotel.backend.constant.UserStatus.PENDING_VERIFICATION) return;
        String previousVerificationCode = user.getVerificationCode();
        LocalDateTime previousVerificationExpiry = user.getVerificationExpiresAt();

        String rawCode = UUID.randomUUID().toString();
        String verifyUrl = verificationLink + "?secretCode="
                + URLEncoder.encode(rawCode, StandardCharsets.UTF_8);
        user.setVerificationCode(sha256(rawCode));
        user.setVerificationExpiresAt(LocalDateTime.now().plusHours(verificationTtlHours));
        userRepository.save(user);

        try {
            if (verificationDeliveryGateway.supportsDynamicTemplates()
                    && templateId != null && !templateId.isBlank()) {
                sendVerificationTemplate(to, name, verifyUrl);
            } else {
                sendHtml(
                        verificationDeliveryGateway,
                        verificationFrom,
                        to,
                        "Xác thực tài khoản " + hotelName,
                        templateRenderer.verification(name, to, verifyUrl, verificationTtlHours),
                        "verification");
            }
            log.info("Verification email accepted by email provider");
        } catch (IOException | RuntimeException exception) {
            restoreVerificationState(user, previousVerificationCode, previousVerificationExpiry);
            throw exception;
        }
    }

    public void sendGuestBookingConfirmation(String to, Long reservationId, String guestToken) throws IOException {
        BookingContent content = bookingContent(reservationId, guestToken);
        sendTransactionalTemplate(to, content.guestName(), content.subject(), bookingConfirmationTemplateId,
                content.dynamicData(), content.rendered(), "booking_confirmation");
    }

    public QueuedEmail prepareGuestBooking(String to, Long reservationId, String guestToken) {
        BookingContent content = bookingContent(reservationId, guestToken);
        return queued(to, content.subject(), content.rendered(), "booking_confirmation");
    }

    public QueuedEmail bookingNotice(String to, Reservation reservation, String subject, String body,
            String button, String path, Long amount, String status) {
        var details = new ArrayList<HotelEmailTemplateRenderer.DetailRow>();
        details.add(new HotelEmailTemplateRenderer.DetailRow("Mã đặt phòng", reservation.getReservationCode()));
        details.add(new HotelEmailTemplateRenderer.DetailRow("Trạng thái đặt phòng", status));
        details.add(new HotelEmailTemplateRenderer.DetailRow("Nhận phòng", formatStayTime(reservation.getCheckIn())));
        details.add(new HotelEmailTemplateRenderer.DetailRow("Trả phòng", formatStayTime(reservation.getCheckOut())));
        reservation.getRoomTypes().forEach(line -> details.add(new HotelEmailTemplateRenderer.DetailRow(
                "Hạng phòng", line.getRoomType().getTypeName() + " × " + line.getQuantity())));
        if (amount != null) details.add(new HotelEmailTemplateRenderer.DetailRow("Số tiền",
                NumberFormat.getCurrencyInstance(Locale.forLanguageTag("vi-VN")).format(amount)));
        return queued(to, subject + " · " + reservation.getReservationCode(), templateRenderer.bookingNotice(
                subject, reservation.getCustomerProfile().getFullName(), body, details, button,
                normalizedFrontendBaseUrl() + path), "booking_notice");
    }

    public QueuedEmail prepareAuditAlert(String to, String subject, String body) {
        return queued(to, normalizeSubject(subject, "Cảnh báo vận hành"),
                templateRenderer.auditAlert(body), "audit_alert");
    }

    private QueuedEmail queued(String to, String subject,
            HotelEmailTemplateRenderer.RenderedEmail rendered, String purpose) {
        return new QueuedEmail(transactionalFrom, replyToAddress(), hotelName, to, subject,
                rendered.plainText(), rendered.html(), purpose);
    }

    public EmailDeliveryGateway.Receipt sendQueued(QueuedEmail message, String key) throws IOException {
        return transactionalDeliveryGateway.sendTrackedHtml(message.from(), message.replyTo(),
                message.hotelName(), message.to(), message.subject(),
                new HotelEmailTemplateRenderer.RenderedEmail(message.plainText(), message.html()),
                message.purpose(), key);
    }

    public String queuedDeliveryScope() { return transactionalDeliveryGateway.idempotencyScope(); }

    public record QueuedEmail(String from, String replyTo, String hotelName, String to,
            String subject, String plainText, String html, String purpose) {
        @Override public String toString() { return "QueuedEmail[redacted]"; }
    }

    private record BookingContent(String guestName, String subject, Map<String, Object> dynamicData,
            HotelEmailTemplateRenderer.RenderedEmail rendered) {}

    private BookingContent bookingContent(Long reservationId, String guestToken) {
        var reservation = reservationRepository.findByIdWithDetails(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));

        String lookupLink = normalizedFrontendBaseUrl()
                + "/booking/lookup#token="
                + URLEncoder.encode(guestToken, StandardCharsets.UTF_8);
        NumberFormat vnd = NumberFormat.getCurrencyInstance(Locale.forLanguageTag("vi-VN"));

        List<HotelEmailTemplateRenderer.DetailRow> details = new ArrayList<>();
        List<Map<String, Object>> roomTypes = new ArrayList<>();
        details.add(new HotelEmailTemplateRenderer.DetailRow(
                "Mã đặt phòng", reservation.getReservationCode()));
        details.add(new HotelEmailTemplateRenderer.DetailRow(
                "Nhận phòng", formatStayTime(reservation.getCheckIn())));
        details.add(new HotelEmailTemplateRenderer.DetailRow(
                "Trả phòng", formatStayTime(reservation.getCheckOut())));
        reservation.getRoomTypes().stream()
                .map(ReservationRoomTypeResponse::from)
                .forEach(roomType -> {
                    String subtotal = vnd.format(roomType.getSubtotal());
                    details.add(new HotelEmailTemplateRenderer.DetailRow(
                            "Hạng phòng",
                            roomType.getRoomTypeName() + " × " + roomType.getQuantity()
                                    + " · " + subtotal));
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("name", roomType.getRoomTypeName());
                    row.put("quantity", roomType.getQuantity());
                    row.put("subtotal", subtotal);
                    roomTypes.add(row);
                });
        details.add(new HotelEmailTemplateRenderer.DetailRow(
                "Tổng tiền", vnd.format(reservation.getTotalAmount())));

        String guestName = reservation.getCustomerProfile().getFullName();
        Map<String, Object> dynamicData = commonDynamicData();
        dynamicData.put("guest_name", normalizedName(guestName));
        dynamicData.put("reservation_code", reservation.getReservationCode());
        dynamicData.put("check_in", formatStayTime(reservation.getCheckIn()));
        dynamicData.put("check_out", formatStayTime(reservation.getCheckOut()));
        dynamicData.put("room_types", roomTypes);
        dynamicData.put("total_amount", vnd.format(reservation.getTotalAmount()));
        dynamicData.put("lookup_link", lookupLink);

        return new BookingContent(
                guestName,
                "Xác nhận đặt phòng " + reservation.getReservationCode(),
                dynamicData,
                templateRenderer.bookingConfirmation(
                        guestName,
                        details,
                        lookupLink));
    }

    private void sendTransactional(
            String to,
            String subject,
            HotelEmailTemplateRenderer.RenderedEmail rendered,
            String purpose) {
        try {
            sendHtml(transactionalDeliveryGateway, transactionalFrom, to, subject, rendered, purpose);
        } catch (IOException exception) {
            log.warn("Email transport failed purpose={}: {}", purpose, exception.getMessage());
            throw new AppException(ErrorCode.EMAIL_DELIVERY_FAILED);
        }
    }

    private void sendTransactionalTemplate(
            String to,
            String recipientName,
            String subject,
            String dynamicTemplateId,
            Map<String, Object> dynamicData,
            HotelEmailTemplateRenderer.RenderedEmail fallback,
            String purpose) {
        try {
            if (transactionalDeliveryGateway.supportsDynamicTemplates()
                    && dynamicTemplateId != null && !dynamicTemplateId.isBlank()) {
                sendDynamicTemplate(
                        transactionalDeliveryGateway,
                        transactionalFrom,
                        to,
                        recipientName,
                        dynamicTemplateId,
                        dynamicData,
                        purpose);
            } else {
                sendHtml(transactionalDeliveryGateway, transactionalFrom, to, subject, fallback, purpose);
            }
        } catch (IOException exception) {
            log.warn("Email transport failed purpose={}: {}", purpose, exception.getMessage());
            throw new AppException(ErrorCode.EMAIL_DELIVERY_FAILED);
        }
    }

    private void sendVerificationTemplate(String to, String name, String verifyUrl) throws IOException {
        requireEmailAddress(verificationFrom, "spring.sendgrid.from-email");
        requireEmailAddress(to, "recipient");

        Map<String, Object> dynamicData = commonDynamicData();
        dynamicData.put("name", normalizedName(name));
        dynamicData.put("verification_link", verifyUrl);
        dynamicData.put("emailUser", to);
        dynamicData.put("verification_ttl_hours", verificationTtlHours);

        sendDynamicTemplate(
                verificationDeliveryGateway,
                verificationFrom,
                to,
                name,
                templateId,
                dynamicData,
                "verification");
    }

    private void sendDynamicTemplate(
            EmailDeliveryGateway gateway,
            String from,
            String to,
            String recipientName,
            String dynamicTemplateId,
            Map<String, Object> dynamicData,
            String purpose) throws IOException {
        gateway.sendDynamicTemplate(
                from,
                replyToAddress(),
                hotelName,
                to,
                normalizedName(recipientName),
                dynamicTemplateId,
                dynamicData,
                purpose);
    }

    private void sendHtml(
            EmailDeliveryGateway gateway,
            String from,
            String to,
            String subject,
            HotelEmailTemplateRenderer.RenderedEmail rendered,
            String purpose) throws IOException {
        gateway.sendHtml(
                from,
                replyToAddress(),
                hotelName,
                to,
                subject,
                rendered,
                purpose);
    }

    private void restoreVerificationState(
            User user,
            String previousVerificationCode,
            LocalDateTime previousVerificationExpiry) {
        user.setVerificationCode(previousVerificationCode);
        user.setVerificationExpiresAt(previousVerificationExpiry);
        userRepository.save(user);
    }

    private void requireEmailAddress(String value, String property) {
        if (value == null || value.isBlank() || !value.contains("@")) {
            throw new AppException(
                    ErrorCode.EMAIL_DELIVERY_FAILED,
                    "Cấu hình email không hợp lệ: " + property);
        }
    }

    private String replyToAddress() {
        if (hotelEmail != null && hotelEmail.contains("@")) return hotelEmail.trim();
        if (transactionalFrom != null && transactionalFrom.contains("@")) return transactionalFrom.trim();
        return verificationFrom == null ? "" : verificationFrom.trim();
    }

    private Map<String, Object> commonDynamicData() {
        Map<String, Object> dynamicData = new LinkedHashMap<>();
        dynamicData.put("hotel_name", hotelName);
        dynamicData.put("support_email", replyToAddress());
        dynamicData.put("home_url", normalizedFrontendBaseUrl());
        dynamicData.put("current_year", Year.now().getValue());
        return dynamicData;
    }

    private List<String> templateParagraphs(String value) {
        if (value == null || value.isBlank()) return List.of();
        return value.lines()
                .map(String::trim)
                .filter(line -> !line.isBlank())
                .toList();
    }

    private String normalizedName(String value) {
        return value == null || value.isBlank() ? "quý khách" : value.trim();
    }

    private String normalizeSubject(String value, String fallback) {
        String normalized = value == null ? "" : value.replaceAll("[\\r\\n]+", " ").trim();
        if (normalized.isBlank()) normalized = fallback;
        return normalized.length() <= 160 ? normalized : normalized.substring(0, 160);
    }

    private String normalizedFrontendBaseUrl() {
        return frontendBaseUrl.replaceAll("/+$", "");
    }

    private String formatStayTime(LocalDateTime value) {
        return value == null ? "Chưa xác định" : STAY_TIME_FORMAT.format(value);
    }
}
