package io.github.mhnuk2007.finsim.transfer.internal;

import io.github.mhnuk2007.finsim.core.StageEntry;
import io.github.mhnuk2007.finsim.core.Transfer;
import io.github.mhnuk2007.finsim.simulation.SimulationRunContext;
import java.time.Instant;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Dedicated transactional helper bean for persisting transfer state and stage transitions.
 *
 * <p>Separating persistence onto this independent Spring bean ensures that invocations from {@link
 * TransferOrchestrator} pass through Spring's AOP transaction proxy, eliminating internal
 * self-invocation proxy bypass.
 */
@Component
public class TransferPersistenceHelper {

  private final TransferRepository transferRepository;
  private final TransferStageRepository stageRepository;
  private final SimulationRunContext runContext;
  private final AtmWithdrawalRepository withdrawalRepository;

  @Autowired
  public TransferPersistenceHelper(
      TransferRepository transferRepository,
      TransferStageRepository stageRepository,
      SimulationRunContext runContext,
      AtmWithdrawalRepository withdrawalRepository) {
    this.transferRepository = transferRepository;
    this.stageRepository = stageRepository;
    this.runContext = runContext;
    this.withdrawalRepository = withdrawalRepository;
  }

  public TransferPersistenceHelper(
      TransferRepository transferRepository, TransferStageRepository stageRepository) {
    this(transferRepository, stageRepository, null, null);
  }

  /** Whether the transfer being resolved belongs to a run that has ended. */
  boolean inEndedRun() {
    return runContext != null && runContext.inEndedRun();
  }

  /** Returns the store ID that the last payment with this institution was saved with, if any. */
  public String lastStoreId(String institutionId) {
    return transferRepository.findLastStoreId(institutionId).orElse(null);
  }

  // Publish the run/key and its operation together, before any participant calls.
  @Transactional
  public void persistWithdrawal(Transfer transfer, AtmWithdrawalEntity withdrawal) {
    saveTransfer(transfer);
    withdrawalRepository.save(withdrawal);
  }

  @Transactional
  public void persistTransfer(Transfer transfer) {
    saveTransfer(transfer);
  }

  /**
   * Saves the transfer together with {@code effects}: the journal entries, rows and events that may
   * exist only while this request still owns the transfer.
   *
   * <p>The save is written first. It locks the row and fails if another request took the transfer
   * over, so there is no time between that check and the effects.
   */
  @Transactional
  public void persistTransfer(Transfer transfer, Runnable effects) {
    persistTransfer(transfer);
    transferRepository.flush();
    effects.run();
  }

  /**
   * Fails if another request took the transfer over. Otherwise whoever has read the transfer before
   * can no longer claim or save it. {@link OwnedCalls} runs it before each call.
   */
  @Transactional
  public void renewOwnership(Transfer transfer, Instant now) {
    if (transferRepository.renewOwnership(transfer.getId(), transfer.getVersion(), now) == 0) {
      throw new ObjectOptimisticLockingFailureException(TransferEntity.class, transfer.getId());
    }
    transfer.incrementVersion();
  }

  private void saveTransfer(Transfer transfer) {
    Optional<TransferEntity> existingOpt = transferRepository.findById(transfer.getId());
    TransferEntity entity;
    boolean shouldIncrementVersion = false;
    if (existingOpt.isPresent()) {
      TransferEntity existing = existingOpt.get();
      if (existing.getVersion() != null && !existing.getVersion().equals(transfer.getVersion())) {
        throw new ObjectOptimisticLockingFailureException(TransferEntity.class, transfer.getId());
      }
      boolean changed = existing.updateFrom(transfer);
      shouldIncrementVersion = existing.getVersion() != null && changed;
      entity = existing;
    } else {
      entity = TransferEntity.from(SimulationRunContext.resolveRunId(runContext), transfer);
    }
    transfer.recordSimulationRunId(entity.getSimulationRunId());

    if (transfer.settlesAuthorizationHold()) {
      // Flush each piece of capture evidence before the authorization owner checks its version.
      transferRepository.saveAndFlush(entity);
    } else {
      transferRepository.save(entity);
    }
    if (shouldIncrementVersion) {
      transfer.incrementVersion();
    }

    // Save any newly appended stages. A count is enough: stages are only appended, and each append
    // changes the transfer, so the version keeps a second writer from appending after the same one.
    long existingCount = stageRepository.countByTransferId(transfer.getId());
    if (transfer.getStageHistory().size() > existingCount) {
      for (int i = (int) existingCount; i < transfer.getStageHistory().size(); i++) {
        StageEntry entry = transfer.getStageHistory().get(i);
        TransferStageEntity stageEntity =
            TransferStageEntity.of(
                transfer.getId(),
                entry.stage(),
                entry.outcome().name(),
                entry.details(),
                entry.at());
        stageRepository.save(stageEntity);
      }
    }
  }
}
