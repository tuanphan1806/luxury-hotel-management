package com.hotel.backend.service;

import com.hotel.backend.constant.PaymentProviderEventStatus;
import com.hotel.backend.entity.PaymentProviderEvent;
import com.hotel.backend.repository.PaymentProviderEventRepository;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PaymentProviderEventClaimTest {
    private final PaymentProviderEventRepository rows = mock(PaymentProviderEventRepository.class);
    private final PaymentProviderEventService events = new PaymentProviderEventService(rows);

    @Test
    void anotherWorkerCannotOwnTheSameClaimOrSkipItsRetryDeadline() {
        var stale = PaymentProviderEvent.builder().id("qa").status(PaymentProviderEventStatus.RECEIVED).build();
        var row = PaymentProviderEvent.builder().id("qa").status(PaymentProviderEventStatus.PROCESSING)
                .lastAttemptAtUtc(Instant.now()).processingAttempts(2).build();
        when(rows.findByIdForUpdate("qa")).thenReturn(Optional.of(row));
        when(rows.saveAndFlush(any())).thenReturn(row);
        assertNull(events.startProcessing(stale));
        row.setStatus(PaymentProviderEventStatus.FAILED_RETRYABLE);
        row.setNextRetryAtUtc(Instant.now().plusSeconds(30));
        assertNull(events.startProcessing(stale));
        assertEquals(2, row.getProcessingAttempts());
        row.setNextRetryAtUtc(Instant.now().minusSeconds(1));
        assertSame(row, events.startProcessing(stale));
        assertEquals(3, row.getProcessingAttempts());
        events.markRetryable("qa", 2, new IllegalStateException("late rollback"));
        assertEquals(PaymentProviderEventStatus.PROCESSING, row.getStatus());
        assertNull(row.getNextRetryAtUtc());
        verify(rows, times(1)).saveAndFlush(row);
        events.markRetryable("qa", 3, new IllegalStateException("current rollback"));
        assertEquals(PaymentProviderEventStatus.FAILED_RETRYABLE, row.getStatus());
        assertTrue(row.getNextRetryAtUtc().isAfter(Instant.now()));
    }
}
