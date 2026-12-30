package com.hotel.backend.service.chatbot;

import com.hotel.backend.dto.response.AvailabilityResponse;
import com.hotel.backend.dto.response.FacilityResponse;
import com.hotel.backend.dto.response.GalleryResponse;
import com.hotel.backend.dto.response.RoomTypeResponse;

import com.hotel.backend.pricing.PricingBreakdown;
import com.hotel.backend.pricing.PricingEngine;
import com.hotel.backend.pricing.PricingRequest;
import com.hotel.backend.pricing.RoomRateDefinition;
import com.hotel.backend.pricing.StayPolicyDefinition;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Read-only public hotel data used by the chatbot.
 *
 * <p>The chatbot uses this port instead of issuing HTTP requests back into
 * the same Spring process. It therefore stays reliable during a cold start
 * and does not consume another servlet connection for in-process data.</p>
 */
public interface ChatbotPublicDataGateway {

    List<RoomTypeResponse> getRoomTypes();

    /** Only current, publicly bookable rates. Calculating an example does not create a quote or a hold. */
    List<StayRate> getStayRates();

    record StayRate(String name, String englishName, RoomRateDefinition rate,
                    StayPolicyDefinition policy, PricingEngine engine) {
        public PricingBreakdown preview(LocalDateTime arrival, LocalDateTime departure) {
            return preview(arrival, departure, 1, 1);
        }

        public PricingBreakdown preview(LocalDateTime arrival, LocalDateTime departure, int rooms, int guests) {
            return engine.calculate(new PricingRequest(arrival, departure, rooms, guests), rate, policy);
        }
    }

    List<FacilityResponse> getFacilities();

    List<GalleryResponse> getGalleries();

    List<AvailabilityResponse> getAvailability(LocalDateTime checkIn, LocalDateTime checkOut);
}
