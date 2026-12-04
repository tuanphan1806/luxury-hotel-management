package com.hotel.backend.service;

import com.hotel.backend.repository.InventoryWindow;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Booked and held quantities at the same instant of highest occupancy. */
public record InventoryPeak(int booked, int held) {
    public static final InventoryPeak EMPTY = new InventoryPeak(0, 0);

    public int occupied() {
        return booked + held;
    }

    private InventoryPeak add(InventoryPeak change) {
        return new InventoryPeak(booked + change.booked, held + change.held);
    }

    public static Map<Long, InventoryPeak> byRoomType(
            List<InventoryWindow> windows, LocalDateTime start, LocalDateTime end) {
        Map<Long, TreeMap<LocalDateTime, InventoryPeak>> changes = new HashMap<>();
        for (InventoryWindow window : windows) {
            LocalDateTime from = window.getWindowStart().isBefore(start) ? start : window.getWindowStart();
            LocalDateTime to = window.getWindowEnd().isAfter(end) ? end : window.getWindowEnd();
            if (!from.isBefore(to)) {
                continue;
            }
            int quantity = window.getQuantity();
            InventoryPeak enter = window.getHeld() ? new InventoryPeak(0, quantity) : new InventoryPeak(quantity, 0);
            var timeline = changes.computeIfAbsent(window.getRoomTypeId(), key -> new TreeMap<>());
            timeline.merge(from, enter, InventoryPeak::add);
            timeline.merge(to, new InventoryPeak(-enter.booked, -enter.held), InventoryPeak::add);
        }
        Map<Long, InventoryPeak> peaks = new HashMap<>();
        changes.forEach((type, timeline) -> {
            InventoryPeak current = EMPTY;
            InventoryPeak peak = EMPTY;
            // Changes at the same time are combined, so a checkout and an arrival
            // at one boundary never occupy the same half-open interval twice.
            for (InventoryPeak change : timeline.values()) {
                current = current.add(change);
                if (current.occupied() > peak.occupied()) {
                    peak = current;
                }
            }
            peaks.put(type, peak);
        });
        return peaks;
    }
}
