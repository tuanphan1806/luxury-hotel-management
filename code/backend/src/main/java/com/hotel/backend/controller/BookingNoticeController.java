package com.hotel.backend.controller;

import com.hotel.backend.dto.request.RefundRecipientRequest;
import com.hotel.backend.dto.response.RefundRecipientResponse;
import com.hotel.backend.entity.User;
import com.hotel.backend.service.BookingNoticeService;
import com.hotel.backend.service.IdempotencyService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/api/booking-notices")
@RequiredArgsConstructor
public class BookingNoticeController {
    private final BookingNoticeService notices;
    private final IdempotencyService idempotency;

    @GetMapping("/{id}")
    public BookingNoticeService.GuestView view(@PathVariable long id, @AuthenticationPrincipal User user,
            @RequestHeader(value="X-Notice-Token", required=false) String token) {
        return notices.view(id, user, token);
    }

    @PutMapping("/{id}")
    public RefundRecipientResponse submit(@PathVariable long id, @AuthenticationPrincipal User user,
            @RequestHeader("Idempotency-Key") String requestKey,
            @RequestHeader(value="X-Notice-Token", required=false) String token, @Valid @RequestBody RefundRecipientRequest body) {
        return idempotency.execute(requestKey, "BOOKING_NOTICE_RECIPIENT", idempotency.actorScope(user, token),
                Map.of("noticeId", id, "request", body), "REFUND_RECIPIENT",
                () -> notices.submit(id, user, token, body), RefundRecipientResponse::getRecipientId,
                ignored -> notices.view(id, user, token).recipient());
    }
}
