package com.hotel.backend.service;
import com.hotel.backend.dto.request.PaymentRequest;
import com.hotel.backend.dto.request.RefundRequest;
import com.hotel.backend.dto.response.PaymentResponse;
import com.hotel.backend.dto.response.PaymentRefundResponse;

import com.hotel.backend.entity.PaymentTransaction;
import com.hotel.backend.entity.StayTender;
import com.hotel.backend.entity.Reservation;
import com.hotel.backend.entity.User;
import com.hotel.backend.event.CheckoutReconciliationChangedEvent;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import com.hotel.backend.constant.PaymentProvider;
import com.hotel.backend.constant.PaymentStatus;
import com.hotel.backend.constant.PaymentPurpose;
import com.hotel.backend.constant.ReservationStatus;
import com.hotel.backend.constant.ReservationAuditAction;
import com.hotel.backend.constant.HoldStatus;
import com.hotel.backend.repository.PaymentTransactionRepository;
import com.hotel.backend.repository.ReservationRepository;
import com.hotel.backend.repository.RoomHoldRepository;
import com.hotel.backend.repository.ReservationRoomTypeRepository;
import com.hotel.backend.security.ClientIpResolver;
import com.hotel.backend.util.PaymentUtil;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentService {

    private static final ZoneId HOTEL_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private final SePayService sePayService;
    private final PaymentTransactionRepository transactionRepository;
    private final ReservationRepository reservationRepository;
    private final RoomHoldRepository roomHoldRepository;
    private final ReservationRoomTypeRepository reservationRoomTypeRepository;
    private final PaymentReservationPort reservationService;
    private final ReservationAuditService reservationAuditService;
    private final PaymentRefundService paymentRefundService;
    private final PaymentSessionExpiryService paymentSessionExpiryService;
    private final ApplicationEventPublisher eventPublisher;
    private final PaymentResponseMapper responseMapper;
    private final PaymentReservationAccessPolicy accessPolicy;
    private final PaymentBalanceCalculator balanceCalculator;
    private final CashierShiftService cashierShiftService;
    private final FinancialJournalService financialJournalService;
    private final ClientIpResolver clientIpResolver;
    // ==================== TẠO GIAO DỊCH MỚI ====================

    @Transactional
    public PaymentResponse createPayment(
            PaymentRequest request,
            HttpServletRequest httpRequest,
            User currentUser,
            String guestToken) {
        return createOnlinePayment(request, httpRequest, currentUser, guestToken, null, null);
    }

    @Transactional
    public PaymentResponse collectRoomFolio(Long reservationId, Long collectionId, long amount, PaymentProvider provider,
            HttpServletRequest httpRequest, User operator) {
        PaymentRequest payment = new PaymentRequest();
        payment.setBookingId(reservationId);
        payment.setPurpose(PaymentPurpose.FINAL_PAYMENT);
        payment.setProvider(provider);
        payment.setOrderInfo("Thanh toán phiếu phòng " + collectionId);
        return provider == PaymentProvider.CASH
                ? createCashPayment(payment, httpRequest, operator, amount, collectionId)
                : createOnlinePayment(payment, httpRequest, operator, null, amount, collectionId);
    }

    private PaymentResponse createOnlinePayment(PaymentRequest request, HttpServletRequest httpRequest, User currentUser,
                                                String guestToken, Long folioAmount, Long collectionId) {
        return createOnlinePayment(request, httpRequest, currentUser, guestToken, folioAmount, collectionId, null);
    }

    // Only called after locking and revalidating the stay, payer, drawer and funding.
    PaymentResponse collectStay(Long bookingId, StayTender tender, long amount, PaymentProvider method,
                                User operator, HttpServletRequest http) {
        PaymentRequest payment = new PaymentRequest();
        payment.setBookingId(bookingId);
        payment.setPurpose(PaymentPurpose.FINAL_PAYMENT);
        payment.setProvider(method);
        payment.setOrderInfo(tender.slotId() == null ? "Thu thêm toàn đơn" : "Thu riêng căn " + tender.roomName());
        return method == PaymentProvider.CASH
                ? createCashPayment(payment, http, operator, amount, null, tender)
                : createOnlinePayment(payment, http, operator, null, amount, null, tender);
    }

    private long stayAmount(long amount, PaymentBalanceCalculator.PaymentBalance balance) {
        if (amount <= 0 || amount > MAX_WHOLE_DONG - balance.paidAmount()) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Số tiền muốn thu nằm ngoài giới hạn cho phép.");
        }
        return amount;
    }

    private PaymentResponse createOnlinePayment(PaymentRequest request, HttpServletRequest httpRequest, User currentUser,
                                                String guestToken, Long folioAmount, Long collectionId, StayTender tender) {
        String ipAddress = clientIpResolver.resolve(httpRequest);
        // Lock the payment aggregate before validation and insert. This prevents
        // concurrent requests from both observing an unpaid balance and creating
        // duplicate deposit/final-payment transactions.
        Reservation reservation = reservationRepository.findByIdForUpdate(request.getBookingId())
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        accessPolicy.ensureCanAccessReservation(currentUser, reservation, guestToken);
        validateReservationCanAcceptPayment(reservation);
        validateOnlinePaymentAllowed(reservation);
        validateCollectionScope(reservation, collectionId);

        PaymentProvider requestedProvider = request.getProvider() != null
                ? request.getProvider() : PaymentProvider.SEPAY;
        if (requestedProvider == PaymentProvider.CASH) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Thanh toán tiền mặt vui lòng dùng endpoint /api/payments/cash");
        }
        if (requestedProvider != PaymentProvider.SEPAY) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Thanh toán online chỉ dùng SePay VietQR");
        }

        // Số tiền và mục đích phải khớp với phiên cũ trước khi cho
        // phép idempotent reuse; không trả nhầm QR đã cũ khi phụ phí thay đổi.
        var balance = collectibleBalance(reservation, tender);
        long amount = tender == null
                ? collectionAmount(request, reservation, currentUser, balance, folioAmount, PaymentProvider.SEPAY)
                : stayAmount(folioAmount, balance);
        PaymentPurpose purpose = resolvePaymentPurpose(reservation, request.getPurpose());
        // Expiry may be due between scheduler runs. Use the same aggregate transition
        // as the scheduler, never release a deposit or a room-folio hold here.
        PaymentTransaction expired = null;
        if (collectionId == null && purpose == PaymentPurpose.FINAL_PAYMENT) {
            for (var pending : transactionRepository.findByReservationPurposeStatusForUpdate(
                    reservation.getId(), purpose, PaymentStatus.PENDING)) {
                if (pending.getRoomFolioCollectionId() == null && pending.getProvider() == PaymentProvider.SEPAY
                        && !pending.hasLiveExpiry() && paymentSessionExpiryService.timeout(pending.getId())) {
                    expired = pending;
                }
            }
        }
        PaymentTransaction reusablePayment = tender == null ? findReusablePendingPayment(reservation, amount, purpose, collectionId) : null;
        if (tender == null && collectionId == null && reservation.getStatus() == ReservationStatus.CHECKED_IN) {
            // The quote may have been opened before the QR or while it was pending.
            validateQrQuote(request, balance, reusablePayment != null ? reusablePayment : expired);
        }
        if (reusablePayment != null) {
            if (reusablePayment.getCollectionIntent() != null && !balanceCalculator.canPresentQr(reusablePayment)) {
                throw staleConfirmation();
            }
            validateDepositHoldIsActive(reservation);
            log.info("Trả lại phiên SePay đang chờ: txnRef={}, reservationId={}",
                    reusablePayment.getTxnRef(), reservation.getId());
            return toSePayCreateResponse(reusablePayment, "Phiên VietQR đang chờ thanh toán");
        }
        validateDraftDepositPaymentNotCreated(reservation);
        validateNoPendingFinalPayment(reservation);

        sePayService.validateCheckoutConfig();
        LocalDateTime paymentExpiresAt = sePayService.newExpiryTime();
        if (purpose == PaymentPurpose.DEPOSIT) {
            // Reservation mới chỉ là dữ liệu nhập tạm. Tồn kho chỉ bị khóa khi
            // backend chuẩn bị phát hành QR và hold dùng đúng hạn của QR.
            reservationService.activatePaymentHolds(reservation.getId(), paymentExpiresAt);
            validateDepositHoldIsActive(reservation);
        }
        String txnRef = sePayService.newPaymentCode(request.getBookingId());
        String orderInfo = request.getOrderInfo() != null
                ? request.getOrderInfo()
                : "Thanh toan dat phong " + request.getBookingId();

        // Lưu giao dịch PENDING vào DB trước
        PaymentTransaction transaction = PaymentTransaction.builder()
                .reservation(reservation)
                .txnRef(txnRef)
                .stayTender(tender)
                .roomFolioCollectionId(collectionId)
                .provider(PaymentProvider.SEPAY)
                .purpose(purpose)
                .status(PaymentStatus.PENDING)
                .amount(amount)
                .expectedAmount(amount)
                .currency("VND")
                .orderInfo(orderInfo)
                .ipAddress(ipAddress)
                .expiresAt(paymentExpiresAt)
                .expiresAtUtc(paymentExpiresAt.atZone(HOTEL_ZONE).toInstant())
                .build();

        rememberConfirmation(request, transaction, expired == null ? balance : collectibleBalance(reservation, tender));
        transaction = transactionRepository.save(transaction);
        log.info("Tạo giao dịch mới: txnRef={}, provider={}, amount={}",
                txnRef, PaymentProvider.SEPAY, amount);

        return toSePayCreateResponse(transaction, "Đã tạo mã SePay VietQR");
    }

    /**
     * Creates the optional SePay collection session after a walk-in aggregate
     * has already committed as CHECKED_IN. This transaction never creates a
     * RoomHold and expiry therefore cannot roll back or cancel the stay.
     */
    // A rejected optional SePay setup must not mark the surrounding atomic
    // walk-in command rollback-only; all validation AppExceptions occur before
    // this method persists a payment row.
    @Transactional(noRollbackFor = AppException.class)
    public PaymentResponse createWalkInSePayPayment(
            Long reservationId,
            Long requestedAmount,
            HttpServletRequest httpRequest,
            User currentUser) {
        String ipAddress = clientIpResolver.resolve(httpRequest);
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        accessPolicy.ensureCanAccessReservation(currentUser, reservation);
        if (reservation.getStatus() != ReservationStatus.CHECKED_IN) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Chỉ tạo SePay walk-in sau khi reservation đã CHECKED_IN");
        }

        var balance = collectibleBalance(reservation);
        long amount = requestedAmount != null ? requestedAmount : balance.defaultAmount();
        validatePaymentAmount(amount, balance.remainingAmount());
        PaymentTransaction reusable = findReusablePendingPayment(
                reservation, amount, PaymentPurpose.WALK_IN, null);
        if (reusable != null) {
            return toSePayCreateResponse(reusable, "Phiên VietQR walk-in đang chờ thanh toán");
        }
        validateNoPendingFinalPayment(reservation);
        sePayService.validateCheckoutConfig();

        LocalDateTime walkInExpiresAt = sePayService.newExpiryTime();
        PaymentTransaction transaction = transactionRepository.save(
                PaymentTransaction.builder()
                        .reservation(reservation)
                        .txnRef(sePayService.newPaymentCode(reservationId))
                        .provider(PaymentProvider.SEPAY)
                        .purpose(PaymentPurpose.WALK_IN)
                        .status(PaymentStatus.PENDING)
                        .amount(amount)
                        .expectedAmount(amount)
                        .currency("VND")
                        .orderInfo("Thanh toan walk-in " + reservation.getReservationCode())
                        .ipAddress(ipAddress)
                        .expiresAt(walkInExpiresAt)
                        .expiresAtUtc(walkInExpiresAt.atZone(HOTEL_ZONE).toInstant())
                        .message("Đang chờ thanh toán SePay walk-in")
                        .build());
        reservationAuditService.record(reservation, ReservationAuditAction.PAYMENT_SESSION_CREATED,
                "Tạo SePay QR walk-in " + amount + " VND");
        return toSePayCreateResponse(transaction, "Đã tạo mã SePay VietQR walk-in");
    }

    public void abandonPendingPayment(String transactionId, User currentUser, String guestToken) {
        paymentSessionExpiryService.abandon(transactionId, currentUser, guestToken);
    }

    @Transactional
    public PaymentResponse createCashPayment(PaymentRequest request, HttpServletRequest httpRequest, User currentUser) {
        return createCashPayment(request, httpRequest, currentUser, null, null);
    }

    // Called only under the reservation lock after the room folio has priced the exact outstanding amount.
    @Transactional
    PaymentResponse createCashPayment(PaymentRequest request, HttpServletRequest httpRequest, User currentUser,
                                      Long roomFolioAmount, Long collectionId) {
        return createCashPayment(request, httpRequest, currentUser, roomFolioAmount, collectionId, null);
    }

    private PaymentResponse createCashPayment(PaymentRequest request, HttpServletRequest httpRequest, User currentUser,
                                              Long roomFolioAmount, Long collectionId, StayTender tender) {
        String ipAddress = clientIpResolver.resolve(httpRequest);
        // Cash collection shares the same critical section as online payment so
        // two front-desk requests cannot collect the same remaining balance.
        Reservation reservation = reservationRepository.findByIdForUpdate(request.getBookingId())
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        accessPolicy.ensureCanAccessReservation(currentUser, reservation);
        validateReservationCanAcceptPayment(reservation);
        if (request.getPurpose() == PaymentPurpose.WALK_IN)
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Ghi nhận tiền mặt khi nhận phòng trên phiếu walk-in có người thực nộp.");
        validateCashPaymentAllowed(reservation);
        validateCollectionScope(reservation, collectionId);
        // Only private cash may coexist with an independent room's QR and its locked credit.
        if (tender == null || tender.slotId() == null) validateNoPendingFinalPayment(reservation);
        var balance = collectibleBalance(reservation, tender);
        long amount = tender == null
                ? collectionAmount(request, reservation, currentUser, balance, roomFolioAmount, PaymentProvider.CASH)
                : stayAmount(roomFolioAmount, balance);
        String shift = httpRequest == null ? null : httpRequest.getHeader("X-Cashier-Shift");
        if (tender != null) {
            String drawer = String.valueOf(tender.shiftId());
            if (shift != null && !shift.equals(drawer)) throw new AppException(ErrorCode.CASHIER_SHIFT_CHANGED);
            shift = drawer;
        }
        if (request.getWholeStay() != null) {
            String confirmed = request.getWholeStay().shiftId().toString();
            if (shift != null && !shift.equals(confirmed)) throw new AppException(ErrorCode.CASHIER_SHIFT_CHANGED);
            shift = confirmed;
        }

        String txnRef = PaymentUtil.generateTxnRef("CASH-" + request.getBookingId());
        String orderInfo = request.getOrderInfo() != null
                ? request.getOrderInfo()
                : "Thanh toan tien mat dat phong " + request.getBookingId();

        LocalDateTime paidAt = LocalDateTime.now();
        PaymentTransaction transaction = PaymentTransaction.builder()
                .reservation(reservation)
                .txnRef(txnRef)
                .stayTender(tender)
                .roomFolioCollectionId(collectionId)
                .provider(PaymentProvider.CASH)
                .purpose(resolvePaymentPurpose(reservation, request.getPurpose()))
                .status(PaymentStatus.SUCCESS)
                .amount(amount)
                .expectedAmount(amount)
                .receivedAmount(amount)
                .acceptedAmount(amount)
                .refundRequiredAmount(0L)
                .currency("VND")
                .orderInfo(orderInfo)
                .ipAddress(ipAddress)
                .paidAt(paidAt)
                .paidAtUtc(paidAt.atZone(HOTEL_ZONE).toInstant())
                .message("Thanh toán tiền mặt thành công")
                .build();

        rememberConfirmation(request, transaction, balance);
        transaction = transactionRepository.save(transaction);
        cashierShiftService.recordCashPayment(transaction, currentUser, shift);
        financialJournalService.postPayment(transaction);
        reservationService.convertHoldsAfterPayment(reservation.getId());
        reservationAuditService.record(
                reservation,
                ReservationAuditAction.PAYMENT_RECEIVED,
                "Thu tiền mặt " + amount + " VND cho " + transaction.getPurpose());
        eventPublisher.publishEvent(new CheckoutReconciliationChangedEvent(
                reservation.getId(), "CASH_PAYMENT_SUCCEEDED"));

        log.info("Tạo giao dịch tiền mặt: txnRef={}, reservationId={}, amount={}",
                txnRef, reservation.getId(), amount);

        return PaymentResponse.builder()
                .transactionId(transaction.getId())
                .bookingId(transaction.getReservation().getId())
                .provider(transaction.getProvider())
                .status(transaction.getStatus())
                .purpose(transaction.getPurpose())
                .amount(transaction.getAmount())
                .expectedAmount(transaction.getExpectedAmount())
                .receivedAmount(transaction.getReceivedAmount())
                .acceptedAmount(transaction.getAcceptedAmount())
                .refundRequiredAmount(transaction.getRefundRequiredAmount())
                .message("Thanh toán tiền mặt thành công")
                .createdAt(transaction.getCreatedAt())
                .paidAtUtc(transaction.getPaidAtUtc())
                .build();
    }

    // ==================== TRUY VẤN ====================

    @Transactional(readOnly = true)
    public PaymentResponse getTransaction(String transactionId, User currentUser) {
        PaymentTransaction transaction = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                        "Không tìm thấy giao dịch: " + transactionId));
        accessPolicy.ensureCanAccessReservation(currentUser, transaction.getReservation());
        return PaymentResponse.from(transaction);
    }

    @Transactional(readOnly = true)
    public List<PaymentTransaction> getTransactionsByReservation(Long reservationId, User currentUser) {
        Reservation reservation = reservationRepository.findById(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        accessPolicy.ensureCanAccessReservation(currentUser, reservation);
        return transactionRepository.findByReservationId(reservationId);
    }
 
    public List<PaymentTransaction> getSuccessfulTransactions(Long reservationId) {
        return transactionRepository.findByReservationIdAndStatus(reservationId, PaymentStatus.SUCCESS);
    }

    // A replay must never issue a second intent under the original key. Read the
    // booking under lock before touching the transaction, as on first creation.
    @Transactional
    public PaymentResponse replayOnlinePayment(PaymentRequest request, String transactionId,
                                               User currentUser, String guestToken) {
        Reservation reservation = reservationRepository.findByIdForUpdate(request.getBookingId())
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        accessPolicy.ensureCanAccessReservation(currentUser, reservation, guestToken);
        PaymentTransaction payment = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!reservation.getId().equals(payment.getReservation().getId())) {
            throw new AppException(ErrorCode.INVALID_REQUEST);
        }
        if (payment.getPurpose() == PaymentPurpose.DEPOSIT) {
            return replayPaymentResponse(transactionId, currentUser, guestToken);
        }
        if (request.getWholeStay() != null && payment.getStatus() == PaymentStatus.SUCCESS) {
            return responseMapper.toResponse(payment);
        }
        if (payment.getStatus() == PaymentStatus.CANCELLED
                || payment.getStatus() == PaymentStatus.PENDING && !payment.hasLiveExpiry()) {
            throw new AppException(ErrorCode.FINAL_QR_EXPIRED);
        }
        if (payment.getStatus() != PaymentStatus.PENDING || reservation.getStatus() != ReservationStatus.CHECKED_IN) {
            throw new AppException(ErrorCode.DUPLICATE_RESOURCE, "Giao dịch đã kết thúc. Hãy kiểm tra lại số tiền đã thu.");
        }
        validateCollectionScope(reservation, null);
        var balance = collectibleBalance(reservation);
        // The idempotency store already matched the original payload. Opening this
        // intent may have expired another one, so the original revision is historical.
        if (payment.getCollectionIntent() == null
                ? !java.util.Objects.equals(payment.effectiveExpectedAmount(), balance.defaultAmount())
                : !balanceCalculator.canPresentQr(payment)) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Số cần thu đã thay đổi. Hãy kiểm tra lại đơn.");
        }
        return toSePayCreateResponse(payment, "Phiên VietQR đang chờ thanh toán");
    }

    // Old QR clients omit the quote. The amount always comes from the locked
    // reservation. A live QR itself changes the revision once, even if no money moved.
    private void validateQrQuote(PaymentRequest request, PaymentBalanceCalculator.PaymentBalance balance,
                                 PaymentTransaction pending) {
        String revision = request.getPaymentRevision();
        boolean staleAmount = request.getWholeStay() == null && request.getExpectedAmount() != null
                && request.getExpectedAmount() != balance.defaultAmount();
        boolean staleRevision = revision != null && !revision.equals(balance.paymentRevision())
                && (pending == null || !revision.equals(paymentRefundService.revisionBeforeQr(pending)));
        if (staleAmount || staleRevision) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Số cần thu đã thay đổi. Hãy kiểm tra lại trước khi tạo mã QR.");
        }
    }

    @Transactional(readOnly = true)
    public PaymentResponse replayPaymentResponse(
            String transactionId,
            User currentUser,
            String guestToken) {
        PaymentTransaction transaction = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                        "Không tìm thấy giao dịch thanh toán"));
        accessPolicy.ensureCanAccessReservation(currentUser, transaction.getReservation(), guestToken);
        if (balanceCalculator.canPresentQr(transaction)) {
            return toSePayCreateResponse(transaction, "Phiên VietQR đang chờ thanh toán");
        }
        return responseMapper.toResponse(transaction);
    }

    @Transactional(readOnly = true)
    public PaymentResponse getLatestWalkInPayment(Long reservationId, User currentUser) {
        Reservation reservation = reservationRepository.findById(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        accessPolicy.ensureCanAccessReservation(currentUser, reservation);
        PaymentTransaction transaction = transactionRepository.findByReservationId(reservationId).stream()
                .filter(payment -> payment.getPurpose() == PaymentPurpose.WALK_IN)
                .max(java.util.Comparator.comparing(
                        PaymentTransaction::getCreatedAt,
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())))
                .orElse(null);
        if (transaction == null) return null;
        if (balanceCalculator.canPresentQr(transaction)) {
            return toSePayCreateResponse(transaction, "Phiên VietQR walk-in đang chờ thanh toán");
        }
        return responseMapper.toResponse(transaction);
    }
    // ==================== HOÀN TIỀN ====================

    @Transactional
    public PaymentRefundResponse refund(RefundRequest request, User currentUser) {
        PaymentRefundResponse response = paymentRefundService.requestTransactionRefund(
                request, currentUser != null && hasText(currentUser.getUsername())
                        ? currentUser.getUsername() : "hotel_system");
        PaymentTransaction transaction = transactionRepository.findById(request.getTransactionId())
                .orElseThrow(() -> new AppException(ErrorCode.RESOURCE_NOT_FOUND,
                        "Không tìm thấy giao dịch: " + request.getTransactionId()));
        reservationAuditService.record(transaction.getReservation(), ReservationAuditAction.REFUND,
                "Tạo yêu cầu hoàn " + request.getAmount() + " VND qua " + response.getRefundChannel()
                        + " cho giao dịch " + transaction.getTxnRef());
        return response;
    }

    private void validateReservationCanAcceptPayment(Reservation reservation) {
        if (List.of(ReservationStatus.CANCELLED, ReservationStatus.CHECKED_OUT)
                .contains(reservation.getStatus())) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Không thể thanh toán cho đặt phòng đã hủy hoặc đã checkout");
        }
    }

    private void validateCollectionScope(Reservation reservation, Long collectionId) {
        if (collectionId == null && reservation.getStatus() == ReservationStatus.CHECKED_IN
                && reservationRepository.hasOpenRoomFolioCollection(reservation.getId())) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Có phiếu từng căn đang thu tiền. Hãy hoàn tất hoặc đóng phiếu tại Trả từng căn.");
        }
    }

    private void validateCashPaymentAllowed(Reservation reservation) {
        if (reservation.getStatus() != ReservationStatus.CHECKED_IN) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Tiền mặt chỉ dùng cho thanh toán cuối khi khách đã check-in. Đặt cọc dùng SePay VietQR");
        }
    }

    private void validateOnlinePaymentAllowed(Reservation reservation) {
        if (List.of(ReservationStatus.PAYMENT_PENDING, ReservationStatus.CHECKED_IN).contains(reservation.getStatus())) {
            return;
        }
        throw new AppException(ErrorCode.INVALID_REQUEST,
                "SePay VietQR chỉ dùng cho phiên đang chờ đặt cọc hoặc thanh toán cuối khi đã CHECKED_IN");
    }

    private void validateDepositHoldIsActive(Reservation reservation) {
        if (reservation.getStatus() != ReservationStatus.PAYMENT_PENDING) {
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        var holds = roomHoldRepository.findByReservationId(reservation.getId());
        long expectedHoldCount = reservationRoomTypeRepository.countByReservationId(reservation.getId());
        boolean allHoldsActive = expectedHoldCount > 0
                && holds.size() == expectedHoldCount
                && holds.stream().allMatch(hold -> hold.getStatus() == HoldStatus.ACTIVE
                        && hold.getExpiresAt().isAfter(now));
        if (!allHoldsActive) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Phiên giữ phòng đã hết hạn. Vui lòng tạo lại đặt phòng trước khi thanh toán");
        }
    }

    private void validateDraftDepositPaymentNotCreated(Reservation reservation) {
        if (reservation.getStatus() != ReservationStatus.PAYMENT_PENDING) {
            return;
        }

        boolean hasDepositPayment = transactionRepository
                .existsByReservationIdAndPurposeAndStatus(
                        reservation.getId(), PaymentPurpose.DEPOSIT, PaymentStatus.PENDING)
                || transactionRepository.existsByReservationIdAndPurposeAndStatus(
                        reservation.getId(), PaymentPurpose.DEPOSIT, PaymentStatus.SUCCESS);

        if (hasDepositPayment) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Đặt phòng này đã có giao dịch đặt cọc, không thể tạo thêm giao dịch cọc");
        }
    }

    private void validateNoPendingFinalPayment(Reservation reservation) {
        if (reservation.getStatus() == ReservationStatus.CHECKED_IN
                && (transactionRepository.existsByReservationIdAndPurposeAndStatus(
                        reservation.getId(), PaymentPurpose.FINAL_PAYMENT, PaymentStatus.PENDING)
                || transactionRepository.existsByReservationIdAndPurposeAndStatus(
                        reservation.getId(), PaymentPurpose.WALK_IN, PaymentStatus.PENDING))) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Reservation đang có một giao dịch online chờ xử lý. Vui lòng hoàn tất hoặc chờ giao dịch hết hạn");
        }
    }

    private PaymentPurpose resolvePaymentPurpose(Reservation reservation, PaymentPurpose requestedPurpose) {
        PaymentPurpose expected = reservation.getStatus() == ReservationStatus.PAYMENT_PENDING
                ? PaymentPurpose.DEPOSIT
                : PaymentPurpose.FINAL_PAYMENT;
        if (requestedPurpose == PaymentPurpose.WALK_IN && reservation.getStatus() == ReservationStatus.CHECKED_IN) {
            return PaymentPurpose.WALK_IN;
        }
        if (requestedPurpose != null && requestedPurpose != expected) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Mục đích thanh toán không phù hợp trạng thái reservation");
        }
        return expected;
    }

    // Only guard the creation of a new collection. Provider receipts already in flight
    // still go through normal allocation and reconciliation, including excess refunds.
    private PaymentBalanceCalculator.PaymentBalance collectibleBalance(Reservation reservation) {
        return collectibleBalance(reservation, null);
    }

    private PaymentBalanceCalculator.PaymentBalance collectibleBalance(Reservation reservation, StayTender tender) {
        var balance = balanceCalculator.resolve(reservation);
        // Only collectStay supplies a tender, after the locked per-room blocker check.
        if (balance.refundPending() && (tender == null || tender.slotId() == null)) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Hãy xử lý khoản hoàn đang chờ trước khi thu tiền.");
        }
        return balance;
    }

    // reservations.refundable_amount is NUMERIC(12,2). The full applicable amount
    // must remain representable even if all charges are subsequently reversed.
    static final long MAX_WHOLE_DONG = 9_999_999_999L;

    private long collectionAmount(PaymentRequest request, Reservation reservation, User operator,
                                  PaymentBalanceCalculator.PaymentBalance balance, Long scopedAmount,
                                  PaymentProvider method) {
        var quote = request.getWholeStay();
        if (quote == null) {
            long amount = scopedAmount != null ? scopedAmount : balance.defaultAmount();
            if (method == PaymentProvider.CASH && scopedAmount == null
                    && (!java.util.Objects.equals(request.getExpectedAmount(), amount)
                    || !hasText(request.getPaymentRevision())
                    || !request.getPaymentRevision().equals(balance.paymentRevision()))) {
                throw staleConfirmation();
            }
            validatePaymentAmount(amount, balance.remainingAmount());
            return amount;
        }

        if (scopedAmount != null || reservation.getStatus() != ReservationStatus.CHECKED_IN
                || request.getPurpose() != PaymentPurpose.FINAL_PAYMENT
                || request.getProvider() != null && request.getProvider() != method) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Chỉ thu toàn đơn khi khách đang lưu trú.");
        }
        User actor = cashierShiftService.lockCashOperator(operator);
        if (!(actor.getType() + ":" + actor.getId()).equals(quote.operator())) {
            throw new AppException(ErrorCode.CASHIER_SHIFT_FORBIDDEN, "Người thu đã thay đổi. Hãy xem lại đơn.");
        }
        Long amount = request.getExpectedAmount();
        if (amount == null || amount <= 0 || amount > MAX_WHOLE_DONG - balance.paidAmount()) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Số tiền muốn thu nằm ngoài giới hạn cho phép.");
        }
        long due = balance.signedBalance();
        String intent = amount > due ? "ADVANCE" : amount == due ? "FULL" : "PARTIAL";
        if (!intent.equals(quote.intent()) || !Long.valueOf(due).equals(quote.balance())
                || quote.version() == null || !quote.version().equals(reservation.getVersion())
                || !hasText(request.getPaymentRevision())) throw staleConfirmation();
        // Online revisions are checked after locating the possible pending QR.
        if (method == PaymentProvider.CASH && (quote.shiftId() == null
                || !request.getPaymentRevision().equals(balance.paymentRevision()))) throw staleConfirmation();
        return amount;
    }

    private AppException staleConfirmation() {
        return new AppException(ErrorCode.INVALID_REQUEST,
                "Số cần thu đã thay đổi. Hãy kiểm tra lại số tiền trước khi xác nhận.");
    }

    private void rememberConfirmation(PaymentRequest request, PaymentTransaction payment,
                                      PaymentBalanceCalculator.PaymentBalance balance) {
        var quote = request.getWholeStay();
        if (quote == null) return;
        payment.setCollectionIntent(quote.intent());
        payment.setConfirmedBalance(quote.balance());
        payment.setConfirmedVersion(quote.version());
        payment.setConfirmedRevision(balance.paymentRevision());
    }

    private void validatePaymentAmount(Long amount, long remainingAmount) {
        if (amount == null || amount <= 0) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Số tiền thanh toán không hợp lệ");
        }

        if (remainingAmount <= 0) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Đặt phòng đã thanh toán đủ");
        }
        if (amount > remainingAmount) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    String.format("Số tiền thanh toán vượt quá số còn lại %,d VND", remainingAmount));
        }
    }

    public List<PaymentRefundResponse> getPendingRefunds() {
        return paymentRefundService.getOperationalQueue();
    }

    public PaymentRefundResponse retryRefund(String refundId) {
        return paymentRefundService.retry(refundId);
    }

    private PaymentResponse toSePayCreateResponse(PaymentTransaction transaction, String message) {
        var instructions = sePayService.instructionsFor(transaction);
        return responseMapper.toSePayCreateResponse(transaction, instructions, message);
    }

    private PaymentTransaction findReusablePendingPayment(
            Reservation reservation,
            long expectedAmount,
            PaymentPurpose expectedPurpose, Long collectionId) {
        return transactionRepository.findByReservationId(reservation.getId()).stream()
                .filter(payment -> payment.getProvider() == PaymentProvider.SEPAY)
                .filter(payment -> payment.getStatus() == PaymentStatus.PENDING)
                .filter(payment -> payment.getPurpose() == expectedPurpose)
                .filter(payment -> payment.getStayTender() == null)
                .filter(payment -> java.util.Objects.equals(payment.getRoomFolioCollectionId(), collectionId))
                .filter(payment -> java.util.Objects.equals(payment.effectiveExpectedAmount(), expectedAmount))
                .filter(PaymentTransaction::hasLiveExpiry)
                .max(java.util.Comparator.comparing(PaymentTransaction::getCreatedAt,
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())))
                .orElse(null);
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
