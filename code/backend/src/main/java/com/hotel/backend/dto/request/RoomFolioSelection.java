package com.hotel.backend.dto.request;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import java.util.Map;

public record RoomFolioSelection(@NotNull List<@NotNull @Valid Units> services,
                                 @PositiveOrZero @JsonDeserialize(using = ExactIntegerDeserializer.Primitive.class) long additionalFee,
                                 @PositiveOrZero Long useCredit,
                                 @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                 Map<Long, RoomSnapshot> expectedRooms) {
    public record RoomSnapshot(Long roomId, Long version) {}
    public record Units(@NotNull @Positive Long orderId, @Positive int quantity) {}
}
