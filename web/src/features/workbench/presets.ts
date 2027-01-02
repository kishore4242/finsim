import type { FaultRuleDto } from "@/api/types";

export interface WorkbenchPreset {
  label: string;
  /** The one rule the preset adds before its transfer and removes after it. */
  rule?: FaultRuleDto;
  amount: string;
  reference: string;
  keyPrefix: string;
}

export const PRESET_FROM = { institutionId: "bank-a", accountReference: "ACC-1" };
export const PRESET_TO = { institutionId: "bank-b", accountReference: "ACC-2" };

export const HAPPY_PATH: WorkbenchPreset = {
  label: "Happy Path ($100)",
  amount: "100.00",
  reference: "HAPPY-PATH",
  keyPrefix: "happy",
};

export const TIMEOUT: WorkbenchPreset = {
  label: "Timeout → UNKNOWN ($50)",
  rule: { target: "bank-b", type: "TIMEOUT", times: 1, probability: 1.0 },
  amount: "50.00",
  reference: "TIMEOUT-DEMO",
  keyPrefix: "chaos",
};

export const DUPLICATE_DELIVERY: WorkbenchPreset = {
  label: "Duplicate Delivery ($25)",
  rule: { target: "bank-b", type: "DUPLICATE_DELIVERY", times: 1, probability: 1.0 },
  amount: "25.00",
  reference: "DUP-DELIVERY",
  keyPrefix: "dup",
};

export const LOST_ACK: WorkbenchPreset = {
  label: "Lost Ack After Processing ($50)",
  rule: {
    target: "bank-b",
    type: "TIMEOUT",
    stage: "CREDIT",
    behavior: "RESPONSE_LOST_AFTER_PROCESSING",
    times: 1,
    probability: 1.0,
  },
  amount: "50.00",
  reference: "LOST-ACK-DEMO",
  keyPrefix: "lostack",
};

/** The rules that could change what a preset shows: those on either bank of its transfer. */
export function rulesInTheWay(rules: FaultRuleDto[], ownFaultId?: string): FaultRuleDto[] {
  const banks = [PRESET_FROM.institutionId, PRESET_TO.institutionId];
  return rules.filter(
    (rule) => rule.faultId !== ownFaultId && banks.includes(rule.target.trim().toLowerCase()),
  );
}

export function describeRule({ type, target, stage }: FaultRuleDto): string {
  return `${type} on ${target}${stage ? ` at ${stage}` : ""}`;
}
