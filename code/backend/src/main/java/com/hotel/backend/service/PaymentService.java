package com.hotel.backend.service;
import com.hotel.backend.dto.request.PaymentRequest;
import com.hotel.backend.dto.request.RefundRequest;
import com.hotel.backend.dto.response.PaymentResponse;
import com.hotel.backend.dto.response.PaymentRefundResponse;

import com.hotel.backend.entity.PaymentTransaction;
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
        var balance = collectibleBalance(reservation);
        long amount = folioAmount == null ? balance.defaultAmount() : folioAmount;
        validatePaymentAmount(amount, balance.remainingAmount());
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
        PaymentTransaction reusablePayment = findReusablePendingPayment(reservation, amount, purpose, collectionId);
        if (collectionId == null && reservation.getStatus() == ReservationStatus.CHECKED_IN) {
            // The quote may have been opened before the QR or while it was pending.
            validateQrQuote(request, balance, reusablePayment != null ? reusablePayment : expired);
        }
        if (reusablePayment != null) {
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

    /**
     * Người dùng chủ động rời trang QR: hủy transaction đang chờ và nhả hold
     * ngay. UUID transaction là capability khó đoán; thao tác idempotent và chỉ
     * tác động khi tiền chưa được backend ghi nhận.
     */
    public void abandonPendingPayment(String transactionId) {
        paymentSessionExpiryService.abandon(transactionId);
    }

    @Transactional
    public PaymentResponse createCashPayment(PaymentRequest request, HttpServletRequest httpRequest, User currentUser) {
        return createCashPayment(request, httpRequest, currentUser, null, null);
    }

    // Called only under the reservation lock after the room folio has priced the exact outstanding amount.
    @Transactional
    PaymentResponse createCashPayment(PaymentRequest request, HttpServletRequest httpRequest, User currentUser,
                                      Long roomFolioAmount, Long collectionId) {
        String ipAddress = clientIpResolver.resolve(httpRequest);
        // Cash collection shares the same critical section as online payment so
        // two front-desk requests cannot collect the same remaining balance.
        Reservation reservation = reservationRepository.findByIdForUpdate(request.getBookingId())
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        accessPolicy.ensureCanAccessReservation(currentUser, reservation);
        validateReservationCanAcceptPayment(reservation);
        validateCashPaymentAllowed(reservation);
        validateCollectionScope(reservation, collectionId);
        validateNoPendingFinalPayment(reservation);
        var balance = collectibleBalance(reservation);
        long amount = roomFolioAmount != null ? roomFolioAmount : balance.defaultAmount();
        // The room-folio path already compares its own quote and cash tender under this lock.
        if (roomFolioAmount == null && (!java.util.Objects.equals(request.getExpectedAmount(), amount)
                || !hasText(request.getPaymentRevision()) || !request.getPaymentRevision().equals(balance.paymentRevision()))) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Số cần thu đã thay đổi. Hãy kiểm tra lại số tiền trước khi xác nhận.");
        }
        validatePaymentAmount(amount, balance.remainingAmount());

        String txnRef = PaymentUtil.generateTxnRef("CASH-" + request.getBookingId());
        String orderInfo = request.getOrderInfo() != null
                ? request.getOrderInfo()
                : "Thanh toan tien mat dat phong " + request.getBookingId();

        LocalDateTime paidAt = LocalDateTime.now();
        PaymentTransaction transaction = PaymentTransaction.builder()
                .reservation(reservation)
                .txnRef(txnRef)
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

        transaction = transactionRepository.save(transaction);
        cashierShiftService.recordCashPayment(transaction, currentUser,
                httpRequest == null ? null : httpRequest.getHeader("X-Cashier-Shift"));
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
        if (!java.util.Objects.equals(payment.effectiveExpectedAmount(), balance.defaultAmount())) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Số cần thu đã thay đổi. Hãy kiểm tra lại đơn.");
        }
        return toSePayCreateResponse(payment, "Phiên VietQR đang chờ thanh toán");
    }

    // Old QR clients omit the quote. The amount always comes from the locked
    // reservation. A live QR itself changes the revision once, even if no money moved.
    private void validateQrQuote(PaymentRequest request, PaymentBalanceCalculator.PaymentBalance balance,
                                 PaymentTransaction pending) {
        String revision = request.getPaymentRevision();
        boolean staleAmount = request.getExpectedAmount() != null && request.getExpectedAmount() != balance.defaultAmount();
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
        var balance = balanceCalculator.resolve(reservation);
        if (balance.refundPending()) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Hãy xử lý khoản hoàn đang chờ trước khi thu tiền.");
        }
        return balance;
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
