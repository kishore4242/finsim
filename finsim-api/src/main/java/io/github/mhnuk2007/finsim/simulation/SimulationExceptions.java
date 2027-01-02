package io.github.mhnuk2007.finsim.simulation;

import io.github.mhnuk2007.finsim.core.ApiErrorCode;
import java.time.Instant;

/** Exceptions exposed by the {@code finsim.simulation} module API. */
public final class SimulationExceptions {

  private SimulationExceptions() {}

  public abstract static class SimulationException extends RuntimeException {
    private final String code;

    protected SimulationException(ApiErrorCode code, String message) {
      super(message);
      this.code = code.code();
    }

    public String code() {
      return code;
    }
  }

  public static class SimulationControlDisabledException extends SimulationException {
    public SimulationControlDisabledException(String message) {
      super(ApiErrorCode.SIMULATION_CONTROL_DISABLED, message);
    }
  }

  public static class InvalidSimulationRequestException extends SimulationException {
    public InvalidSimulationRequestException(String message) {
      super(ApiErrorCode.INVALID_REQUEST, message);
    }
  }

  /** The request names a run that is not active (HTTP 409). Nothing was changed or sent. */
  public static class SimulationRunEndedException extends SimulationException {
    private final String runId;
    private final String activeRunId;

    public SimulationRunEndedException(String runId, String activeRunId) {
      super(
          ApiErrorCode.SIMULATION_RUN_ENDED,
          "Simulation run '%s' is not active. The active run is '%s'."
              .formatted(runId, activeRunId));
      this.runId = runId;
      this.activeRunId = activeRunId;
    }

    public String runId() {
      return runId;
    }

    public String activeRunId() {
      return activeRunId;
    }
  }

  /** The server holds as many snapshots as it may (HTTP 409). Nothing was captured. */
  public static class SnapshotLimitReachedException extends SimulationException {
    public SnapshotLimitReachedException(int limit) {
      super(
          ApiErrorCode.SNAPSHOT_LIMIT_REACHED,
          "All %d places for snapshots are taken (finsim.simulation.max-snapshots). Retire one with DELETE /api/v1/simulations/snapshots/{snapshotId} first."
              .formatted(limit));
    }
  }

  /** The snapshot was retired on request (HTTP 410). */
  public static class SnapshotRetiredException extends SimulationException {
    public SnapshotRetiredException(String snapshotId, Instant retiredAt) {
      super(
          ApiErrorCode.SNAPSHOT_RETIRED,
          "Snapshot '%s' was retired at %s and can no longer be restored."
              .formatted(snapshotId, retiredAt));
    }
  }

  public static class SnapshotReconciliationRequiredException extends SimulationException {
    public SnapshotReconciliationRequiredException(String message) {
      super(ApiErrorCode.RECONCILIATION_REQUIRED, message);
    }
  }
}
