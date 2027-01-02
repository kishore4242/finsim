package io.github.mhnuk2007.finsim.simulation.web;

import io.github.mhnuk2007.finsim.simulation.SimulationDtos.CreateSnapshotRequest;
import io.github.mhnuk2007.finsim.simulation.SimulationDtos.SimulationSnapshotSummary;
import io.github.mhnuk2007.finsim.simulation.SimulationDtos.SimulationStatusResponse;
import io.github.mhnuk2007.finsim.simulation.SimulationDtos.SimulationTransitionResponse;
import io.github.mhnuk2007.finsim.simulation.SimulationLifecycleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/simulations")
@Tag(
    name = "Simulation Control",
    description = "Simulation snapshot capture, restore, reset, and lifecycle status (ADR 0005)")
public class SimulationController {

  private final SimulationLifecycleService lifecycleService;

  public SimulationController(SimulationLifecycleService lifecycleService) {
    this.lifecycleService = lifecycleService;
  }

  @PostMapping("/snapshots")
  @Operation(
      summary = "Capture a named simulation snapshot",
      description =
          "Captures virtual clock state (boot-scoped in memory), fault rules, per-rule PRNG state, and ledger balances under exclusive quiescence. Refused with 409 SNAPSHOT_LIMIT_REACHED while finsim.simulation.max-snapshots are held. Blocked with 403 SIMULATION_CONTROL_DISABLED when finsim.simulation.control-enabled=false.")
  public ResponseEntity<SimulationSnapshotSummary> captureSnapshot(
      @RequestBody(required = false) CreateSnapshotRequest request) {
    String name = request != null ? request.name() : null;
    String description = request != null ? request.description() : null;
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(lifecycleService.captureSnapshot(name, description));
  }

  @GetMapping("/snapshots")
  @Operation(
      summary = "List simulation snapshots",
      description =
          "Lists the snapshots that were not retired: every one this boot can restore, then those of earlier boots, each part newest first. Together they are at most finsim.simulation.max-snapshots, so the oldest of earlier boots can be missing.")
  public ResponseEntity<List<SimulationSnapshotSummary>> listSnapshots() {
    return ResponseEntity.ok(lifecycleService.listSnapshots());
  }

  @DeleteMapping("/snapshots/{snapshotId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @Operation(
      summary = "Retire a simulation snapshot",
      description =
          "Releases the clock image of a snapshot and its place under finsim.simulation.max-snapshots. Its record stays as history and it can never be restored again. Retiring it again changes nothing. Blocked with 403 SIMULATION_CONTROL_DISABLED when finsim.simulation.control-enabled=false.")
  public void retireSnapshot(
      @Parameter(description = "Snapshot identifier returned when capturing a snapshot")
          @PathVariable
          String snapshotId) {
    lifecycleService.retireSnapshot(snapshotId);
  }

  @PostMapping("/snapshots/{snapshotId}/restore")
  @Operation(
      summary = "Restore a saved simulation snapshot",
      description =
          "Restores a captured snapshot into a fresh simulationRunId after checksum and same-boot validation. Scheduled virtual-clock callbacks are boot-scoped; cross-boot snapshots return 422 SNAPSHOT_INCOMPATIBLE, and a retired one 410 SNAPSHOT_RETIRED. Blocked with 403 SIMULATION_CONTROL_DISABLED when finsim.simulation.control-enabled=false.")
  public ResponseEntity<SimulationTransitionResponse> restoreSnapshot(
      @Parameter(description = "Snapshot identifier returned when capturing a snapshot")
          @PathVariable
          String snapshotId) {
    return ResponseEntity.ok(lifecycleService.restoreSnapshot(snapshotId));
  }

  @PostMapping("/reset")
  @Operation(
      summary = "Reset simulation state to configured baseline",
      description =
          "Resets virtual clock, clears active fault rules, and opens baseline ledger balances in a fresh simulationRunId (recovering from FAILED_RESTORE if needed). Blocked with 403 SIMULATION_CONTROL_DISABLED when finsim.simulation.control-enabled=false.")
  public ResponseEntity<SimulationTransitionResponse> resetToBaseline() {
    return ResponseEntity.ok(lifecycleService.resetToBaseline());
  }

  @GetMapping("/status")
  @Operation(
      summary = "Inspect active simulation run and lifecycle state",
      description =
          "Returns activeRunId, lifecycleStatus (ACTIVE, RESTORE_PENDING, FAILED_RESTORE), bootId, virtualNow, inFlightOperations, draining flag, controlEnabled, and the number, limit and oldest time of the snapshots held.")
  public ResponseEntity<SimulationStatusResponse> getStatus() {
    return ResponseEntity.ok(lifecycleService.status());
  }
}
