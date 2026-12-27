package com.hotel.backend.service.chatbot;

import com.hotel.backend.constant.StayPackage;
import com.hotel.backend.pricing.PricingBreakdown;
import com.hotel.backend.pricing.StayPolicyDefinition;
import com.hotel.backend.service.chatbot.ChatbotPublicDataGateway.StayRate;

import java.text.NumberFormat;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Public package explanations. No inventory check, booking mutation or signed quote. */
public final class ChatStayAdvice {
    private static final Pattern DAILY = Pattern.compile("\\b(qua ngay|ngay dem|24\\s*(gio|h|hours?)|daily|full day)\\b");
    private static final Pattern NIGHT = Pattern.compile("\\b(qua dem|goi dem|overnight)\\b");
    private static final Pattern HOURLY = Pattern.compile("\\b(nghi gio|theo gio|goi gio|hourly)\\b");
    private static final Pattern CHECK = Pattern.compile("\\b(nhan phong|tra phong|check[- ]?(in|out))\\b");
    private static final Pattern TIME_QUESTION = Pattern.compile(
            "\\b(may gio|luc nao|khi nao|gio nao|bao lau|tinh goi|tinh them|phu thu|som|tra phong muon|tra muon|gio check|gio vao|"
                    + "what time|when|times?|how long|early|late|extra charge|gio nhan|gio tra)\\b");
    private static final Pattern PRICE = Pattern.compile(
            "\\b(gia(?! (?:dinh|han)\\b)|bao nhieu tien|price|cost|rates?|how much)\\b");
    private static final Pattern SHORT_STAY = Pattern.compile(
            "\\b(?:nghi|thue|o|for) (\\d{1,2}|one|two|three|mot|hai|ba)\\s*(?:gio|tieng|hours?)\\b");
    private static final Pattern FEE = Pattern.compile(
            "\\b(phu phi|phu thu|them phi|them tien|mat phi|tinh phi|tinh tien|extra charge|additional fee)\\b");

    private final boolean english;
    private final LocalDate today;

    public ChatStayAdvice(String locale, LocalDate today) {
        this.english = "en".equals(locale);
        this.today = today;
    }

    public static boolean isRateQuestion(String text) {
        return PRICE.matcher(text).find();
    }

    public static boolean isPolicyQuestion(String text) {
        return DAILY.matcher(text).find() || NIGHT.matcher(text).find() || HOURLY.matcher(text).find()
                || text.contains("goi luu tru") || text.contains("stay packages")
                || CHECK.matcher(text).find() && TIME_QUESTION.matcher(text).find()
                || text.contains("can i stay") && text.contains("hour");
    }

    public static boolean asksAboutTime(String text) {
        return TIME_QUESTION.matcher(text).find() || text.contains("goi nao");
    }

    public static String withPackage(String text, String previous) {
        if (NIGHT.matcher(previous).find()) return text + " overnight";
        if (DAILY.matcher(previous).find()) return text + " daily";
        if (HOURLY.matcher(previous).find()) return text + " hourly";
        return text;
    }

    public static boolean hasPackage(String text) {
        return NIGHT.matcher(text).find() || DAILY.matcher(text).find() || HOURLY.matcher(text).find();
    }

    public static boolean asksAboutCost(String text) {
        return isRateQuestion(text) || FEE.matcher(text).find();
    }

    private String tr(String vi, String en) {
        return english ? en : vi;
    }

    public String explain(String text, List<StayRate> rates, List<LocalTime> times, List<LocalDate> dates,
                          boolean namedRoom, int rooms, int guests, LocalDateTime originalDeparture) {
        if (rates.isEmpty()) {
            return tr("Mình chưa tra được chính sách lưu trú. Bạn vui lòng kiểm tra giờ trên đơn hoặc liên hệ lễ tân.",
                    "Stay policies are unavailable. Please check the times on your booking or contact reception.");
        }
        if (rates.stream().map(StayRate::policy).distinct().count() != 1) {
            return needDetails();
        }
        StayRate rate = rates.get(0);
        StayPolicyDefinition policy = rate.policy();
        var durationMatch = SHORT_STAY.matcher(text);
        if (times.size() == 1 && durationMatch.find()) {
            int hours = switch (durationMatch.group(1)) {
                case "one", "mot" -> 1;
                case "two", "hai" -> 2;
                case "three", "ba" -> 3;
                default -> Integer.parseInt(durationMatch.group(1));
            };
            LocalDateTime start = today.atTime(times.get(0));
            if (hours < 1) return needDetails();
            return preview(rates, start, start.plusHours(hours), namedRoom, rooms, guests, null);
        }
        if (times.size() == 2 && dates.size() <= 2) {
            var day = dates.isEmpty() ? today : dates.get(0);
            var start = day.atTime(times.get(0));
            var end = (dates.size() == 2 ? dates.get(1) : day).atTime(times.get(1));
            if (dates.size() < 2 && ChatClockTimes.rollsOver(text, times.get(0), times.get(1))) {
                end = end.plusDays(1);
            }
            if (!end.isAfter(start) || ChatClockTimes.saysSameDay(text) && !start.toLocalDate().equals(end.toLocalDate())) {
                return tr("Giờ trả phải sau giờ nhận. Bạn xác nhận lại ngày và giờ trả phòng nhé.",
                        "Departure must be after arrival. Please confirm the checkout date and time.");
            }
            if (Duration.between(start, end).toMinutes() > 365L * 1440) return needDetails();
            return preview(rates, start, end, namedRoom, rooms, guests, originalDeparture);
        }
        if (times.size() > 1) {
            return needDetails();
        }
        boolean daily = DAILY.matcher(text).find();
        boolean night = NIGHT.matcher(text).find();
        boolean hourly = HOURLY.matcher(text).find();
        LocalTime arrival = times.isEmpty() ? null : times.get(0);
        if (arrival != null && ChatClockTimes.read(text).departureOnly()) {
            if (text.contains("nhan phong") || text.contains("check in") || text.contains("check-in")) {
                return tr("Với giờ trả ", "For checkout at ") + arrival
                        + tr(", giờ nhận còn tùy ngày nhận và gói lưu trú. Bạn muốn nghỉ theo giờ, qua đêm hay qua ngày?",
                            ", check-in depends on the date and package. Do you prefer hourly, overnight or daily?");
            }
            return tr("Chỉ có giờ trả ", "A checkout time of ") + arrival
                    + tr(" chưa đủ để xác định phụ phí. Bạn nhận phòng ngày nào, lúc mấy giờ và trả ngày nào?",
                            " is insufficient to determine fees. What are the arrival date, time and departure date?");
        }
        StringBuilder answer = new StringBuilder();
        if (hourly || !daily && !night) {
            answer.append(tr("Nghỉ theo giờ · Bạn chọn giờ đến và đi. Giá tùy hạng phòng và thời gian ở.",
                    "Hourly · Choose arrival and departure times. Rates depend on the room and length of stay."));
        }
        if (night || !daily && !hourly) {
            line(answer, overnight(rate, arrival));
        }
        if (daily || !night && !hourly) {
            LocalTime start = arrival == null ? LocalTime.of(15, 0) : arrival;
            line(answer, tr("Ngày đêm (qua ngày) · Mỗi chu kỳ ", "Daily · Each cycle lasts ")
                    + duration(policy.dailyDurationMinutes()) + tr(" từ lúc nhận phòng. ", " from arrival. ")
                    + start + " → " + start.plusMinutes(policy.dailyDurationMinutes())
                    + (policy.dailyDurationMinutes() == 1440 ? tr(" hôm sau.", " the next day.") : "."));
        }
        if ((hourly || night || !daily) && policy.overnightEarlyMorningEnd().isAfter(LocalTime.MIDNIGHT)) {
            String minimum = policy.earlyMorningOvernightMinimumMinutes() > 0
                    ? tr(" và ở từ ", " and staying at least ") + duration(policy.earlyMorningOvernightMinimumMinutes()) : "";
            line(answer, tr("Nhận từ 00:00 đến trước ", "Arrivals from 00:00 until before ")
                    + policy.overnightEarlyMorningEnd() + minimum
                    + tr(" áp dụng quy tắc qua đêm kể cả khi nghỉ ngắn.", " use overnight rules even for short stays."));
        }
        if (text.contains("som") || text.contains("muon") || text.contains("early") || text.contains("late")) {
            line(answer, tr("Nhận sớm hoặc trả muộn có thể phát sinh phụ phí và cần lễ tân xác nhận. Bạn dự kiến nhận, trả ngày nào và lúc nào?",
                    "Early check-in or late checkout may incur an extra charge and requires reception approval. What are your arrival and departure dates and times?"));
        }
        line(answer, tr("Đã đặt phòng? Vui lòng theo giờ trên đơn và hỏi lễ tân nếu muốn ở thêm.",
                "Already booked? Follow your booking times and ask reception about extensions."));
        return answer.toString();
    }

    private String overnight(StayRate rate, LocalTime arrival) {
        var policy = rate.policy();
        String intro = tr("Qua đêm · Tối đa ", "Overnight · Up to ") + duration(policy.overnightMaximumMinutes())
                + tr(" trong gói, muộn nhất ", " included, until ") + policy.overnightHardCheckoutTime()
                + tr(" sáng. ", " in the morning. ");
        if (arrival != null) {
            if (arrival.isBefore(policy.overnightStartTime()) && !arrival.isBefore(policy.overnightEarlyMorningEnd())) {
                return intro + tr("Đến trước ", "Arriving before ") + policy.overnightStartTime()
                        + tr(" có thể phát sinh phụ phí. Bạn dự kiến trả lúc nào?", " may cost extra. When do you plan to leave?");
            }
            return intro + nightExample(rate, arrival) + ".";
        }
        LocalTime start = policy.overnightStartTime();
        return intro + nightExample(rate, start) + ", " + nightExample(rate, start.plusHours(1))
                + ", " + nightExample(rate, start.plusHours(2)) + ", " + nightExample(rate, start.plusHours(3)) + ".";
    }

    private String nightExample(StayRate rate, LocalTime arrival) {
        // Ask the engine for the entitlement for a stay spanning midnight, without reproducing its fee logic.
        LocalDateTime start = today.atTime(arrival);
        LocalDateTime end = arrival.isBefore(rate.policy().overnightEarlyMorningEnd())
                ? start.plusMinutes(Math.max(1, rate.policy().earlyMorningOvernightMinimumMinutes()))
                : today.plusDays(1).atStartOfDay();
        return arrival + " → " + rate.preview(start, end).packageIncludedCheckout().toLocalTime();
    }

    private String preview(List<StayRate> rates, LocalDateTime start, LocalDateTime end,
                           boolean namedRoom, int rooms, int guests, LocalDateTime originalDeparture) {
        boolean quote = namedRoom && rates.size() == 1;
        if (namedRoom && !quote) return needDetails();
        if (quote && guests > rates.get(0).rate().maxGuests() * rooms) {
            return rates.get(0).rate().maxGuests() + tr(" khách là số tối đa mỗi phòng. Hãy chọn thêm phòng hoặc đổi hạng.",
                    " guests maximum per room. Please add rooms or choose another room type.");
        }
        if (quote && guests < rooms) {
            return tr("Cần ít nhất một khách mỗi phòng. Bạn cho mình biết số khách và cách chia phòng nhé.",
                    "Each room needs at least one guest. How many guests will be in each room?");
        }
        List<PricingBreakdown> quotes = rates.stream()
                .map(rate -> rate.preview(start, end, quote ? rooms : 1, quote ? guests : 1)).toList();
        PricingBreakdown first = quotes.get(0);
        if (quotes.stream().anyMatch(q -> q.appliedPackage() != first.appliedPackage()
                || q.chargedExtraUnits() != first.chargedExtraUnits()
                || !q.packageIncludedCheckout().equals(first.packageIncludedCheckout()))) {
            return needDetails();
        }
        String label = switch (first.appliedPackage()) {
            case DAILY -> tr("Ngày đêm", "Daily") + " (" + duration(rates.get(0).policy().dailyDurationMinutes()) + ")";
            case OVERNIGHT -> tr("Qua đêm", "Overnight");
            case HOURLY -> tr("Nghỉ theo giờ", "Hourly");
        };
        long days = end.toLocalDate().toEpochDay() - start.toLocalDate().toEpochDay();
        String result = start.toLocalTime() + " → " + end.toLocalTime()
                + (days == 0 ? "" : days == 1 ? tr(" hôm sau", " next day") : " (+" + days + tr(" ngày)", " days)"))
                + " · " + label + ". ";
        if (first.packageCycles() > 1) {
            result += first.packageCycles() + tr(" chu kỳ tính giá. ", " billing cycles. ");
        }
        if (first.appliedPackage() == StayPackage.OVERNIGHT) {
            result += tr("Gói cơ bản đến ", "The base rate covers up to ") + first.packageIncludedCheckout().toLocalTime() + ". ";
        }
        if (first.packageCycles() > 1 && first.remainderMinutes() > 0) {
            result += tr("Phần thời gian ngoài gói đầu tính theo chu kỳ tiếp theo.",
                    "The time beyond the initial package is billed as an additional cycle.");
        } else {
            result += first.chargedExtraUnits() == 0
                    ? tr("Không tính thêm phí giờ.", "No extra time charge.")
                    : tr("Có tính thêm phí giờ.", "An extra time charge applies.");
        }
        if (quote) {
            var money = NumberFormat.getIntegerInstance(Locale.forLanguageTag("vi-VN"));
            result += tr(" Giá tham khảo cho ", " Estimated price for ") + rooms
                    + tr(" phòng, ", rooms == 1 ? " room, " : " rooms, ") + guests
                    + tr(" khách là ", guests == 1 ? " guest is " : " guests is ")
                    + money.format(first.lineTotalBeforeServices()) + " đ";
            if (first.extraGuestCharge().signum() > 0) {
                result += tr(", gồm phụ thu khách ", ", including extra guest charges of ")
                        + money.format(first.extraGuestCharge()) + " đ";
            }
            result += ".";
            if (originalDeparture != null && originalDeparture.isAfter(start) && originalDeparture.isBefore(end)) {
                var current = rates.get(0).preview(start, originalDeparture, rooms, guests);
                var difference = first.lineTotalBeforeServices().subtract(current.lineTotalBeforeServices());
                result += tr(" Chênh lệch so với giờ cũ ", " Difference from the original time ")
                        + money.format(difference) + " đ.";
            }
        } else {
            result += tr(" Bạn muốn tính giá cho hạng phòng nào?", " Which room type should I price?");
        }
        return result + tr(" Bạn kiểm tra tình trạng phòng và giá cuối cùng trên trang đặt phòng. Đổi giờ trên đơn cần được xác nhận.",
                " Check the final price on the booking page. Changes to an existing stay require confirmation.");
    }

    private String duration(int minutes) {
        return minutes % 60 == 0 ? minutes / 60 + tr(" giờ", " hours") : minutes + tr(" phút", " minutes");
    }

    private String needDetails() {
        return tr("Bạn cho mình biết hạng phòng và ngày giờ đến, đi để kiểm tra đúng gói nhé.",
                "Please specify the room type and both arrival and departure dates and times.");
    }

    private void line(StringBuilder answer, String text) {
        if (!answer.isEmpty()) answer.append('\n');
        answer.append(text);
    }
}
