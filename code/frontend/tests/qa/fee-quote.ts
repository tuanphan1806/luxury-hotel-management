type Statement = {
  reservationVersion: number;
  paymentRevision: string;
  requiredAmount: number;
  checkoutAdditionalFee?: number;
};

export async function feeQuote(read: <T>(path: string) => Promise<T>, checkout: string) {
  const id = checkout.split("/").pop();
  const bill = await read<Statement>("/api/reservations/" + id + "/checkout-reconciliation");
  return {
    reservationVersion: bill.reservationVersion,
    paymentRevision: bill.paymentRevision,
    expectedTotalAmount: bill.requiredAmount,
    expectedAdditionalFee: bill.checkoutAdditionalFee ?? 0,
  };
}
