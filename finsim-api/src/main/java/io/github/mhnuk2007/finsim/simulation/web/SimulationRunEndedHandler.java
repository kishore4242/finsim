package io.github.mhnuk2007.finsim.simulation.web;

import io.github.mhnuk2007.finsim.simulation.RunEnd;
import io.github.mhnuk2007.finsim.simulation.SimulationExceptions.SimulationRunEndedException;
import io.github.mhnuk2007.finsim.simulation.SimulationLifecycleService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Answers a request that names an ended run, on the routes of every module. */
@RestControllerAdvice
public class SimulationRunEndedHandler {

  record RunEndedResponse(String code, String message, RunEnd runEndedBy, String activeRunId) {}

  private final SimulationLifecycleService lifecycleService;

  public SimulationRunEndedHandler(SimulationLifecycleService lifecycleService) {
    this.lifecycleService = lifecycleService;
  }

  @ExceptionHandler(SimulationRunEndedException.class)
  public ResponseEntity<RunEndedResponse> handleRunEnded(SimulationRunEndedException ex) {
    RunEnd end = lifecycleService.endOf(ex.runId());
    String advice =
        end == RunEnd.RECOVERY
            ? "No reset or snapshot restore ended it, so the original request may have moved money."
                + " Verify its outcome before you send a new one."
            : "A reset or snapshot restore closed it. A new request can be made in the active run.";
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .body(
            new RunEndedResponse(
                ex.code(),
                ex.getMessage() + " This request changed and sent nothing. " + advice,
                end,
                ex.activeRunId()));
  }
}
