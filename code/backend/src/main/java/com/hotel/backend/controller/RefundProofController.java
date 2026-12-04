package com.hotel.backend.controller;

import com.hotel.backend.entity.User;
import com.hotel.backend.service.RefundProofReader;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class RefundProofController {
    private final RefundProofReader proofs;

    @GetMapping("/api/refund-proofs/{id}")
    public ResponseEntity<byte[]> read(@PathVariable long id, @AuthenticationPrincipal User user,
            @RequestHeader(value = "X-Guest-Token", required = false) String guestToken) {
        var proof = proofs.read(id, user, guestToken);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType(proof.type()))
                .header("X-Content-Type-Options", "nosniff").body(proof.bytes());
    }
}
