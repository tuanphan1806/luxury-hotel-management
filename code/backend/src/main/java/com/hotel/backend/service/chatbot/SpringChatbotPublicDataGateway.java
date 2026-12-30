package com.hotel.backend.service.chatbot;

import com.hotel.backend.dto.response.AvailabilityResponse;
import com.hotel.backend.dto.response.FacilityResponse;
import com.hotel.backend.dto.response.GalleryResponse;
import com.hotel.backend.dto.response.RoomTypeResponse;
import com.hotel.backend.entity.RoomRateProfile;
import com.hotel.backend.pricing.PricingDefinitionFactory;
import com.hotel.backend.pricing.PricingEngine;
import com.hotel.backend.repository.RoomRateProfileRepository;
import com.hotel.backend.service.FacilityService;
import com.hotel.backend.service.GalleryService;
import com.hotel.backend.service.ReservationService;
import com.hotel.backend.service.RoomTypeService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
public class SpringChatbotPublicDataGateway implements ChatbotPublicDataGateway {

    private final RoomTypeService roomTypeService;
    private final FacilityService facilityService;
    private final GalleryService galleryService;
    private final ReservationService reservationService;
    private final RoomRateProfileRepository rates;
    private final PricingDefinitionFactory definitions;
    private final PricingEngine pricingEngine;

    @Override
    @Transactional(readOnly = true)
    public List<StayRate> getStayRates() {
        var ids = getRoomTypes().stream().map(RoomTypeResponse::getId).toList();
        if (ids.isEmpty()) {
            return List.of();
        }
        // Apply the same single-effective-version rule as the public catalogue, even at a rate cutover.
        var byRoom = rates.findEffectiveByRoomTypeIds(ids, Instant.now()).stream()
                .collect(Collectors.groupingBy(profile -> profile.getRoomType().getId()));
        return ids.stream()
                .filter(id -> byRoom.containsKey(id) && byRoom.get(id).size() == 1)
                .map(id -> stayRate(byRoom.get(id).get(0)))
                .toList();
    }

    private StayRate stayRate(RoomRateProfile profile) {
        return new StayRate(profile.getRoomType().getTypeName(), profile.getRoomType().getTypeNameEn(),
                definitions.roomRate(profile), definitions.stayPolicy(profile.getStayPolicyVersion()), pricingEngine);
    }

    @Override
    public List<RoomTypeResponse> getRoomTypes() {
        return roomTypeService.getAll();
    }

    @Override
    public List<FacilityResponse> getFacilities() {
        return facilityService.getAll();
    }

    @Override
    public List<GalleryResponse> getGalleries() {
        return galleryService.getAll();
    }

    @Override
    public List<AvailabilityResponse> getAvailability(LocalDateTime checkIn, LocalDateTime checkOut) {
        return reservationService.checkAvailability(checkIn, checkOut);
    }
}
