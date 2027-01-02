import { Archive, History, RotateCcw, Save } from "lucide-react";
import type { FormEvent } from "react";
import type { ConnectionMode, SimulationSnapshot } from "@/api/types";
import type { RestorableSnapshot } from "./useSimulationControls";
import { formatVirtualTimestampCompact } from "./virtualClockUtils";

const BUTTON =
  "inline-flex shrink-0 items-center justify-center gap-1 rounded-lg border border-slate-200 bg-white px-2.5 py-1.5 text-xs font-semibold text-slate-700 transition hover:bg-slate-100 disabled:cursor-not-allowed disabled:opacity-50 dark:border-slate-700 dark:bg-slate-800 dark:text-slate-200 dark:hover:bg-slate-700";
const INPUT =
  "min-w-0 flex-1 rounded-lg border border-slate-200 bg-slate-50 px-2.5 py-1.5 text-xs disabled:opacity-50 dark:border-slate-700 dark:bg-slate-950";
const NOTE = "text-[11px] text-slate-600 dark:text-slate-400";
const LIST = "max-h-48 space-y-1.5 overflow-y-auto";
const WARNING =
  "rounded-lg border border-amber-200 bg-amber-50 px-2.5 py-2 text-[11px] text-amber-900 dark:border-amber-500/30 dark:bg-amber-950/40 dark:text-amber-200";

interface SimulationControlsProps {
  mode: ConnectionMode;
  server: string;
  snapshots: SimulationSnapshot[];
  /** Whether the last read of the list failed, so that `snapshots` can be out of date. */
  isListUnread: boolean;
  /** How many snapshots the server holds at most, if it says so. */
  limit?: number;
  /** The boot of the server that runs now, if it says so. */
  bootId?: string;
  name: string;
  onNameChange: (name: string) => void;
  pastedId: string;
  onPastedIdChange: (snapshotId: string) => void;
  /** Why a snapshot can be neither saved nor restored now, unless the whole panel says it. */
  problem?: string;
  canUseSnapshots: boolean;
  canRetire: boolean;
  canReset: boolean;
  onSave: () => void;
  onRestore: (snapshot: RestorableSnapshot) => void;
  onRetire: (snapshot: SimulationSnapshot) => void;
  onReset: () => void;
}

function SnapshotText({ snapshot, hasId }: { snapshot: SimulationSnapshot; hasId: boolean }) {
  return (
    <div className="min-w-0 flex-1 basis-40">
      <p className="truncate text-xs font-semibold text-slate-900 dark:text-slate-100">
        {snapshot.name}
      </p>
      <p className={NOTE}>{formatVirtualTimestampCompact(snapshot.virtualTimestamp)}</p>
      {hasId && <p className={`${NOTE} break-all font-mono`}>{snapshot.snapshotId}</p>}
    </div>
  );
}

export function SimulationControls({
  mode,
  server,
  snapshots,
  isListUnread,
  limit,
  bootId,
  name,
  onNameChange,
  pastedId,
  onPastedIdChange,
  problem,
  canUseSnapshots,
  canRetire,
  canReset,
  onSave,
  onRestore,
  onRetire,
  onReset,
}: SimulationControlsProps) {
  const isLive = mode === "live";
  const liveConsequences =
    "Payments of the run that ends stay readable by their ID. The banks keep the balances they hold themselves.";

  // A list from before a restart still calls the snapshots restorable that ended with it.
  const isRestorable = (snapshot: SimulationSnapshot) =>
    snapshot.restorable && (bootId === undefined || snapshot.bootId === bootId);
  const restorable = snapshots.filter(isRestorable);
  const ended = snapshots.filter((snapshot) => !isRestorable(snapshot));
  const isFull = limit !== undefined && restorable.length >= limit;

  const handleSave = (event: FormEvent) => {
    event.preventDefault();
    onSave();
  };

  const handleRestore = (snapshot: RestorableSnapshot) => {
    const question = isLive
      ? `Restore snapshot "${snapshot.name}" on ${server}? Every client of this server moves to a new run with the balances, open card holds, fault rules and virtual clock of the snapshot. ${liveConsequences}`
      : `Restore snapshot "${snapshot.name}"? Balances, open card holds, fault rules and the virtual clock go back to it. All payments of this Demo session are removed. Institutions and networks stay as they are.`;
    if (window.confirm(question)) onRestore(snapshot);
  };

  const handleRetire = (snapshot: SimulationSnapshot) => {
    const question = isLive
      ? `Retire snapshot "${snapshot.name}" on ${server}? No client can restore it again. Its record stays on the server.`
      : `Retire snapshot "${snapshot.name}"? It cannot be restored again.`;
    if (window.confirm(question)) onRetire(snapshot);
  };

  const handleRestoreById = (event: FormEvent) => {
    event.preventDefault();
    const snapshotId = pastedId.trim();
    handleRestore({ snapshotId, name: snapshotId });
  };

  const handleReset = () => {
    // The Demo reset asks by itself, and only if there is something to lose.
    const question = `Reset the simulation on ${server}? Every client of this server moves to a new run with the starting balances and virtual clock, without card holds and fault rules. ${liveConsequences}`;
    if (!isLive || window.confirm(question)) onReset();
  };

  return (
    <section
      aria-labelledby="simulation-controls-heading"
      className="mt-3 space-y-2 border-t border-slate-100 pt-2.5 dark:border-slate-800"
    >
      <h2
        id="simulation-controls-heading"
        className="text-[11px] font-medium text-slate-600 dark:text-slate-400"
      >
        Snapshots and Reset
      </h2>
      {problem && (
        <p className={WARNING}>{problem}</p>
      )}
      <form onSubmit={handleSave} className="flex gap-1.5">
        <input
          type="text"
          aria-label="Snapshot name"
          placeholder="Snapshot name"
          maxLength={128}
          value={name}
          onChange={(event) => onNameChange(event.target.value)}
          disabled={!canUseSnapshots}
          className={INPUT}
        />
        <button type="submit" disabled={!canUseSnapshots || isFull || !name.trim()} className={BUTTON}>
          <Save className="h-3 w-3 text-signal-600 dark:text-signal-400" />
          Save Snapshot
        </button>
      </form>
      {limit !== undefined && (
        <p className={isFull ? WARNING : NOTE}>
          {restorable.length} of {limit} places taken.{isFull && " Retire a snapshot to save another."}
        </p>
      )}
      {isListUnread && (
        <p className={WARNING}>
          The list of snapshots cannot be read.
          {snapshots.length > 0 && " What is shown may be out of date."}
        </p>
      )}
      {restorable.length > 0 && (
        <ul aria-label="Snapshots" tabIndex={0} className={LIST}>
          {restorable.map((snapshot) => (
            <li key={snapshot.snapshotId} className="flex flex-wrap items-center gap-x-2 gap-y-1">
              <SnapshotText snapshot={snapshot} hasId={isLive} />
              <div className="flex shrink-0 gap-1.5">
                <button
                  type="button"
                  aria-label={`Restore ${snapshot.name}`}
                  disabled={!canUseSnapshots}
                  onClick={() => handleRestore(snapshot)}
                  className={BUTTON}
                >
                  <History className="h-3 w-3 text-signal-600 dark:text-signal-400" />
                  Restore
                </button>
                <button
                  type="button"
                  aria-label={`Retire ${snapshot.name}`}
                  disabled={!canRetire}
                  onClick={() => handleRetire(snapshot)}
                  className={BUTTON}
                >
                  <Archive className="h-3 w-3 text-signal-600 dark:text-signal-400" />
                  Retire
                </button>
              </div>
            </li>
          ))}
        </ul>
      )}
      {ended.length > 0 && (
        <details>
          <summary className={`${NOTE} cursor-pointer`}>History ({ended.length})</summary>
          <p className={`${NOTE} my-1.5`}>
            Saved before the server restarted. They cannot be restored and take no place.
          </p>
          <ul aria-label="Snapshot history" tabIndex={0} className={LIST}>
            {ended.map((snapshot) => (
              <li key={snapshot.snapshotId}>
                <SnapshotText snapshot={snapshot} hasId />
              </li>
            ))}
          </ul>
        </details>
      )}
      {isLive && (
        <form onSubmit={handleRestoreById} className="flex gap-1.5">
          <input
            type="text"
            aria-label="Snapshot ID"
            placeholder="Snapshot ID"
            value={pastedId}
            onChange={(event) => onPastedIdChange(event.target.value)}
            disabled={!canUseSnapshots}
            className={`${INPUT} font-mono`}
          />
          <button type="submit" disabled={!canUseSnapshots || !pastedId.trim()} className={BUTTON}>
            <History className="h-3 w-3 text-signal-600 dark:text-signal-400" />
            Restore by ID
          </button>
        </form>
      )}
      <p className={NOTE}>
        {isLive
          ? "A snapshot can be restored until it is retired or the server restarts."
          : "A snapshot can be restored until it is retired or this page is reloaded."}
      </p>
      <button type="button" disabled={!canReset} onClick={handleReset} className={BUTTON}>
        <RotateCcw className="h-3 w-3 text-signal-600 dark:text-signal-400" />
        Reset Simulation
      </button>
    </section>
  );
}
