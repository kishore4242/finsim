// @vitest-environment jsdom
import { cleanup, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "@/App";
import { ApiClientError } from "@/api/client";
import type { ConnectionMode, TraceEventDto, TransferResponse } from "@/api/types";
import { demoEngine, getDemoAccounts, resetDemoEngine } from "@/mocks/demoEngine";
import { renderWithProviders } from "@/test/renderWithProviders";
import { WorkbenchView } from "./WorkbenchView";

vi.mock("@/features/workbench/TopologyCanvas", () => ({ TopologyCanvas: () => null }));

/** The Demo API, whose answers a test can replace. It stands for a Live server too. */
const { replaced } = vi.hoisted(() => ({ replaced: { api: {} as object } }));
vi.mock("@/api/client", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/api/client")>();
  const demo = actual.createFinSimApi("demo");
  return { ...actual, createFinSimApi: () => ({ ...demo, ...replaced.api }) };
});

const button = (name: string | RegExp) => screen.getByRole("button", { name });
const pay = (amount: string) =>
  demoEngine.createTransfer("sandbox", `key-${Math.random()}`, {
    from: { institutionId: "bank-a", accountReference: "ACC-1" },
    to: { institutionId: "bank-b", accountReference: "ACC-2" },
    money: { amount, currency: "USD" },
    reference: "OUTCOME",
  });

const ready = (name: string | RegExp) =>
  waitFor(() => expect(button(name)).toBeEnabled(), { timeout: 5_000 });

async function run(preset: RegExp) {
  await ready(preset);
  await userEvent.click(button(preset));
  await userEvent.click(button("Run Preset"));
}

function open(mode: ConnectionMode, selected: TransferResponse | null = null) {
  function Session() {
    const [active, setActive] = useState(selected);
    return (
      <WorkbenchView mode={mode} networkId="sandbox" activeTransfer={active} onTransferCreated={setActive} />
    );
  }
  renderWithProviders(<Session />);
}

beforeEach(() => {
  resetDemoEngine();
  replaced.api = {};
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  window.history.replaceState({}, "", "/");
});

describe("the outcome of a payment (#303)", () => {
  it("is a rejection when the sender has nothing left, and the Demo offers a reset", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    pay("1000.00");
    window.history.replaceState({}, "", "/?tab=workbench&mode=demo");
    renderWithProviders(<App />);
    await run(/Happy Path/);

    expect(await screen.findByText(/was rejected: insufficient funds \(AM04, SOURCE\)/)).toBeInTheDocument();
    expect(screen.getByText(/AM04 \(SOURCE\)/)).toBeInTheDocument();
    expect(screen.queryByText(/completed \(/)).not.toBeInTheDocument();
    await userEvent.click(button("Reset Demo"));
    await waitFor(() => expect(getDemoAccounts()["bank-a:ACC-1"].balance).toBe("1000.00"));
    expect(screen.queryByRole("button", { name: "Reset Demo" })).not.toBeInTheDocument();
  });

  it.each([
    ["COMPLETED", /completed \(USD 100\.00\)/],
    ["UNKNOWN", /is UNKNOWN: bank-b has not confirmed the credit/],
    ["IN_PROGRESS", /is still in progress/],
    ["REJECTED", /was rejected \(AC04, DESTINATION\)/],
  ] as const)("is told of a preset and of a payment alike (%s)", async (state, message) => {
    const isRejected = state === "REJECTED";
    const transfer: TransferResponse = {
      ...pay("100.00"),
      state,
      pendingAction: state === "UNKNOWN" ? "RETRY_CREDIT" : "NONE",
      reasonCode: isRejected ? "AC04" : null,
      emittedBy: isRejected ? "DESTINATION" : null,
    };
    replaced.api = {
      createTransfer: async () => transfer,
      createTransferWithMeta: async () => ({ transfer, status: 201, replayed: false }),
    };
    open("live");
    await run(/Happy Path/);
    expect(await screen.findAllByText(message)).toHaveLength(1);
    await userEvent.click(button("Send Transfer"));
    await waitFor(() => expect(screen.getAllByText(message)).toHaveLength(2));
  });

  const credit = (
    idempotentReplay?: boolean,
    { status = "COMPLETED", target = "bank-b", ...request }: Record<string, unknown> = {},
  ): TraceEventDto => ({
    kind: "OUTBOUND_CALL",
    at: "2026-01-01T00:00:00Z",
    stage: "CREDIT_LEG",
    target: String(target),
    request: {
      transactionId: "tx-1",
      leg: "CREDIT",
      accountReference: "ACC-2",
      money: { amount: "25.00", currency: "USD" },
      reference: "OUTCOME",
      ...request,
    },
    response: { status, idempotentReplay },
  });
  const debit = (idempotentReplay: boolean) =>
    credit(idempotentReplay, { target: "bank-a", leg: "DEBIT", accountReference: "ACC-1" });
  const query = (paymentStatus: string): TraceEventDto => ({
    ...credit(),
    request: { method: "GET", path: "/finsim/v1/payments/tx-1?leg=CREDIT" },
    response: { status: 200, paymentStatus },
  });
  const rejected = { status: "REJECTED" };
  it.each<[string, TraceEventDto[] | Error, boolean]>([
    ["two deliveries with one effect", [debit(false), credit(false), credit(true)], true],
    ["a status query that agrees", [credit(false), credit(true), query("COMPLETED")], true],
    ["one delivery", [credit(false)], false],
    ["two that were both applied", [credit(false), credit(false)], false],
    ["a repeat alone", [credit(true)], false],
    ["a repeat before the original", [credit(true), credit(false)], false],
    ["two refusals", [credit(false, rejected), credit(true, rejected)], false],
    ["another effect after the repeat", [credit(false), credit(true), credit(false)], false],
    ["another effect before the repeat", [credit(false), credit(false), credit(true)], false],
    ["an original without a mark", [credit(), credit(true)], false],
    ["a repeat of the debit", [debit(false), debit(true), credit(false)], false],
    ["a repeat at another bank", [credit(false), credit(true, { target: "bank-c" })], false],
    ["both at another bank", [credit(false, { target: "bank-c" }), credit(true, { target: "bank-c" })], false],
    ["a repeat to another account", [credit(false), credit(true, { accountReference: "ACC-3" })], false],
    ["a repeat with another amount", [credit(false), credit(true, { money: { amount: "26.00", currency: "USD" } })], false],
    ["a repeat in another currency", [credit(false), credit(true, { money: { amount: "25.00", currency: "EUR" } })], false],
    ["a repeat with another reference", [credit(false), credit(true, { reference: "OTHER" })], false],
    ["a repeat of another transaction", [credit(false), credit(true, { transactionId: "tx-2" })], false],
    ["another transaction beside it", [credit(false), credit(true), credit(false, { transactionId: "tx-2" })], false],
    ["a reversal after it", [credit(false), credit(true), credit(false, { transactionId: "tx-1-rev" })], false],
    ["a status query that disagrees", [credit(false), credit(true), query("REJECTED")], false],
    ["no trace", new Error("offline"), false],
  ])("calls a duplicate delivery verified only by its trace: %s", async (_what, events, isVerified) => {
    const transfer = { ...pay("25.00"), transactionId: "tx-1" };
    replaced.api = {
      createTransfer: async () => transfer,
      getTrace: async () => {
        if (events instanceof Error) throw events;
        return { transactionId: "tx-1", events };
      },
    };
    open("live");
    await run(/Duplicate Delivery/);
    const said = await screen.findByText(/Transfer tx-1 completed/);
    if (isVerified) expect(said).toHaveTextContent(/second delivery that was not applied again/);
    else expect(said).toHaveTextContent(/requested, but the trace does not verify it/);
  });

  it("verifies the duplicate delivery of the Demo", async () => {
    open("demo");
    await run(/Duplicate Delivery/);
    expect(await screen.findByText(/second delivery that was not applied again/)).toBeInTheDocument();
  });
});

describe("a failed submission (#303)", () => {
  const unconfirmed = () => screen.queryByText(/outcome unconfirmed/);
  const key = () => screen.getByLabelText<HTMLInputElement>("Idempotency-Key").value;
  const lost = () => new TypeError("Failed to fetch");
  const refusal = (status: number, code: string) => new ApiClientError(status, code, `Because of ${code}`);
  const getTrace = async (transactionId: string) => ({ transactionId, events: [] });
  const selected = (): TransferResponse => ({
    ...pay("50.00"),
    transactionId: "tx-selected",
    state: "UNKNOWN",
    pendingAction: "RETRY_CREDIT",
  });

  it.each([
    [400, "INVALID_REQUEST"],
    [409, "IDEMPOTENCY_CONFLICT"],
    [422, "INSTITUTION_SUSPENDED"],
    [500, "SIMULATION_RESTORE_FAILED"],
  ])("with a definitive refusal says why, and nothing of an unconfirmed outcome (%s %s)", async (status, code) => {
    const fail = async () => Promise.reject(refusal(status, code));
    replaced.api = { getTrace, createTransfer: fail, createTransferWithMeta: fail };
    open("live", selected());
    for (const send of [() => userEvent.click(button("Send Transfer")), () => run(/Happy Path/)]) {
      await ready("Send Transfer");
      await send();
      expect(await screen.findByRole("alert")).toHaveTextContent(`Because of ${code}`);
      expect(unconfirmed()).not.toBeInTheDocument();
      expect(button("Resolve Transfer")).toBeEnabled();
    }
  });

  it.each([
    ["a lost answer", lost()],
    ["a gateway", new ApiClientError(504, "HTTP_504", "Gateway Timeout")],
    ["a proxy with a 4xx", new ApiClientError(408, "HTTP_408", "Request Timeout")],
    ["an unreadable success", new ApiClientError(201, "INVALID_RESPONSE", "Not a transfer")],
    ["an unresolved payment with this key", refusal(409, "RECONCILIATION_REQUIRED")],
    ["a payment that another request changed", refusal(409, "CONCURRENT_MODIFICATION")],
  ])("keeps its key and hides Resolve of another payment after %s", async (_what, error) => {
    const sent: string[] = [];
    const fail = async (_networkId: string, idempotencyKey: string) => {
      sent.push(idempotencyKey);
      throw error;
    };
    replaced.api = { getTrace, createTransfer: fail, createTransferWithMeta: fail };
    open("live", selected());
    for (const send of [() => userEvent.click(button("Send Transfer")), () => run(/Happy Path/)]) {
      await ready("Send Transfer");
      const before = sent.length;
      await send();
      await waitFor(() => expect(sent).toHaveLength(before + 1));
      await waitFor(() => expect(screen.getByText(sent[before])).toBeInTheDocument());
      expect(unconfirmed()).toBeInTheDocument();
      expect(key()).toBe(sent.at(-1));
      expect(screen.queryByRole("button", { name: "Resolve Transfer" })).not.toBeInTheDocument();
      expect(button("Replay original request")).toBeDisabled();
    }
    expect(sent).toHaveLength(2);
  });

  it("does not settle an earlier uncertain payment when a later one or its replay is refused", async () => {
    const sent: string[] = [];
    const errors = [lost(), refusal(409, "IDEMPOTENCY_CONFLICT"), refusal(400, "INVALID_REQUEST"), lost()];
    replaced.api = {
      getTrace,
      createTransferWithMeta: async (_networkId: string, idempotencyKey: string) => {
        sent.push(idempotencyKey);
        throw errors[sent.length - 1];
      },
    };
    open("demo", selected());
    await ready("Send Transfer");
    await userEvent.click(button("Send Transfer"));
    await waitFor(() => expect(unconfirmed()).toBeInTheDocument());

    await userEvent.click(button("Generate new idempotency key"));
    await userEvent.click(button("Send Transfer"));
    expect(await screen.findByText(/^409 IDEMPOTENCY_CONFLICT/, { selector: "[role=alert] *" })).toBeInTheDocument();
    for (const count of [3, 4]) {
      await userEvent.click(button("Replay original request"));
      await waitFor(() => expect(sent).toHaveLength(count));
      await ready("Replay original request");
      expect(unconfirmed()).toBeInTheDocument();
      expect(screen.getByText(sent[0])).toBeInTheDocument();
      expect(screen.queryByRole("button", { name: "Resolve Transfer" })).not.toBeInTheDocument();
    }
    expect(sent).toEqual([sent[0], expect.not.stringMatching(sent[0]), sent[0], sent[0]]);
  });

  it("leaves a payment whose ID is known on screen when its replay gets no answer", async () => {
    const transfer = selected();
    let count = 0;
    replaced.api = {
      getTrace,
      createTransferWithMeta: async () => {
        count += 1;
        if (count > 1) throw lost();
        return { transfer, status: 201, replayed: false };
      },
    };
    open("demo");
    await ready("Send Transfer");
    await userEvent.click(button("Send Transfer"));
    await ready("Replay original request");
    await userEvent.click(button("Replay original request"));
    expect(await screen.findByRole("alert")).toHaveTextContent("Failed to fetch");
    expect(unconfirmed()).not.toBeInTheDocument();
    expect(button("Resolve Transfer")).toBeEnabled();
  });
});
