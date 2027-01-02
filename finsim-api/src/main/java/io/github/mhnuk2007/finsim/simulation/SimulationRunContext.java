package io.github.mhnuk2007.finsim.simulation;

import io.github.mhnuk2007.finsim.core.LedgerInvariants;
import io.github.mhnuk2007.finsim.sim.SimulationCoordinator;
import io.github.mhnuk2007.finsim.sim.SimulationCoordinator.WorkPermit;
import io.github.mhnuk2007.finsim.simulation.SimulationExceptions.SimulationRunEndedException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Provides active simulation run ID resolution and shared {@link SimulationCoordinator.WorkPermit}
 * lifecycle gating for mutating simulation modules without exposing coordinator internals.
 */
@Component
public class SimulationRunContext {

  /** Optional request header: the only run in which the request may be executed. */
  public static final String EXPECTED_RUN_HEADER = "FinSim-Simulation-Run";

  private static final int MAX_RUN_ID_LENGTH = 64;

  private final SimulationCoordinator coordinator;
  private final ThreadLocal<Deque<String>> scopedRunIds = ThreadLocal.withInitial(ArrayDeque::new);

  public SimulationRunContext(SimulationCoordinator coordinator) {
    this.coordinator = Objects.requireNonNull(coordinator, "coordinator must not be null");
  }

  /**
   * Acquires a shared work permit on {@link SimulationCoordinator} and binds its {@code
   * simulationRunId} to the current thread until {@link WorkPermit#close()}.
   */
  public WorkPermit acquireWorkPermit() {
    WorkPermit delegate = coordinator.acquireWorkPermit();
    Deque<String> stack = scopedRunIds.get();
    stack.push(delegate.simulationRunId());
    return new WorkPermit() {
      private boolean closed;

      @Override
      public String simulationRunId() {
        return delegate.simulationRunId();
      }

      @Override
      public void close() {
        if (!closed) {
          closed = true;
          try {
            popRunId();
          } finally {
            delegate.close();
          }
        }
      }
    };
  }

  /**
   * As {@link #acquireWorkPermit()}, but only in {@code expectedRunId}. The run of the permit is
   * compared, not the status: no reset or restore can start another run while the permit is held.
   *
   * @param expectedRunId the run the caller names, or null for whichever run is active
   */
  public WorkPermit acquireWorkPermit(String expectedRunId) {
    if (expectedRunId == null) {
      return acquireWorkPermit();
    }
    if (expectedRunId.isBlank() || expectedRunId.length() > MAX_RUN_ID_LENGTH) {
      throw new IllegalArgumentException(
          "%s must have 1 to %d characters".formatted(EXPECTED_RUN_HEADER, MAX_RUN_ID_LENGTH));
    }
    String expected = expectedRunId.trim();
    WorkPermit permit = acquireWorkPermit();
    if (!expected.equals(permit.simulationRunId())) {
      permit.close();
      throw new SimulationRunEndedException(expected, permit.simulationRunId());
    }
    return permit;
  }

  /**
   * Executes an action with an explicit {@code simulationRunId} bound on the current thread (used
   * when resolving an existing in-flight or UNKNOWN transaction in its originating run).
   */
  public <T> T executeWithRunId(String runId, Supplier<T> action) {
    Objects.requireNonNull(action, "action must not be null");
    String effectiveRunId = runId != null && !runId.isBlank() ? runId : activeRunId();
    scopedRunIds.get().push(effectiveRunId);
    try {
      return action.get();
    } finally {
      popRunId();
    }
  }

  /** Returns the thread-scoped {@code simulationRunId} if inside a permit, else the active run. */
  public String activeRunId() {
    Deque<String> stack = scopedRunIds.get();
    if (!stack.isEmpty()) {
      return stack.peek();
    }
    return coordinator.status().activeRunId();
  }

  /** Whether the run bound to the current thread is not the active one any more. */
  public boolean inEndedRun() {
    return !activeRunId().equals(coordinator.status().activeRunId());
  }

  /** Null-safe lookup helper falling back to {@link LedgerInvariants#DEFAULT_SIMULATION_RUN_ID}. */
  public static String resolveRunId(SimulationRunContext context) {
    return context != null ? context.activeRunId() : LedgerInvariants.DEFAULT_SIMULATION_RUN_ID;
  }

  /** Null-safe permit helper for unit tests constructed without {@link SimulationRunContext}. */
  public static WorkPermit acquirePermitOrDefault(SimulationRunContext context) {
    return acquirePermitOrDefault(context, null);
  }

  /** As {@link #acquireWorkPermit(String)}; without a context no run is checked. */
  public static WorkPermit acquirePermitOrDefault(
      SimulationRunContext context, String expectedRunId) {
    if (context != null) {
      return context.acquireWorkPermit(expectedRunId);
    }
    return new WorkPermit() {
      @Override
      public String simulationRunId() {
        return LedgerInvariants.DEFAULT_SIMULATION_RUN_ID;
      }

      @Override
      public void close() {}
    };
  }

  /** Null-safe run-ID scoping helper for resolving existing historical/in-flight entities. */
  public static <T> T executeWithRunIdOrDefault(
      SimulationRunContext context, String runId, Supplier<T> action) {
    if (context != null) {
      return context.executeWithRunId(runId, action);
    }
    return action.get();
  }

  private void popRunId() {
    Deque<String> stack = scopedRunIds.get();
    if (!stack.isEmpty()) {
      stack.pop();
    }
    if (stack.isEmpty()) {
      scopedRunIds.remove();
    }
  }
}
