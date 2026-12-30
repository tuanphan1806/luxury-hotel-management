package com.hotel.backend.dto.request;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record RoomSaleRequest(@NotNull Boolean sellable, @Size(max = 300) String reason) {
}
