package com.hotel.backend.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.hotel.backend.constant.*;
import com.hotel.backend.dto.request.RoomFolioSelection;
import com.hotel.backend.dto.request.WholeDongDeserializer;
import com.hotel.backend.dto.response.RoomFolio;
import com.hotel.backend.entity.*;
import com.hotel.backend.exception.*;
import com.hotel.backend.repository.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;

/** Desk operations share the existing reservation lock, payment, refund and folio writers. */
@Service
@RequiredArgsConstructor
public class StaySettlementService {
    private final ReservationService stays;
    private final ReservationRepository reservations;
    private final ReservationRoomRepository slots;
    private final RoomRepository rooms;
    private final GuestRepository guests;
    private final PaymentRefundRepository claims;
    private final PaymentTransactionRepository transactions;
    private final RoomDepartureService departures;
    private final RoomFolioPayments folios;
    private final PaymentRefundService refunds;
    private final CashierShiftService shifts;
    private final PaymentService payments;
    private final ReservationAuditService audit;

    public enum Action { CASH, SEPAY, RESERVE, ALLOCATE, HANDOVER, TRANSFER, VERIFY_SETTLER, REFUND, GROUP, SEPARATE, CLOSE }
    public record Command(@NotNull Action action,
                          @JsonDeserialize(using = WholeDongDeserializer.class) @Positive Long slotId,
                          @NotBlank String revision, @NotBlank String operator,
                          @JsonDeserialize(using = WholeDongDeserializer.class) @NotNull @PositiveOrZero Long shiftId,
                          @JsonDeserialize(using = WholeDongDeserializer.class) @Positive Long payerId,
                          @JsonDeserialize(using = WholeDongDeserializer.class) @Positive @Max(9999999999L) Long amount,
                          @JsonDeserialize(using = WholeDongDeserializer.class) @PositiveOrZero Long useShared,
                          Boolean confirmed, RefundChannel channel,
                          String paymentId, @Size(max=100) List<RoomFolioSelection.@Valid @NotNull Units> services,
                          @JsonDeserialize(using = WholeDongDeserializer.class) @PositiveOrZero Long fee,
                          @JsonInclude(JsonInclude.Include.NON_NULL) StayTerms.Right transferConsent,
                          @JsonInclude(JsonInclude.Include.NON_NULL)
                          @JsonDeserialize(using = WholeDongDeserializer.class) @Positive Long recipientId) {}
    public record Result(String transactionId, String folioNumber, List<String> refundIds) {
        static Result done() { return new Result(null, null, List.of()); }
    }
    public record Person(Long id, String name) {}
    public record Line(Long slotId, String name, String status, List<Person> guests, long cost,
                       long service, long fee, List<RoomFolioSelection.Units> services,
                       long paid, long reserved, long maximum, long due, long surplus,
                       boolean blocked, String handedOverAt, String revision,
                       Map<String, Long> assigned, Map<String, Long> refundable, List<StayTerms.Transfer> transfers) {}
    public record View(String operator, long shiftId, String revision, long total, long commonCost, long issued,
                       long gross, long refunded, long net, long applicable, long difference,
                       long due, long surplus, long groupSurplus, long shared, long free, long held, long waiting, long capacityUsed,
                       boolean blocked, boolean legacy, List<Line> rooms, List<StaySources.Source> sources,
                       List<StaySources.Claim> claims, Map<String, Long> refundable, List<RoomFolio.ServiceLine> services,
                       long remainingFee, Set<String> settlerSources, Person finalSettler, boolean disputed,
                       boolean unresolvedTransfer) {}
    private record State(View view, StaySources money, StayRefundRights rights, List<ReservationRoom> all,
                         Map<Long,RoomDepartureService.Charge> charges, LocalDateTime valuedAt) {
        Line line(long id) {
            return view.rooms().stream().filter(l -> l.slotId() == id).findFirst().orElseThrow(StaySettlementService::stale);
        }
    }

    @Transactional(readOnly = true)
    public View read(Long id, User user) {
        var r = reservations.findById(id).orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        return state(r, user).view();
    }

    public boolean managed(Long id) {
        return transactions.findByReservationId(id).stream().anyMatch(p -> p.getStayTender() != null)
                || slots.findAllByReservationId(id).stream().anyMatch(s -> s.getSettlementTerms() != null);
    }

    Person originalPayer(Long bookingId, long payerId) {
        return guests.findAllByReservationId(bookingId).stream()
                .filter(guest -> guest.getId() == payerId)
                .map(guest -> new Person(guest.getId(), guest.getFullName()))
                .findFirst().orElse(null);
    }

    public View current(Reservation reservation) {
        if (reservation.getStatus() != ReservationStatus.CHECKED_IN || !managed(reservation.getId())) return null;
        return state(reservation, null).view();
    }

    boolean independentQr(Reservation reservation, Long slotId, String paymentId) {
        var state = state(reservation, null);
        // Ignore only this QR's own hold when reopening its details.
        return state.charges().containsKey(slotId) && !state.view().legacy() && !state.money().groupBlocked
                && !state.money().unresolvedTransfers.contains(slotId)
                && state.money().claims.stream().noneMatch(c -> slotId.equals(c.slotId()) && !"SUCCEEDED".equals(c.status()))
                && state.money().sources.stream().noneMatch(p -> slotId.equals(p.slotId())
                    && (p.unmatched() > 0 || "PENDING".equals(p.status()) && !paymentId.equals(p.paymentId())));
    }

    private State state(Reservation r, User user) {
        return state(r, user, null);
    }

    // Rebuild the source allocation as if just this proposal had not reserved its amount.
    // All other holds, previous payouts and issued invoices still apply.
    View beforeProposal(PaymentRefund proposal) {
        return state(proposal.getReservation(), null, proposal.getId()).view();
    }

    private State state(Reservation r, User user, String excludedProposal) {
        if (r.getStatus() != ReservationStatus.CHECKED_IN) throw stale();
        Long id = r.getId();
        var all = slots.findAllByReservationId(id).stream().sorted(Comparator.comparing(ReservationRoom::getId)).toList();
        if (all.size() < 2) throw invalid("Đơn một căn dùng đối soát toàn đơn.");
        var active = all.stream().filter(s -> s.getStatus() == AssignStatus.CHECKED_IN).toList();
        var people = guests.findAllByReservationId(id).stream().sorted(Comparator.comparing(Guest::getId)).toList();
        var valuedAt = r.getActualCheckOut() == null ? LocalDateTime.now() : r.getActualCheckOut();
        var prices = departures.tariff(r, active, people.stream().filter(g -> g.getCheckedOutAt() == null).toList(),
                valuedAt);
        var charges = new HashMap<Long, RoomDepartureService.Charge>();
        for (var charge : prices.charges()) charges.put(charge.slot().getId(), charge);
        Map<Long,Long> costs = new HashMap<>(), services = new HashMap<>();
        long issued = 0, roomTotal = 0, fees = 0;
        var options = departures.options(id);
        var units = new HashMap<Long,Integer>();
        options.services().forEach(line -> units.put(line.id(), line.quantity()));
        for (var slot : all) {
            long cost, service;
            Long key = slot.getId();
            var departure = slot.getDeparture();
            if (departure != null) {
                service = departure.getServiceCharge().longValueExact();
                cost = departure.getRoomCharge().add(departure.getExtraCharge()).longValueExact()
                        + service + departure.getAdditionalFee();
                issued += departure.getAllocatedPayment().longValueExact();
            } else if (charges.containsKey(key)) {
                var terms = slot.terms();
                fees += terms.fee();
                for (var line : terms.services()) {
                    int left = units.getOrDefault(line.orderId(), 0) - line.quantity();
                    if (left < 0) throw invalid("Dịch vụ đã được phân bổ. Hãy kiểm tra lại số lượng.");
                    units.put(line.orderId(), left);
                }
                var items = departures.allocateServices(r, all, new RoomFolioSelection(terms.services(),terms.fee(),null,null));
                service = items.stream().mapToLong(a -> a.getAmount().longValueExact()).sum();
                var price = charges.get(key);
                cost = price.room().add(price.extra()).longValueExact() + service + terms.fee();
            } else continue;
            services.put(key, service);
            costs.put(key, cost);
            roomTotal += cost;
        }
        if (fees > options.remainingFee()) throw invalid("Phụ phí đã được phân bổ. Hãy kiểm tra lại.");
        var obligations = claims.findByReservationId(id).stream()
                .filter(row -> excludedProposal == null || !excludedProposal.equals(row.getId())).toList();
        var funding = folios.funding(id, issued, obligations);
        var ledger = refunds.checkoutFunds(id, obligations);
        var money = new StaySources(funding, all, obligations, costs, ledger);
        boolean unresolved = !money.unresolvedTransfers.isEmpty();
        long free = StayFunds.sum(money.free);
        long total = prices.projected().longValueExact() - issued;
        long common = prices.projected().longValueExact() - roomTotal;
        List<Line> lines = new ArrayList<>();
        long excess = 0;
        var freeVersion = new TreeMap<>(money.free);
        freeVersion.values().removeIf(amount -> amount == 0);
        boolean legacy = options.collection() != null;
        for (var slot : all) {
            Long key = slot.getId();
            if (!costs.containsKey(key)) continue;
            var departed = slot.getDeparture();
            var terms = slot.terms();
            String name = departed == null ? slot.getRoom().getRoomName() : departed.getRoomName();
            var persons = people.stream().filter(g -> g.getReservationRoom().getId().equals(key))
                    .map(g -> new Person(g.getId(), g.getFullName())).toList();
            long paid = money.paid(key), credit = money.credit(key), cost = costs.get(key);
            boolean issuedHere = departed != null && departed.getBillingMode() == RoomBillingMode.SEPARATE;
            long due = issuedHere ? 0 : Math.max(0, cost - paid - credit);
            long surplus = Math.max(0, paid - cost);
            excess += surplus;
            boolean blocked = legacy || money.groupBlocked || money.blocked.contains(key);
            long maximum = departed != null ? 0 : unresolved ? credit : StayFunds.cap(cost, paid, free + credit);
            var revision = revision(id, key, name, departed == null ? slot.getRoom().getVersion() : departed.getFolioNumber(),
                    slot.getRoom().getId(), persons, cost, services.get(key), terms.services(), terms.fee(), terms.handedOverAt(),
                    new TreeMap<>(terms.reserved()), terms.transfers(), freeVersion, blocked,
                    money.sources.stream().filter(p -> key.equals(p.slotId())).toList(),
                    money.claims.stream().filter(p -> key.equals(p.slotId())).toList());
            lines.add(new Line(key, name, departed == null ? "OPEN" : departed.getBillingMode().name(), persons, cost,
                    services.get(key), departed == null ? terms.fee() : departed.getAdditionalFee(), terms.services(), paid,
                    credit, maximum, due, surplus, blocked, terms.handedOverAt(), revision,
                    money.reserved.getOrDefault(key, Map.of()), money.unresolvedTransfers.contains(key)
                    ? Map.of() : unused(money.privateFunds.getOrDefault(key, Map.of()), surplus),
                    terms.transfers()));
        }
        long applicable = funding.netPaid() - issued;
        var balance = StayFunds.balance(total, applicable, excess);
        var currentShift = user == null ? null : shifts.current(user);
        long shiftId = currentShift == null ? 0 : currentShift.id();
        var version = revision(id, total, common, r.getVersion(), funding.revision(), lines.stream().map(Line::revision).toList(),
                money.sources, money.claims, options.services(), options.remainingFee());
        var rights = new StayRefundRights(id, all);
        var verified = rights.person();
        var view = new View(user == null ? null : token(user), shiftId, version, total, common, issued,
                money.gross, money.returned, money.gross - money.returned, applicable, balance.difference(), balance.due(),
                balance.surplus(), balance.groupSurplus(), money.shared, free, money.held, money.waiting,
                funding.netPaid() + money.pendingAcceptedRefunds + money.waiting,
                legacy || money.groupBlocked || !money.blocked.isEmpty(), legacy, lines, money.sources, money.claims,
                unresolved ? Map.of() : unused(money.free, Math.min(free, balance.groupSurplus())),
                options.services(), options.remainingFee() - fees,
                unresolved ? Set.of() : rights.assigned(), verified == null ? null : new Person(verified.guestId(), verified.name()),
                unresolved || rights.disputed(lines), unresolved);
        return new State(view, money, rights, all, charges, valuedAt);
    }

    // Charges consume receipts in their existing order. Resolve the beneficiary only for the unused part.
    private static Map<String,Long> unused(Map<String,Long> funds, long remaining) {
        var applied = StayFunds.assign(Map.of(), funds, StayFunds.sum(funds) - remaining);
        return StayFunds.increase(applied, funds);
    }

    private static String revision(Object... parts) {
        return UUID.nameUUIDFromBytes(Arrays.deepToString(parts).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String token(User actor) { return actor.getType() + ":" + actor.getId(); }

    private static AppException stale() {
        return new AppException(ErrorCode.DUPLICATE_RESOURCE,
                "Căn, phí, người nộp hoặc nguồn tiền đã đổi. Hãy tải lại phiếu và kiểm tra trước khi xác nhận.");
    }

    private static AppException invalid(String message) { return new AppException(ErrorCode.INVALID_REQUEST, message); }

    @Transactional
    public Result execute(Long id, Command c, User user, HttpServletRequest http) {
        var r = reservations.findByIdForUpdate(id).orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        var operator = shifts.lockCashOperator(user);
        long shift = Objects.requireNonNullElse(shifts.requireCashRefundDrawer(operator), 0L);
        if (c.shiftId() != shift || !token(operator).equals(c.operator())) throw new AppException(ErrorCode.CASHIER_SHIFT_CHANGED);
        var state = state(r, operator);
        var view = state.view();
        var money = state.money();
        Long key = c.slotId();
        Line line = key == null ? null : state.line(key);
        if (!c.revision().equals(line == null ? view.revision() : line.revision())) throw stale();
        if (line == null ? view.blocked() : line.blocked()) {
            throw invalid("Còn lệnh thu hoặc hoàn. Hãy kiểm tra trạng thái trước khi tiếp tục.");
        }
        ReservationRoom slot = null;
        if (line != null) {
            if (!line.status().equals("OPEN")) throw stale();
            slot = state.charges().get(key).slot();
            var physical = rooms.findByIdForUpdate(slot.getRoom().getId()).orElseThrow(StaySettlementService::stale);
            if (physical.getStatus() != RoomStatus.CHECKED_IN) throw stale();
        }
        var previous = slot == null ? StayTerms.empty() : slot.terms();
        long desired = c.useShared() == null ? line == null ? 0 : line.reserved() : c.useShared();
        if (desired > (line == null ? 0 : line.maximum())) throw invalid("Số tiền chung vượt mức cho phép.");
        var before = line == null ? Map.<String,Long>of() : line.assigned();
        if (c.transferConsent() != null && c.action() != Action.TRANSFER
                || c.recipientId() != null && c.action() != Action.VERIFY_SETTLER && c.action() != Action.REFUND) throw stale();
        Result result = Result.done();
        switch (c.action()) {
            case CLOSE -> {
                if (key != null || view.due() != 0 || view.surplus() != 0 || c.amount() != null) throw stale();
                stays.checkOut(id);
            }
            case CASH, SEPAY -> {
                if (c.amount() == null || c.payerId() == null || view.rooms().stream()
                        .flatMap(l -> l.guests().stream()).noneMatch(g -> g.id().equals(c.payerId()))) {
                    throw invalid("Chọn người nộp theo hồ sơ và nhập số tiền thu.");
                }
                // Cash on an independent line must leave capacity for the outstanding QR.
                if (c.amount() > remainingCapacity(view)) {
                    throw invalid("Tổng thu gồm cả mã QR đang chờ vượt giới hạn cho phép.");
                }
                long next = line == null ? 0 : StayFunds.cap(line.cost(), line.paid() + c.amount(), desired);
                var requested = StayFunds.assign(before, money.free, next);
                var tender = new StayTender(key, line == null ? null : slot.getRoom().getId(),
                        line == null ? null : line.name(), c.payerId(), operator.getId(), shift, before, requested);
                var method = c.action() == Action.CASH ? PaymentProvider.CASH : PaymentProvider.SEPAY;
                var payment = payments.collectStay(id, tender, c.amount(), method, operator, http);
                if (slot != null && method == PaymentProvider.CASH) slot.setSettlementTerms(previous.withCredit(requested));
                result = new Result(payment.getTransactionId(), null, List.of());
            }
            case VERIFY_SETTLER -> {
                if (key != null || c.amount() != null || c.payerId() != null || !Boolean.TRUE.equals(c.confirmed())
                        || c.recipientId() == null || view.finalSettler() != null || view.disputed()
                        || view.refundable().keySet().stream().noneMatch(view.settlerSources()::contains)) throw stale();
                var recipient = view.rooms().stream().flatMap(l -> l.guests().stream())
                        .filter(g -> g.id().equals(c.recipientId())).findFirst().orElseThrow(StaySettlementService::stale);
                var verified = new StayTerms.Verification(recipient.id(), recipient.name(), operator.getId(), shift,
                        Instant.now().toString(), "DESK_CONFIRMED_FINAL_SETTLER", c.revision());
                for (var room : state.all()) {
                    var terms = room.terms();
                    if (terms.transfers().stream().anyMatch(t -> t.consent() != null)) {
                        room.setSettlementTerms(terms.verify(verified));
                    }
                }
            }
            case REFUND -> {
                var rights = line == null ? view.refundable() : line.refundable();
                if (c.paymentId() == null || c.amount() == null || !c.amount().equals(rights.get(c.paymentId()))
                        || c.channel() == null || !Boolean.TRUE.equals(c.confirmed())) throw stale();
                var payment = money.payments.get(c.paymentId());
                var tender = payment.getStayTender();
                if (tender != null && !Objects.equals(c.payerId(), tender.payerId())) throw stale();
                if (tender == null && c.payerId() != null) throw stale();
                boolean assigned = key == null && view.settlerSources().contains(c.paymentId());
                if (assigned) {
                    if (view.disputed() || view.finalSettler() == null || !view.finalSettler().id().equals(c.recipientId())) {
                        throw invalid("Cần xác minh người thanh toán cuối cùng trên phiếu trước khi hoàn khoản đã chuyển.");
                    }
                } else if (c.recipientId() != null && !c.recipientId().equals(c.payerId())) throw stale();
                String scope = key == null ? "stay-group:" : "stay-room:" + key + ":";
                var claim = refunds.requestStayRefund(payment, c.amount(), c.channel(), operator.getUsername(),
                        scope + UUID.randomUUID(), line == null ? "Hoàn tiền chung theo nguồn" : "Hoàn tiền căn " + line.name());
                if (assigned) StayRefundRights.bind(claim, tender.payerId(), state.rights().person());
                result = new Result(null, null, List.of(claim.getId()));
            }
            default -> {
                if (slot == null) throw invalid("Hãy chọn một lượt ở đang mở.");
                switch (c.action()) {
                    case RESERVE -> {
                        if (c.useShared() == null || c.amount() != null) throw stale();
                        slot.setSettlementTerms(previous.withCredit(StayFunds.assign(before, money.free, desired)));
                    }
                    case ALLOCATE -> {
                        if (c.services() == null || c.fee() == null) throw stale();
                        slot.setSettlementTerms(new StayTerms(before, List.copyOf(c.services()), c.fee(),
                                previous.handedOverAt(), null, previous.transfers(), previous.handoverPrice()));
                        var changed = state(r, operator).line(key);
                        slot.setSettlementTerms(slot.terms().withCredit(changed.assigned()));
                    }
                    case HANDOVER -> {
                        if (previous.handedOverAt() != null || !Boolean.TRUE.equals(c.confirmed())) throw stale();
                        var price = state.charges().get(key);
                        var fixed = new StayTerms.Price(price.room().longValueExact(), price.extra().longValueExact(),
                                price.includedLate().longValueExact(), price.guests(), price.extras(), operator.getId());
                        slot.setSettlementTerms(new StayTerms(before, previous.services(), previous.fee(),
                                state.valuedAt().toString(), null, previous.transfers(), fixed));
                    }
                    case TRANSFER -> {
                        if (!Boolean.TRUE.equals(c.confirmed()) || c.amount() == null || c.payerId() == null
                                || c.transferConsent() != StayTerms.Right.FINAL_SETTLER) {
                            throw invalid("Hãy tải lại phiếu và xác nhận khách đồng ý cho đoàn dùng tiền và để người thanh toán cuối cùng nhận phần dư.");
                        }
                        if (view.disputed() || c.paymentId() == null || !line.refundable().containsKey(c.paymentId())
                                || money.payments.get(c.paymentId()).getStayTender().payerId() != c.payerId()) throw stale();
                        var consent = new StayTerms.Consent(c.transferConsent(), id, key, slot.getRoom().getId(),
                                line.name(), shift, c.amount(), c.revision(), state.rights().person());
                        var confirmedAt = Instant.now().toString();
                        var moves = new ArrayList<>(previous.transfers());
                        if (state.rights().historical(c.paymentId())) {
                            throw invalid("Nguồn này còn quyền nhận theo thỏa thuận cũ. Hãy hoàn theo nguồn hoặc đối soát lại.");
                        }
                        if (!c.amount().equals(line.refundable().get(c.paymentId()))) throw stale();
                        moves.add(new StayTerms.Transfer(c.paymentId(), c.amount(), c.payerId(),
                                operator.getId(), confirmedAt, consent));
                        slot.setSettlementTerms(new StayTerms(Map.of(), previous.services(), previous.fee(),
                                previous.handedOverAt(), null, List.copyOf(moves), previous.handoverPrice()));
                    }
                    case GROUP, SEPARATE -> {
                        if (line.surplus() != 0) throw invalid("Hãy hoàn hoặc xác nhận chuyển phần dư trước khi trả căn.");
                        if (state.charges().size() == 1) throw invalid("Hãy dùng Toàn đơn để quyết toán căn cuối.");
                        var mode = c.action() == Action.GROUP ? RoomBillingMode.GROUP : RoomBillingMode.SEPARATE;
                        var applied = new LinkedHashMap<String,Long>();
                        long qr = 0;
                        if (mode == RoomBillingMode.SEPARATE) {
                            if (desired + line.paid() != line.cost()) throw invalid("Căn chưa thanh toán đủ.");
                            applied.putAll(money.privateFunds.getOrDefault(key, Map.of()));
                            for (var payment : applied.entrySet()) {
                                if (money.payments.get(payment.getKey()).getProvider() == PaymentProvider.SEPAY) qr += payment.getValue();
                            }
                            StayFunds.assign(before, money.free, desired).forEach((k,v) -> applied.merge(k,v,Math::addExact));
                            if (StayFunds.sum(applied) != line.cost()) throw stale();
                        } else desired = 0;
                        var snapshot = new RoomFolioSelection.RoomSnapshot(slot.getRoom().getId(),slot.getRoom().getVersion());
                        var selection = new RoomFolioSelection(previous.services(), previous.fee(), desired, Map.of(key, snapshot));
                        var command = new RoomDepartureService.Command(mode, selection, line.cost(), 0L, "");
                        var exact = new RoomDepartureService.Exact(state.charges().get(key), applied, qr);
                        var folio = departures.finish(id, List.of(key), command, operator, http, exact);
                        slot.setSettlementTerms(previous.withCredit(Map.of()));
                        result = new Result(null, mode == RoomBillingMode.SEPARATE ? folio.number() : null, List.of());
                    }
                    default -> throw stale();
                }
            }
        }
        var metadata = new LinkedHashMap<String,Object>();
        metadata.put("action", c.action());
        metadata.put("shift", shift);
        metadata.put("operator", operator.getId());
        metadata.put("revision", c.revision());
        if (slot != null) {
            metadata.put("slot", key);
            metadata.put("room", line.name());
            metadata.put("before", previous);
            metadata.put("after", slot.terms());
        }
        if (c.amount() != null) metadata.put("amount", c.amount());
        if (c.payerId() != null) metadata.put("payer", c.payerId());
        if (c.recipientId() != null) metadata.put("recipient", c.recipientId());
        if (c.transferConsent() != null) metadata.put("consent", c.transferConsent());
        if (result.transactionId() != null) metadata.put("transactionId", result.transactionId());
        metadata.put("refundIds", result.refundIds());
        audit.record(r, "STAY_SETTLEMENT", String.valueOf(key == null ? id : key),
                ReservationAuditAction.CHECKOUT_RECONCILIATION_REQUESTED, "Đối soát " + c.action(),
                null,null,metadata,UUID.randomUUID().toString(),null);
        return result;
    }

    private static long remainingCapacity(View view) {
        return PaymentService.MAX_WHOLE_DONG - view.capacityUsed();
    }

    /** Called under the webhook reservation lock, before changing the status of the pending payment. */
    boolean acceptInstruction(PaymentTransaction payment, boolean shortPayment) {
        StayTender instruction = payment.getStayTender();
        if (instruction == null || instruction.slotId() == null) return true;
        var r = payment.getReservation();
        if (r.getStatus() != ReservationStatus.CHECKED_IN) return false;
        var s = state(r,null);
        var charge = s.charges().get(instruction.slotId());
        if (charge == null || s.money().unresolvedTransfers.contains(instruction.slotId())) return false;
        var slot = charge.slot();
        var old = slot.terms();
        if (!old.reserved().equals(instruction.before())) return false;
        if (payment.getStatus() != PaymentStatus.PENDING) {
            // On timeout the old QR stopped reserving capacity. A later independent
            // receipt can leave too little room, in which case reconcile the whole transfer.
            if (payment.effectiveExpectedAmount() > remainingCapacity(s.view())) return false;
            var released = StayFunds.increase(instruction.before(), instruction.requested());
            if (released.entrySet().stream().anyMatch(e -> e.getValue() > s.money().free.getOrDefault(e.getKey(),0L))) return false;
        }
        if (shortPayment) {
            slot.setSettlementTerms(new StayTerms(old.reserved(), old.services(), old.fee(), old.handedOverAt(),
                    payment.getId(), old.transfers(), old.handoverPrice()));
        } else {
            var line = s.line(slot.getId());
            long cap = StayFunds.cap(line.cost(), line.paid() + payment.effectiveExpectedAmount(),
                    StayFunds.sum(instruction.requested()));
            var next = StayFunds.assign(instruction.requested(), s.money().free, cap);
            slot.setSettlementTerms(old.withCredit(next));
        }
        return true;
    }
}
