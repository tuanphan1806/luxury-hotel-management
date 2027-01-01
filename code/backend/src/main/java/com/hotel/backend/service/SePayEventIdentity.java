package com.hotel.backend.service;

import com.hotel.backend.config.SePayConfig;
import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.entity.PaymentProviderEvent;
import com.hotel.backend.entity.SePaySupplement;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;

@Component
@RequiredArgsConstructor
public class SePayEventIdentity {

    private static final ZoneId HOTEL_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter PROVIDER_LOCAL_DATE_TIME =
            new DateTimeFormatterBuilder()
                    .appendPattern("uuuu-MM-dd HH:mm:ss")
                    .optionalStart()
                    .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
                    .optionalEnd()
                    .toFormatter(Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);

    private final SePayConfig config;

    public String merchantAccountId(String accountNumber) {
        if (hasText(config.getApiBankAccountId())) {
            return config.getApiBankAccountId().trim();
        }
        String normalized = normalizeAccount(accountNumber);
        return "acct:" + sha256(normalized).substring(0, 32);
    }

    /** Canonical order required by the provider-event contract. */
    public String canonicalDedupKey(
            String merchantAccountId,
            String providerReference,
            String providerEventId,
            String providerTxnId,
            String payloadHash,
            String transferType,
            Long receivedAmount,
            String providerOccurredAt,
            String normalizedContent) {
        String namespace;
        String identity;
        if (hasText(providerEventId) && !providerEventId.startsWith("missing-")) {
            namespace = "event";
            identity = providerEventId.trim();
        } else if (hasText(providerTxnId)) {
            namespace = "txn";
            identity = providerTxnId.trim();
        } else {
            namespace = "payload";
            identity = sha256(String.join("|",
                    value(merchantAccountId),
                    value(transferType).trim().toLowerCase(Locale.ROOT),
                    String.valueOf(receivedAmount != null ? receivedAmount : 0L),
                    normalizeProviderDate(providerOccurredAt),
                    value(normalizedContent).trim().replaceAll("\\s+", " ")
                            .toUpperCase(Locale.ROOT)));
        }
        return namespace + ":" + sha256(String.join("|",
                PaymentProvider.SEPAY.name(),
                value(merchantAccountId),
                identity));
    }

    public String stableProviderReference(
            String providerReference,
            String accountNumber,
            String transferType,
            Long amount,
            Long accumulated,
            String transactionDate,
            String content) {
        if (hasText(providerReference)) {
            // SePay does not guarantee that a bank reference is globally unique.
            // Scope it with the receiving account and the transaction attributes
            // that are stable across webhook and API v2 reconciliation.
            String scopedReference = sha256(String.join("|",
                    normalizeAccount(accountNumber),
                    bankReference(providerReference),
                    value(transferType).trim().toLowerCase(Locale.ROOT),
                    String.valueOf(amount != null ? amount : 0L),
                    normalizeProviderDate(transactionDate)));
            return "SEPAY-REF-" + scopedReference.substring(0, 48);
        }
        String fingerprint = sha256(String.join("|",
                normalizeAccount(accountNumber),
                String.valueOf(amount != null ? amount : 0L),
                String.valueOf(accumulated != null ? accumulated : 0L),
                normalizeProviderDate(transactionDate),
                value(content).trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT)));
        // Preserve the existing inbound key. Legacy outbound aliases are
        // still readable, but can no longer claim the opposite direction.
        return ("out".equalsIgnoreCase(transferType) ? "SEPAY-FP-OUT-" : "SEPAY-FP-")
                + fingerprint.substring(0, 48);
    }

    public Instant parseProviderOccurredAt(String rawValue) {
        if (!hasText(rawValue)) return null;
        String trimmed = rawValue.trim();
        try {
            return OffsetDateTime.parse(trimmed, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                    .toInstant();
        } catch (Exception ignored) {
            // Continue with SePay local bank time below.
        }
        try {
            String localValue = trimmed.replace('T', ' ');
            return LocalDateTime.parse(localValue, PROVIDER_LOCAL_DATE_TIME)
                    .atZone(HOTEL_ZONE)
                    .toInstant();
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Ignore only JSON whitespace outside strings, after raw-body authentication and strict parsing. */
    String compactHash(byte[] raw) {
        byte[] compact = new byte[raw.length];
        boolean quoted = false, escaped = false;
        int length = 0;
        for (byte b : raw) {
            if (!quoted && (b == ' ' || b == '\n' || b == '\r' || b == '\t')) continue;
            compact[length++] = b;
            if (escaped) escaped = false;
            else if (quoted && b == '\\') escaped = true;
            else if (b == '"') quoted = !quoted;
        }
        return sha256(length == raw.length ? raw : java.util.Arrays.copyOf(compact, length));
    }

    boolean samePayload(PaymentProviderEvent stored, PaymentProviderEvent original) {
        if (original == null || !hasText(stored.getPayloadHash())) return false;
        return stored.getPayloadHash().equals(original.getPayloadHash())
                || (hasText(original.getCompactPayloadHash()) &&
                    (original.getCompactPayloadHash().equals(stored.getPayloadHash())
                     || original.getCompactPayloadHash().equals(stored.getCompactPayloadHash())));
    }

    // Include the raw digest and each independently persisted fact. A retry may update its
    // lease, diagnostic message or status, but none of those can certify an old amount.
    String receiptHash(PaymentProviderEvent event) {
        StringBuilder input = new StringBuilder("sepay-v1");
        for (Object field : new Object[] { event.getProvider(), event.getProviderEventId(), event.getProviderTxnId(),
                event.getMerchantAccountId(), event.getAccountNumberMasked(), event.getBankReferenceCode(),
                event.getProviderReference(), event.getTransferType(), event.getAmount(), event.getPaymentCode(),
                event.getRefundAttempt(), event.getProviderOccurredAt(), micros(event.getProviderOccurredAtUtc()),
                micros(event.getReceivedAtUtc()), event.getPayloadHash(), event.getCompactPayloadHash() }) {
            if (field == null) input.append("-1:");
            else input.append(field.toString().length()).append(':').append(field);
        }
        // Preserve the digest format of all pre-upgrade and single-code receipts.
        if (event.getMixedRefundHash() != null) input.append("|mixed:").append(event.getMixedRefundHash());
        return sha256(input.toString());
    }

    private Instant micros(Instant value) {
        return value == null ? null : value.plusNanos(500).truncatedTo(ChronoUnit.MICROS);
    }

    boolean verified(PaymentProviderEvent event) {
        return event.getVerifiedReceiptHash() != null && event.getVerifiedReceiptHash().equals(receiptHash(event));
    }

    // A second signed debit can settle a refund while a different amount is still under review.
    // The earlier movement remains unallocated. Never use an alias, a missing fact or a changed
    // recipient as proof that the signed receipts describe two independent bank transfers.
    boolean independentDebit(PaymentProviderEvent prior, PaymentProviderEvent next) {
        return identifiedDebit(prior) && identifiedDebit(next)
                && prior.getMerchantAccountId().equals(next.getMerchantAccountId())
                && prior.getPaymentCode().equals(next.getPaymentCode())
                && Objects.equals(prior.getRefundAttempt(), next.getRefundAttempt())
                && !prior.getAmount().equals(next.getAmount())
                && !prior.getProviderTxnId().equals(next.getProviderTxnId())
                && !bankReference(prior.getBankReferenceCode()).equals(bankReference(next.getBankReferenceCode()));
    }

    // Use the same normalization as the scoped lookup. The signed fields and
    // the stored receipt digest always retain the provider's original spelling.
    private String bankReference(String raw) {
        return hasText(raw) ? raw.trim().toUpperCase(Locale.ROOT) : null;
    }

    private boolean identifiedDebit(PaymentProviderEvent event) {
        return event != null && event.getProvider() == PaymentProvider.SEPAY
                && "out".equalsIgnoreCase(event.getTransferType()) && event.getAmount() != null && event.getAmount() > 0
                && hasText(event.getMerchantAccountId()) && hasText(event.getPaymentCode())
                && hasText(event.getBankReferenceCode()) && hasText(event.getProviderTxnId())
                && event.getProviderTxnId().matches("[1-9][0-9]*")
                && event.getProviderTxnId().equals(event.getProviderEventId())
                && knownTime(event) != null && verified(event);
    }

    /** A matching digest identifies the original bytes, not the correctness of a historical row. */
    boolean consistentDebit(PaymentProviderEvent stored, PaymentProviderEvent original) {
        return "out".equalsIgnoreCase(stored.getTransferType()) && consistentReplay(stored, original);
    }

    boolean consistentReplay(PaymentProviderEvent stored, PaymentProviderEvent original) {
        if (!samePayload(stored, original) || !original.getTransferType().equalsIgnoreCase(stored.getTransferType())
                || (stored.getVerifiedReceiptHash() != null && !verified(stored))
                || !original.getProviderEventId().equals(stored.getProviderEventId())
                || !original.getMerchantAccountId().equals(stored.getMerchantAccountId())
                || original.getAmount() == null || original.getAmount() <= 0
                || !original.getAmount().equals(stored.getAmount())) return false;

        Instant occurred = original.getProviderOccurredAtUtc();
        return sameStoredTime(stored, occurred)
                && (!hasText(stored.getProviderOccurredAt())
                        || occurred.equals(parseProviderOccurredAt(stored.getProviderOccurredAt())))
                && agrees(stored.getProviderTxnId(), original.getProviderTxnId())
                && agrees(stored.getBankReferenceCode(), original.getBankReferenceCode())
                && sameReference(stored, original)
                && agrees(stored.getAccountNumberMasked(), original.getAccountNumberMasked())
                && agrees(stored.getRefundAttempt(), original.getRefundAttempt())
                && agrees(stored.getPaymentCode(), original.getPaymentCode())
                && consistentAttempt(stored, original.getPaymentCode(), original.getRefundAttempt());
    }

    private boolean sameReference(PaymentProviderEvent stored, PaymentProviderEvent original) {
        String reference = stored.getProviderReference();
        if (agrees(reference, original.getProviderReference())) return true;
        if (reference.equals(reviewReference(stored)) && verified(stored)) return true;
        // The signed bytes, direction, account, ID, amount and instant are
        // already checked by consistentReplay. Only the old prefix may differ.
        return "out".equalsIgnoreCase(stored.getTransferType())
                && !hasText(stored.getBankReferenceCode()) && !hasText(original.getBankReferenceCode())
                && reference.equals(legacyOutboundReference(original.getProviderReference()));
    }

    static String legacyOutboundReference(String reference) {
        return reference != null && reference.startsWith("SEPAY-FP-OUT-")
                ? "SEPAY-FP-" + reference.substring("SEPAY-FP-OUT-".length()) : null;
    }

    private boolean consistentAttempt(PaymentProviderEvent stored, String code, String attempt) {
        if (!"out".equalsIgnoreCase(stored.getTransferType())) return true;
        if (hasText(attempt) && !"NO_REVISION".equals(attempt) &&
                (!hasText(code) || !attempt.startsWith(code + " TK")
                        || !attempt.substring(code.length() + 3).matches("[0-9]{1,19}"))) return false;
        String message = value(stored.getMessage());
        return !message.startsWith("SEPAY_DEBIT_V1 ")
                || message.equals("SEPAY_DEBIT_V1 " + (hasText(attempt) ? attempt : "NO_REVISION"));
    }

    // Old clients could dismiss a malformed delivery and clear lastError. Never
    // reopen a genuine reviewed receipt, a linked payment or an unverified legacy row.
    boolean dismissedIncomplete(PaymentProviderEvent e) {
        return e.getStatus() == com.hotel.backend.constant.PaymentProviderEventStatus.IGNORED
                && e.getReviewedAtUtc() != null && hasText(e.getCompactPayloadHash())
                && e.getVerifiedReceiptHash() == null && e.getPaymentTransaction() == null
                && (com.hotel.backend.constant.SePayEvidence.INVALID_WEBHOOK.equals(e.getLastError())
                    || (e.getLastError() == null && (!hasText(e.getProviderTxnId()) || !hasText(e.getTransferType())
                        || e.getProviderOccurredAtUtc() == null || e.getAmount() == null
                        || (e.getReceivedAtUtc() != null && e.getProviderOccurredAtUtc().isAfter(e.getReceivedAtUtc())))));
    }

    // The provider ID constrains a signed debit even before a memo names
    // the refund. An incomplete delivery can veto, never certify, a posting.
    boolean samePendingDebit(PaymentProviderEvent held, PaymentProviderEvent fresh) {
        return hasText(held.getProviderTxnId()) && held.getProviderTxnId().equals(fresh.getProviderTxnId())
                && held.getProviderEventId().equals(fresh.getProviderEventId())
                && hasText(held.getCompactPayloadHash()) && hasText(fresh.getCompactPayloadHash())
                && held.getVerifiedReceiptHash() == null && held.getPaymentTransaction() == null
                && Objects.equals(held.getMerchantAccountId(), fresh.getMerchantAccountId())
                && Objects.equals(held.getAccountNumberMasked(), fresh.getAccountNumberMasked())
                // An unknown direction is still a possible debit. Remember an intervening
                // credit so a subsequent debit cannot hide it, even before any RF is known.
                && (!"in".equals(direction(held)) || "out".equals(direction(fresh)));
    }

    boolean sameIncompleteDebit(PaymentProviderEvent held, PaymentProviderEvent fresh) {
        return samePendingDebit(held, fresh) && fresh.getVerifiedReceiptHash() == null
                && held.getReviewedAtUtc() == null && held.getReviewedBy() == null
                && !hasText(held.getPaymentCode()) && !hasText(held.getRefundAttempt())
                && !contradictoryFacts(held, fresh);
    }

    // An invalid/future time is not an established occurrence time. Compare at
    // database precision so reloading an interrupted event cannot change the verdict.
    private Instant knownTime(PaymentProviderEvent e) {
        Instant time = e.getProviderOccurredAtUtc();
        return time != null && e.getReceivedAtUtc() != null && !time.isAfter(e.getReceivedAtUtc())
                ? micros(time) : null;
    }

    private String direction(PaymentProviderEvent e) {
        String value = e.getTransferType();
        return "out".equalsIgnoreCase(value) ? "out" : "in".equalsIgnoreCase(value) ? "in" : null;
    }

    private static boolean disagrees(Object a, Object b) {
        return a != null && b != null && !a.equals(b);
    }

    boolean contradictoryFacts(PaymentProviderEvent held, PaymentProviderEvent next) {
        var extra = held.getSupplement();
        return disagrees(held.getAmount(), next.getAmount())
                || disagrees(direction(held), direction(next))
                || disagrees(knownTime(held), knownTime(next))
                || disagrees(bankReference(held.getBankReferenceCode()), bankReference(next.getBankReferenceCode()))
                || disagrees(held.getRefundAttempt(), next.getRefundAttempt())
                || (extra != null && (disagrees(extra.getAmount(), next.getAmount())
                    || disagrees(extra.getDirection(), direction(next))
                    || disagrees(extra.getOccurred(), knownTime(next))
                    || disagrees(bankReference(extra.getReference()), bankReference(next.getBankReferenceCode()))
                    || disagrees(extra.getAttempt(), next.getRefundAttempt())));
    }

    /** Called only under the event lock after comparing the known facts. */
    boolean rememberSupplement(PaymentProviderEvent held, PaymentProviderEvent next) {
        var old = held.getSupplement() == null ? new SePaySupplement() : held.getSupplement();
        Long amount = held.getAmount() == null ? next.getAmount() : null;
        String ref = !hasText(held.getBankReferenceCode()) && hasText(next.getBankReferenceCode())
                ? next.getBankReferenceCode() : null;
        Instant time = knownTime(held) == null ? knownTime(next) : null;
        String flow = direction(held) == null ? direction(next) : null;
        String attempt = held.getRefundAttempt() == null ? next.getRefundAttempt() : null;
        if ((amount == null || old.getAmount() != null) && (ref == null || old.getReference() != null)
                && (time == null || old.getOccurred() != null) && (flow == null || old.getDirection() != null)
                && (attempt == null || old.getAttempt() != null)) return false;
        held.setSupplement(new SePaySupplement(amount != null ? amount : old.getAmount(),
                ref != null ? ref : old.getReference(), time != null ? time : old.getOccurred(),
                flow != null ? flow : old.getDirection(), attempt != null ? attempt : old.getAttempt()));
        return true;
    }

    /** A signed replacement may supply a missing fact but cannot change an established one. */
    boolean canSupplement(PaymentProviderEvent held, PaymentProviderEvent fresh) {
        if (fresh == null || !hasText(fresh.getCompactPayloadHash()) || !verified(fresh)
                || (held.getSupplement() != null && contradictoryFacts(held, fresh))
                || ((held.getReviewedAtUtc() != null || held.getReviewedBy() != null) && !dismissedIncomplete(held))
                || held.getPaymentTransaction() != null || held.getVerifiedReceiptHash() != null
                || !Objects.equals(held.getMerchantAccountId(), fresh.getMerchantAccountId())
                || !Objects.equals(held.getAccountNumberMasked(), fresh.getAccountNumberMasked())
                || (hasText(held.getTransferType()) && !fresh.getTransferType().equalsIgnoreCase(held.getTransferType()))
                || !agrees(bankReference(held.getBankReferenceCode()), bankReference(fresh.getBankReferenceCode()))
                || !sameIntent(held, fresh)
                || !agrees(held.getRefundAttempt(), fresh.getRefundAttempt())
                || (held.getAmount() != null && !held.getAmount().equals(fresh.getAmount()))) return false;
        if (hasText(held.getProviderTxnId())) {
            if (!held.getProviderTxnId().equals(fresh.getProviderTxnId())
                    || !held.getProviderEventId().equals(fresh.getProviderEventId())) return false;
        } else if (!hasText(held.getBankReferenceCode()) || !hasText(held.getProviderReference())
                || (!held.getProviderReference().equals(fresh.getProviderReference())
                    && !sameDirectionlessDebit(held, fresh))) return false;
        if (held.getAmount() == null && !hasText(held.getBankReferenceCode())) return false;
        Instant old = held.getProviderOccurredAtUtc();
        return old == null || (held.getReceivedAtUtc() != null && old.isAfter(held.getReceivedAtUtc()))
                || old.equals(micros(fresh.getProviderOccurredAtUtc()));
    }

    // A missing direction changes the scoped bank key. Only a signed debit
    // agreeing on the exact RF, revision, bank reference, merchant, amount and
    // timestamp can account for this notice. Never infer an ID from an amount.
    private boolean sameDirectionlessDebit(PaymentProviderEvent held, PaymentProviderEvent fresh) {
        return !hasText(held.getTransferType()) && !hasText(held.getProviderTxnId())
                && held.getProviderEventId().startsWith("missing-") && hasText(held.getCompactPayloadHash())
                && "out".equalsIgnoreCase(fresh.getTransferType()) && hasText(fresh.getProviderTxnId())
                && hasText(held.getPaymentCode()) && held.getPaymentCode().matches("RF[A-Z0-9]{16}")
                && held.getPaymentCode().equals(fresh.getPaymentCode())
                && Objects.equals(held.getRefundAttempt(), "NO_REVISION".equals(fresh.getRefundAttempt())
                    ? null : fresh.getRefundAttempt())
                && held.getAmount() != null && held.getProviderOccurredAtUtc() != null
                && held.getProviderOccurredAtUtc().equals(micros(fresh.getProviderOccurredAtUtc()))
                && held.getReceivedAtUtc() != null && !held.getProviderOccurredAtUtc().isAfter(held.getReceivedAtUtc());
    }

    private boolean sameIntent(PaymentProviderEvent held, PaymentProviderEvent fresh) {
        if (agrees(held.getPaymentCode(), fresh.getPaymentCode())) return true;
        // A directionless RF temporarily protects the outgoing QR. On an authenticated
        // return, the same RF lives in refundAttempt and is never a booking code.
        return !hasText(held.getTransferType()) && "in".equalsIgnoreCase(fresh.getTransferType())
                && fresh.getPaymentCode() == null && hasText(fresh.getRefundAttempt())
                && fresh.getRefundAttempt().startsWith(held.getPaymentCode() + " TK");
    }

    /** Validate durable fields even when a worker has no copy of the original webhook. */
    boolean consistentStoredReceipt(PaymentProviderEvent stored, String account) {
        String id = stored.getProviderEventId();
        String normalized = normalizeAccount(account);
        String mask = normalized.length() <= 4 ? normalized : "****" + normalized.substring(normalized.length() - 4);
        if (!hasText(id) || id.startsWith("missing-") || id.startsWith("-") || "0".equals(id)
                || !agrees(stored.getAccountNumberMasked(), mask)
                || !consistentAttempt(stored, stored.getPaymentCode(), stored.getRefundAttempt())
                || !agrees(stored.getProviderTxnId(), id) || stored.getAmount() == null
                || stored.getAmount() <= 0 || !merchantAccountId(account).equals(stored.getMerchantAccountId())) return false;
        Instant raw = hasText(stored.getProviderOccurredAt())
                ? parseProviderOccurredAt(stored.getProviderOccurredAt()) : stored.getProviderOccurredAtUtc();
        if (!sameStoredTime(stored, raw)) return false;
        if (hasText(stored.getBankReferenceCode()) && hasText(stored.getProviderReference())) {
            String date = hasText(stored.getProviderOccurredAt()) ? stored.getProviderOccurredAt()
                    : raw.atZone(HOTEL_ZONE).format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT));
            String reference = stableProviderReference(stored.getBankReferenceCode(), account,
                    stored.getTransferType(), stored.getAmount(), null, date, null);
            return reference.equals(stored.getProviderReference()) ||
                    (verified(stored) && reviewReference(stored).equals(stored.getProviderReference()));
        }
        return true;
    }

    String reviewReference(PaymentProviderEvent event) {
        return "SEPAY-CHECK-" + sha256(event.getDedupKey()).substring(0, 48);
    }

    private boolean sameStoredTime(PaymentProviderEvent stored, Instant occurred) {
        if (occurred == null || stored.getProviderOccurredAtUtc() == null) return false;
        // PostgreSQL and H2 round timestamp(6) to microseconds. Never round to the whole second.
        Instant rounded = micros(occurred);
        return (occurred.equals(stored.getProviderOccurredAtUtc()) || rounded.equals(stored.getProviderOccurredAtUtc()))
                && (stored.getReceivedAtUtc() == null || !stored.getProviderOccurredAtUtc().isAfter(stored.getReceivedAtUtc()));
    }

    private boolean agrees(String stored, String original) {
        return !hasText(stored) || stored.equals(original);
    }

    public String normalizeAccount(String value) {
        return value(value).replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
    }

    public String sha256(String value) {
        return sha256(value(value).getBytes(StandardCharsets.UTF_8));
    }

    public String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value != null ? value : new byte[0]));
        } catch (Exception exception) {
            throw new IllegalStateException("Không thể tạo hash sự kiện SePay", exception);
        }
    }

    private String normalizeProviderDate(String value) {
        String normalized = value(value).trim().replace('T', ' ');
        return normalized.length() > 19 ? normalized.substring(0, 19) : normalized;
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private String value(String value) {
        return value != null ? value : "";
    }
}
