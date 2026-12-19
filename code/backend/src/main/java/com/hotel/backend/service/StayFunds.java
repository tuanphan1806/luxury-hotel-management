package com.hotel.backend.service;

import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import java.util.LinkedHashMap;
import java.util.Map;

/** Projections only. The payment, refund and issued folio rows remain the source of truth. */
final class StayFunds {
    private StayFunds() {}

    record Balance(long difference, long due, long surplus, long groupSurplus) {}

    static Balance balance(long cost, long applicable, long privateSurplus) {
        long difference = Math.subtractExact(cost, applicable);
        long group = Math.addExact(difference, privateSurplus);
        return new Balance(difference, Math.max(0, group), Math.max(privateSurplus, -difference), Math.max(0, -group));
    }

    static long cap(long cost, long paid, long eligible) {
        return Math.max(0, Math.min(eligible, cost - paid));
    }

    static long sum(Map<String, Long> byPayment) {
        return byPayment.values().stream().reduce(0L, Math::addExact);
    }

    // Retain existing reservations first. The input order is the stable receipt
    // order from RoomFolioPayments, independent of channel and JSON key ordering.
    static Map<String, Long> assign(Map<String, Long> previous, Map<String, Long> free, long target) {
        Map<String, Long> result = new LinkedHashMap<>();
        long left = target;
        for (var id : free.keySet()) {
            long keep = Math.min(left, previous.getOrDefault(id, 0L));
            if (keep > 0) result.put(id, keep);
            left -= keep;
        }
        for (var source : free.entrySet()) {
            long take = Math.min(left, source.getValue());
            if (take > 0) result.merge(source.getKey(), take, Math::addExact);
            left -= take;
        }
        if (left != 0 || target < 0) throw new AppException(ErrorCode.INVALID_REQUEST, "Tiền chung không đủ. Hãy kiểm tra lại phiếu.");
        return result;
    }

    static Map<String, Long> increase(Map<String, Long> previous, Map<String, Long> next) {
        Map<String, Long> result = new LinkedHashMap<>();
        next.forEach((id, amount) -> {
            long delta = amount - previous.getOrDefault(id, 0L);
            if (delta > 0) result.put(id, delta);
        });
        return result;
    }
}
