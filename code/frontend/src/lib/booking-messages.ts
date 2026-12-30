type Translate = (vi: string, en: string) => string;

export interface BookingSnapshot {
  status: string;
  rejectedByStaff?: boolean;
  paidAmount?: number;
  totalAmount?: number;
  requiredInitialPayment?: number;
  paymentPlan?: string;
}

export function bookingMessage(booking: BookingSnapshot | undefined, t: Translate) {
  if (booking?.rejectedByStaff) return t("Khách sạn đã từ chối đơn.", "The hotel declined the booking.");
  switch (booking?.status) {
    case "PAYMENT_PENDING": return t("Đơn đang chờ thanh toán.", "Booking awaiting payment.");
    case "DRAFT": return t("Đơn đang chờ khách sạn xác nhận.", "Awaiting confirmation from the hotel.");
    case "CONFIRMED": return t("Khách sạn đã xác nhận đơn.", "The hotel confirmed the booking.");
    case "CANCELLATION_PENDING": return t("Yêu cầu hủy đang chờ duyệt.", "Cancellation awaiting approval.");
    case "CANCELLED": return t("Đơn đã hủy.", "Booking cancelled.");
    case "CHECKED_IN": return t("Đã nhận phòng.", "Checked in.");
    case "CHECKED_OUT": return t("Đã trả phòng.", "Checked out.");
    case "NO_SHOW": return t("Không đến nhận phòng.", "No-show.");
    default: return t("Chưa xác minh được trạng thái đơn. Hãy kiểm tra lại đơn.", "Booking status unavailable. Check the booking again.");
  }
}

// A DEPOSIT transaction can cover a 100% prepayment. Never classify by purpose alone.
export function receiptMessage(booking: BookingSnapshot | undefined, t: Translate, locale: string,
  amount = booking?.paidAmount, transaction = false) {
  if (amount == null || amount === 0) {
    if (transaction) return t("Đã ghi nhận giao dịch.", "Payment recorded.");
    if (booking?.status === "PAYMENT_PENDING") return t("Nếu đã chuyển, hãy kiểm tra lại đơn trước khi thanh toán thêm.", "If you already paid, check the booking before sending more money.");
    if (amount == null) return t("Chưa có số liệu thanh toán. Hãy kiểm tra lại trước khi chuyển tiền.", "Payment details unavailable. Check before paying.");
    return t("Số tiền đang ghi nhận cho đơn · 0 ₫.", "Net amount credited · ₫0.");
  }
  const money = new Intl.NumberFormat(locale, { style: "currency", currency: "VND", maximumFractionDigits: 0 }).format(amount);
  if (booking && ["DRAFT", "CONFIRMED", "PAYMENT_PENDING"].includes(booking.status)) {
    if (booking.totalAmount === amount) return t(`Đã nhận đủ ${money}.`, `Paid in full · ${money}.`);
    if (booking.paymentPlan === "DEPOSIT_50" && booking.requiredInitialPayment === amount && amount < (booking.totalAmount ?? 0)) {
      return t(`Đã nhận tiền cọc ${money}.`, `Deposit received · ${money}.`);
    }
  }
  return transaction ? t(`Đã ghi nhận ${money} cho đơn.`, `Credited to the booking · ${money}.`)
    : t(`Số tiền đang ghi nhận cho đơn · ${money}.`, `Net payment after refunds · ${money}.`);
}
