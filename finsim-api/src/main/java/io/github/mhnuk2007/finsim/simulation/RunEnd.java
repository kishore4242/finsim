package io.github.mhnuk2007.finsim.simulation;

/** What ended a simulation run that is not active any more. */
public enum RunEnd {
  /** Somebody asked for a reset: the payments of the run are closed history. */
  RESET,
  /** Somebody restored a snapshot: the payments of the run are closed history. */
  SNAPSHOT_RESTORE,
  /** The API replaced the run by itself when it started, or does not know it. */
  RECOVERY
}
