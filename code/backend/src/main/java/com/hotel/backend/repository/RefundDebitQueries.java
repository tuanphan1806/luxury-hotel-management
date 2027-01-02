package com.hotel.backend.repository;

import com.hotel.backend.constant.PaymentProviderEventStatus;
import com.hotel.backend.entity.PaymentProviderEvent;

import java.util.Collection;
import java.util.List;

/** Evidence used to guard payouts and review a cancellation. Each read is a single statement. */
public interface RefundDebitQueries {
    boolean hasDebitEvidence(String code, Collection<PaymentProviderEventStatus> statuses);

    List<PaymentProviderEvent> lockMovements(String code);

    List<PaymentProviderEvent> cancellationDebits(String code);

    List<PaymentProviderEvent> unallocatedDebits(String code, String own);

    boolean hasOutgoingRefundEvidence(String code);
}
