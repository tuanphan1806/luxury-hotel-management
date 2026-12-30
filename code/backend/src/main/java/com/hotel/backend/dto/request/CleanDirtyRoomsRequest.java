package com.hotel.backend.dto.request;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

import java.util.List;

public record CleanDirtyRoomsRequest(@NotEmpty List<@Valid @NotNull RoomVersion> rooms) {
    public record RoomVersion(@NotNull @Positive Long id, @NotNull @PositiveOrZero Long version) {}
}
