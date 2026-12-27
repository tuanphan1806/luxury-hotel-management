package com.hotel.backend.service.chatbot;

import java.util.regex.Pattern;

/**
 * The subject is independent of a booking command. A package name can qualify a
 * question about e.g. WiFi without turning it into a question about check-in.
 * Only public informational subjects may accompany a new booking draft.
 */
public enum ChatTopics {
    PRIVATE(false, "danh sach khach|khach dang o|guest list|other guests|don khac cua toi"),
    ABANDON(false, "khong (?:muon )?dat(?: phong)? nua|thoi khong dat|huy yeu cau|huy ban nhap|cancel request|cancel draft|never mind"),
    TRANSFER(false, "chuyen du|chuyen (?:khoan |tien )?(?:thua|nhieu hon)|khoan du|du tien coc|overpaid|overpayment|"
            + "sai noi dung|nham noi dung|sai ma chuyen khoan|wrong reference|qr (?:da )?het han|het han qr|expired qr"),
    HOLD(false, "giu phong|giu cho|phong duoc giu|room hold|hold my room|reserve the room"),
    CONFIRMATION(false, "email xac nhan|thu xac nhan|confirmation email|tu xac nhan|automatically confirmed|"
            + "da thanh toan du|paid in full"),
    CANCELLATION(false, "mat coc|chinh sach hoan|chinh sach huy|dieu kien huy|hoan coc|hoan tien coc|cancellation policy|"
            + "deposit refund|refundable|den muon|nhan phong muon|late arrival"),
    DEPOSIT(true, "tien coc|muc coc|dat coc|can coc|thanh toan coc|nop coc|coc bao nhieu|deposit"),
    BREAKFAST(true, "bua sang|an sang|breakfast"),
    SMOKING(true, "khong hut thuoc|non[- ]smoking|smoke[- ]free"),
    LONG_STAY(true, "theo thang|thue thang|monthly"),
    PARKING(true, "de xe|dau xe|do xe|gui xe|parking"),
    WIFI(true, "wifi|wi-fi"),
    OCCUPANCY(true, "suc chua|toi da (?:may|bao nhieu)|may khach|may nguoi|o duoc bao nhieu|phu thu khach|"
            + "co (?:cho|phong) .{0,32}cho \\d+ (?:nguoi|khach)|co cho cho|capacity|how many guests|extra guest"),
    TIMING(true, "may h|may gio|gio nhan|gio tra|nhan luc|tra luc|tu luc nao|tinh goi|goi nao|tinh them|"
            + "nhan \\d{1,2}[h:]|tra \\d{1,2}[h:]|what time|how long|early check[- ]?in|late check[- ]?out"),
    OTHER(true, "(?!)");

    private final Pattern pattern;
    public final boolean combinable;

    ChatTopics(boolean combinable, String phrases) {
        this.combinable = combinable;
        this.pattern = Pattern.compile("\\b(?:" + phrases + ")\\b");
    }

    public boolean matches(String normalized) {
        return pattern.matcher(normalized).find();
    }

    public static ChatTopics subject(String text) {
        for (ChatTopics topic : values()) {
            if (topic.matches(text)) return topic;
        }
        return OTHER;
    }
}
