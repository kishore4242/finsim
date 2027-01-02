/** A payment that the Cockpit itself refused: nothing was sent. */
export class NotSentError extends Error {}

/**
 * The refusals of a new payment that come before anything is stored or sent to a participant. RECONCILIATION_REQUIRED
 * is not one of them: a payment with this key exists, and its outcome is not known.
 */
const REFUSALS = [
  "INVALID_REQUEST",
  "MISSING_IDEMPOTENCY_KEY",
  "IDEMPOTENCY_CONFLICT",
  "NETWORK_NOT_FOUND",
  "INSTITUTION_NOT_FOUND",
  "INSTITUTION_SUSPENDED",
  "NOT_A_MEMBER",
  "CAPABILITY_NOT_SUPPORTED",
  "ROUTING_ERROR",
  "ADMIN_DISABLED",
  "SIMULATION_BUSY",
  "SIMULATION_RESTORE_FAILED",
  "DEMO_RESET",
];

/** Whether a failed submission certainly made no payment. Any other failure can hide one, whatever its HTTP status. */
export function isRefusal(error: unknown): boolean {
  if (error instanceof NotSentError) return true;
  const code = (error as { code?: unknown } | null | undefined)?.code;
  return typeof code === "string" && REFUSALS.includes(code);
}
