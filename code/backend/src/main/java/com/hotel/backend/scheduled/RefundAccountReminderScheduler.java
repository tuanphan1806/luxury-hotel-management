package com.hotel.backend.scheduled;

import org.springframework.data.domain.PageRequest;
import com.hotel.backend.service.ReservationCancellationService;
import com.hotel.backend.repository.ReservationRestorationRepository;
import com.hotel.backend.entity.ReservationRestoration;
import com.hotel.backend.repository.PaymentRefundRepository;
import com.hotel.backend.service.BookingNoticeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.*;

@Component
@RequiredArgsConstructor
@Slf4j
public class RefundAccountReminderScheduler {
    private final PaymentRefundRepository refunds;
    private final BookingNoticeService notices;
    private final ReservationRestorationRepository restorations;
    private final ReservationCancellationService cancellations;

    @Scheduled(fixedDelayString="${app.reservation.restoration-expiry-interval-ms:60000}", initialDelayString="${app.maintenance.startup-delay-ms:60000}")
    public void expireRestorations() {
        var due = restorations.dueBookingIds(ReservationRestoration.Status.PENDING,
                Instant.now(), PageRequest.of(0, 100));
        for (var bookingId : due) {
            try { cancellations.expireDueRequest(bookingId); }
            catch (RuntimeException e) { log.error("Could not expire restoration for booking {}", bookingId, e); }
        }
    }
    @Value("${app.refund.notice-first-hours:48}") private long firstHours;
    @Value("${app.refund.contact-after-days:30}") private long contactDays;
    @Scheduled(fixedDelayString="${app.refund.reminder-interval-ms:3600000}", initialDelayString="${app.maintenance.startup-delay-ms:60000}")
    public void remindCustomers() {
        var now = Instant.now();
        for (var id : refunds.reminderCandidates(now.minus(Duration.ofDays(Math.max(1, contactDays))),
                now.minus(Duration.ofHours(Math.max(1, firstHours))))) {
            try { notices.remind(id); }
            catch (RuntimeException e) { log.error("Could not queue refund reminder for {}", id, e); }
        }
    }
}
