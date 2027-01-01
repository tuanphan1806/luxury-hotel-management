export interface Movement {
  id: string; version: number; amount: number; reference?: string; occurred?: string;
  received?: string; attempt?: string; eligible: boolean; legacy?: boolean; wrongDestination?: boolean;
  awaitingEvidence?: boolean; supportingNotice?: boolean;
}
const checks = {
  PENDING: null,
  BANK_DELAY: "ORIGINAL_PAYMENT_AND_DESTINATION",
  NOT_DEBITED: "REJECTED_NO_LATE_DEBIT",
  RETURNED: "RETURN_FINAL_NO_LATE_DEBIT",
  WRONG_DESTINATION: "VERIFIED_MISDIRECTED",
} as const;
export type Finding = keyof typeof checks;
export interface BankDebitReview {
  holder?:string; receiver?:string; mandate?:string; reported?:string;
  snapshot: string; unclassified: boolean; wrongDestination: boolean; reopenAllowed: boolean;
  pendingAmount: number; unallocated: number; debits: Movement[]; credits: Movement[];
  history: {at:string; finding:Finding|"REOPEN"; reviewer:number; evidence?:string; reference?:string;
    amount:number; revision?:number; operator?:number; started?:string; occurred?:string}[];
}

// Earlier decisions alone do not restrict a later attempt with no bank movement.
export function reviewOnTicket(row: {
  refundChannel?: string; status?: string; debitHistory?: boolean; debitReviewRequired?: boolean;
}) {
  return row.refundChannel==="MANUAL_BANK_TRANSFER" &&
    (row.debitReviewRequired || (row.debitHistory && row.status==="FAILED"));
}

// FAILED is still an open debt after an unsuccessful transfer. Keep its ticket
// mounted on a no-change poll, including the manager's reopen action.
export function keepReviewOpen(next: BankDebitReview | undefined, current?: string) {
  return !!next && (next.unclassified || next.reopenAllowed || next.snapshot!==current);
}

export function singleDebit(rows: Movement[]) {
  return rows.length === 1 ? rows[0].id : "";
}

export function debitDecision(event: Movement | undefined, finding: Finding | "", value: string) {
  const evidence = value.trim();
  if (!finding || !event || evidence.length < 5 || evidence.length > 160 || /[0-9]{10,}/.test(evidence)) return null;
  if (event.wrongDestination && (finding === "BANK_DELAY" || finding === "NOT_DEBITED")) return null;
  if (finding !== "PENDING" && (!event.eligible || !/^(?=.*[0-9])(?=.*[a-z])[a-z0-9][a-z0-9/._-]{5,79}$/i.test(evidence)
    || event.reference?.toUpperCase() === evidence.toUpperCase())) return null;
  return { eventId:event.id, eventVersion:event.version, finding, evidence, confirmation:checks[finding] };
}
