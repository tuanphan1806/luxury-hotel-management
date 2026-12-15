package com.hotel.backend.scheduled;

import com.hotel.backend.service.PaymentProviderEventService;
import com.hotel.backend.service.SePayService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Drains only receipts already persisted locally, including in webhook-only installations. */
@Slf4j
@Component
@RequiredArgsConstructor
public class SePayRecoveryScheduler {
    private final PaymentProviderEventService events;
    private final SePayService payments;

    @Scheduled(fixedDelay = 15000, initialDelay = 5000)
    public void resumeInterrupted() {
        for (int i = 0; i < 20; i++) {
            var claim = events.claimInterrupted();
            if (claim.isEmpty()) return;
            try {
                payments.recoverInterrupted(claim.get());
            } catch (RuntimeException failure) {
                // The transaction callback schedules the next attempt after rollback.
                log.error("Interrupted SePay event requires retry, eventId={} failure={}",
                        claim.get().getId(), failure.getClass().getSimpleName());
            }
        }
    }
}
