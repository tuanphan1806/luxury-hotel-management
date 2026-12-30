interface Permit {
  status: string; screenOwner?: boolean; mine?: boolean; mayHandOver?: boolean;
  verificationRequired?: boolean; payoutReconciliationRequired?: boolean;
  reportedCash?: boolean; cashBlock?: string; validUntil?: string;
}

export function activeInstruction(row: Permit, now = Date.now()): boolean {
  return row.status === "REQUESTED" && !!row.screenOwner && !!row.mine && !!row.mayHandOver
    && !row.verificationRequired && !row.reportedCash && !row.payoutReconciliationRequired && !row.cashBlock
    && (!row.validUntil || Date.parse(row.validUntil) > now);
}

interface ReviewedClaim {
  refundId: string;
  refundVersion?: number;
  proposedDrawer?: number;
  cashDrawer?: number;
  cashSource?: string;
}
export function sameReview(previous: ReviewedClaim, next: ReviewedClaim) {
  return previous.refundId === next.refundId && previous.refundVersion === next.refundVersion
    && previous.proposedDrawer === next.proposedDrawer && previous.cashDrawer === next.cashDrawer
    && previous.cashSource === next.cashSource;
}

export function canStartFromQueue(preview: boolean, current: { cancellationRefund?: boolean }) {
  return !preview && !current.cancellationRefund;
}
