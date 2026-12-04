package com.hotel.backend.repository;

import java.time.LocalDateTime;

/** A protected stay interval for a booked or temporarily held quantity. */
public interface InventoryWindow {
    Long getRoomTypeId();
    LocalDateTime getWindowStart();
    LocalDateTime getWindowEnd();
    int getQuantity();
    boolean getHeld();
}
