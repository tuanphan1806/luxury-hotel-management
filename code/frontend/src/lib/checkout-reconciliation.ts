type Localize = (vi: string, en: string) => string;

const vnd = new Intl.NumberFormat("vi-VN", {
  style: "currency", currency: "VND", maximumFractionDigits: 0,
});

export function formatVND(value?: number | null) {
  return typeof value === "number" && Number.isFinite(value) ? vnd.format(value) : "-";
}

// The API and historical snapshots both contain the original blocker text.
// Translate only complete, known messages. Keep unknown evidence verbatim.
export function checkoutReason(reason: string, localize: Localize): string {
  switch (reason) {
    case "Reservation không ở trạng thái CHECKED_IN":
      return localize("Đơn không ở trạng thái đang lưu trú.", "This reservation is not checked in.");
    case "Một phiếu từng căn đang thu tiền. Hãy xử lý phiếu trước khi quyết toán đoàn.":
      return localize("Hãy xử lý phiếu từng căn đang thu tiền trước khi quyết toán đoàn.",
        "Finish the open room payment before settling the group.");
    case "Còn dịch vụ đang REQUESTED hoặc CONFIRMED":
      return localize("Còn dịch vụ đã yêu cầu hoặc đã xác nhận chưa được xử lý.",
        "Some requested or confirmed services still need attention.");
    case "Còn payment cuối đang PENDING":
      return localize("Có giao dịch đang chờ xác nhận thanh toán.", "A payment is awaiting confirmation.");
  }

  const missing = /^Còn thiếu (\d+) VND$/.exec(reason);
  if (missing) {
    const amount = vnd.format(BigInt(missing[1]));
    return localize(`Còn thiếu ${amount}.`, `${amount} remains due.`);
  }
  const excess = /^Còn thừa (\d+) VND cần hoàn$/.exec(reason);
  if (excess) {
    const amount = vnd.format(BigInt(excess[1]));
    return localize(`Cần hoàn lại ${amount} tiền thừa.`, `Refund the excess of ${amount}.`);
  }
  const pending = /^Còn (\d+) VND đang chờ hoàn tiền$/.exec(reason);
  if (pending) {
    const amount = vnd.format(BigInt(pending[1]));
    return localize(`Còn ${amount} đang chờ hoàn tiền.`, `A refund of ${amount} is pending.`);
  }
  const uncovered = /^Còn (\d+) VND nghĩa vụ hoàn chưa được tạo lại$/.exec(reason);
  if (uncovered) {
    const amount = vnd.format(BigInt(uncovered[1]));
    return localize(`Cần tạo lại yêu cầu hoàn ${amount}.`, `Recreate the refund request for ${amount}.`);
  }
  return reason;
}

export const checkoutIssueLabels = {
  PROVIDER_EVENT_UNMATCHED: ["Giao dịch SePay chưa được liên kết đúng", "Unmatched SePay event"],
  LEDGER_DATA_INCONSISTENCY: ["Số liệu sổ kế toán chưa khớp", "Ledger data inconsistency"],
  MIGRATION_DATA_INCONSISTENCY: ["Sai lệch dữ liệu cũ hoặc dữ liệu chuyển đổi", "Migration or legacy inconsistency"],
  OTHER_TECHNICAL_EXCEPTION: ["Lỗi tích hợp khác", "Other integration issue"],
} as const;

export function checkoutIssue(code: string, localize: Localize) {
  if (!Object.hasOwn(checkoutIssueLabels, code)) return code;
  const [vi, en] = checkoutIssueLabels[code as keyof typeof checkoutIssueLabels];
  return localize(vi, en);
}
