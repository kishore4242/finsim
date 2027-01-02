import { expect, it } from "vitest";
import type { TransferResponse } from "@/api/types";
import { transferOutcome } from "@/lib/transferOutcome";

const transfer = {
  transactionId: "tx-1",
  state: "UNKNOWN",
  reasonCode: null,
  emittedBy: null,
  pendingAction: "NONE",
  needsManualReview: false,
  from: { institutionId: "bank-a", accountReference: "ACC-1" },
  to: { institutionId: "bank-b", accountReference: "ACC-2" },
  money: { amount: "100.00", currency: "USD" },
} as TransferResponse;

it.each<[Partial<TransferResponse>, payment: string, resolve: string, type: string]>([
  [{ state: "COMPLETED" }, "completed (USD 100.00)", "resolved (COMPLETED)", "success"],
  [
    { state: "REJECTED", reasonCode: "AM04", emittedBy: "SOURCE" },
    "was rejected: insufficient funds (AM04, SOURCE)",
    "was rejected: insufficient funds (AM04, SOURCE)",
    "error",
  ],
  [{ state: "REJECTED", reasonCode: "AC04" }, "was rejected (AC04)", "was rejected (AC04)", "error"],
  [{ state: "REJECTED" }, "was rejected", "was rejected", "error"],
  [
    { pendingAction: "RETRY_CREDIT" },
    "is UNKNOWN: bank-b has not confirmed the credit. Resolve it before you send it again.",
    "is still UNKNOWN: bank-b has not confirmed the credit. Resolve it again later.",
    "warning",
  ],
  [
    { pendingAction: "REVERSE_DEBIT", needsManualReview: true },
    "is UNKNOWN: bank-a has not confirmed the refund. It needs a manual review.",
    "is still UNKNOWN: bank-a has not confirmed the refund. It needs a manual review.",
    "warning",
  ],
  [
    {},
    "is UNKNOWN: the answers of the participants do not say how far it got. Resolve it before you send it again.",
    "is still UNKNOWN: the answers of the participants do not say how far it got. Resolve it again later.",
    "warning",
  ],
  [
    { state: "IN_PROGRESS" },
    "is still in progress (IN_PROGRESS). Its outcome is not known yet.",
    "is still in progress (IN_PROGRESS). Its outcome is not known yet.",
    "info",
  ],
])("tells the outcome of a transfer by its state (%o)", (overrides, payment, resolve, type) => {
  const given = { ...transfer, ...overrides };
  expect(transferOutcome(given)).toEqual([`Transfer tx-1 ${payment}`, type]);
  expect(transferOutcome(given, true)).toEqual([`Transfer tx-1 ${resolve}`, type]);
});
