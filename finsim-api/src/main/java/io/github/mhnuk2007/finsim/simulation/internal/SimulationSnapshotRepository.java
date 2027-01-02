package io.github.mhnuk2007.finsim.simulation.internal;

import io.github.mhnuk2007.finsim.simulation.SimulationDtos.SimulationSnapshotSummary;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

@Repository
public interface SimulationSnapshotRepository
    extends JpaRepository<SimulationSnapshotEntity, String> {

  /**
   * The given snapshots, newest first, equal times by their IDs. The payload, which can be large,
   * is not read.
   */
  @Query(
      """
      SELECT new io.github.mhnuk2007.finsim.simulation.SimulationDtos$SimulationSnapshotSummary(
          s.snapshotId, s.name, s.description, s.sourceRunId, s.bootId, s.virtualTimestamp,
          s.createdAt, s.checksumSha256, true)
        FROM SimulationSnapshotEntity s
       WHERE s.snapshotId IN :snapshotIds AND s.retiredAt IS NULL
       ORDER BY s.createdAt DESC, s.snapshotId DESC
      """)
  List<SimulationSnapshotSummary> findRestorable(Collection<String> snapshotIds);

  /**
   * Snapshots other than the held ones, newest first. Their clock images ended with their boots.
   */
  @Query(
      """
      SELECT new io.github.mhnuk2007.finsim.simulation.SimulationDtos$SimulationSnapshotSummary(
          s.snapshotId, s.name, s.description, s.sourceRunId, s.bootId, s.virtualTimestamp,
          s.createdAt, s.checksumSha256, false)
        FROM SimulationSnapshotEntity s
       WHERE s.snapshotId NOT IN :heldIds AND s.retiredAt IS NULL
       ORDER BY s.createdAt DESC, s.snapshotId DESC
      """)
  List<SimulationSnapshotSummary> findNotRestorable(Collection<String> heldIds, Limit limit);

  /** Keeps the time of an earlier retirement. Returns 0 if there is no such snapshot. */
  @Modifying
  @Query(
      value =
          """
          UPDATE simulation_snapshots SET retired_at = COALESCE(retired_at, :now)
           WHERE snapshot_id = :snapshotId
          """,
      nativeQuery = true)
  int retire(String snapshotId, Instant now);
}
