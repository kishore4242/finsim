import type { TransferResponse } from "@/api/types";
import type { ToastType } from "@/components/shared/Toast";
import { formatMoney } from "@/lib/utils";

const REASONS: Record<string, string> = { AM04: "insufficient funds" };

function missingAnswer({ pendingAction, from, to }: TransferResponse): string {
  if (pendingAction === "RETRY_CREDIT") return `${to.institutionId} has not confirmed the credit`;
  if (pendingAction === "REVERSE_DEBIT") return `${from.institutionId} has not confirmed the refund`;
  return "the answers of the participants do not say how far it got";
}

/**
 * What to say of a transfer that a payment, a replay, a preset or a resolve gave back. An answered request says
 * nothing of its own: the server gives a transfer that ends REJECTED or UNKNOWN with a 2xx too.
 */
export function transferOutcome(
  transfer: TransferResponse,
  isResolve = false,
): [message: string, type: ToastType] {
  const { transactionId, state, reasonCode, emittedBy, needsManualReview, money } = transfer;
  const name = `Transfer ${transactionId}`;
  if (state === "COMPLETED") {
    return [
      isResolve
        ? `${name} resolved (${state})`
        : `${name} completed (${formatMoney(money.amount, money.currency)})`,
      "success",
    ];
  }
  if (state === "REJECTED") {
    const reason = reasonCode && REASONS[reasonCode] ? `: ${REASONS[reasonCode]}` : "";
    const code = [reasonCode, emittedBy].filter(Boolean).join(", ");
    return [`${name} was rejected${reason}${code && ` (${code})`}`, "error"];
  }
  if (state !== "UNKNOWN") {
    return [`${name} is still in progress (${state}). Its outcome is not known yet.`, "info"];
  }
  const next = needsManualReview
    ? "It needs a manual review."
    : isResolve
      ? "Resolve it again later."
      : "Resolve it before you send it again.";
  return [`${name} is ${isResolve ? "still " : ""}UNKNOWN: ${missingAnswer(transfer)}. ${next}`, "warning"];
}
