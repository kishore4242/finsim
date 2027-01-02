package io.github.mhnuk2007.finsim.transfer.internal;

import io.github.mhnuk2007.finsim.core.AccountRef;
import io.github.mhnuk2007.finsim.core.AtmDispenseStatus;
import io.github.mhnuk2007.finsim.core.DispenseConservation;
import io.github.mhnuk2007.finsim.core.Emitter;
import io.github.mhnuk2007.finsim.core.JournalEntryType;
import io.github.mhnuk2007.finsim.core.Money;
import io.github.mhnuk2007.finsim.core.PendingAction;
import io.github.mhnuk2007.finsim.core.PostingDirection;
import io.github.mhnuk2007.finsim.core.ReasonCode;
import io.github.mhnuk2007.finsim.core.StageOutcome;
import io.github.mhnuk2007.finsim.core.Transfer;
import io.github.mhnuk2007.finsim.core.TransferState;
import io.github.mhnuk2007.finsim.faults.FaultService;
import io.github.mhnuk2007.finsim.faults.FaultService.TrackedUses;
import io.github.mhnuk2007.finsim.ledger.LedgerDtos.PostJournalCommand;
import io.github.mhnuk2007.finsim.ledger.LedgerDtos.PostingLine;
import io.github.mhnuk2007.finsim.ledger.LedgerExceptions.InsufficientAvailableBalanceException;
import io.github.mhnuk2007.finsim.ledger.LedgerService;
import io.github.mhnuk2007.finsim.registry.Capability;
import io.github.mhnuk2007.finsim.registry.Institution;
import io.github.mhnuk2007.finsim.registry.InstitutionType;
import io.github.mhnuk2007.finsim.registry.Network;
import io.github.mhnuk2007.finsim.registry.Registry;
import io.github.mhnuk2007.finsim.registry.RegistryException;
import io.github.mhnuk2007.finsim.registry.RegistryExceptions;
import io.github.mhnuk2007.finsim.sim.FaultBehavior;
import io.github.mhnuk2007.finsim.sim.FaultDecision;
import io.github.mhnuk2007.finsim.sim.FaultType;
import io.github.mhnuk2007.finsim.simulation.SimulationRunContext;
import io.github.mhnuk2007.finsim.transfer.AtmWithdrawalDtos.AtmWithdrawalRequest;
import io.github.mhnuk2007.finsim.transfer.TransferExceptions.ConflictingDispenseOutcomeException;
import io.github.mhnuk2007.finsim.transfer.TransferExceptions.InvalidTransferRequestException;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmCallOutcome;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmDispenseRequestPayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmDispenseResponsePayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.LegRequestPayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.LegResponsePayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.MoneyPayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.PaymentCallOutcome;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Orchestrates ATM withdrawals and ADR 0002 physical-before-financial reconciliation across the
 * issuing bank, ATM terminal, and compensating credit adjustments.
 */
@Component
public class AtmWithdrawalOrchestrator {

  private static final Logger log = LoggerFactory.getLogger(AtmWithdrawalOrchestrator.class);
  private static final String ATM_TERMINAL_ACCOUNT = "TERMINAL";
  private static final String COMPENSATION_REJECTED = "COMPENSATING_CREDIT_REJECTED";
  private static final String COMPENSATION_NOT_SENT = "COMPENSATING_CREDIT_NOT_SENT";

  private final Registry registry;
  private final ParticipantClient participantClient;
  private final ParticipantStores stores;
  private final TransferPersistenceHelper persistenceHelper;
  private final OwnedCalls ownedCalls;
  private final AtmWithdrawalRepository withdrawalRepository;
  private final TransferTraceRecorder traceRecorder;
  private final FaultService faultService;
  private final LedgerService ledgerService;
  private final Clock clock;
  private final SimulationRunContext runContext;

  @Autowired
  public AtmWithdrawalOrchestrator(
      Registry registry,
      ParticipantClient participantClient,
      TransferPersistenceHelper persistenceHelper,
      OwnedCalls ownedCalls,
      AtmWithdrawalRepository withdrawalRepository,
      TransferTraceRecorder traceRecorder,
      FaultService faultService,
      LedgerService ledgerService,
      Clock clock,
      SimulationRunContext runContext) {
    this.registry = registry;
    this.participantClient = participantClient;
    this.stores = new ParticipantStores(participantClient, persistenceHelper);
    this.persistenceHelper = persistenceHelper;
    this.ownedCalls = ownedCalls;
    this.withdrawalRepository = withdrawalRepository;
    this.traceRecorder = traceRecorder;
    this.faultService = faultService;
    this.ledgerService = ledgerService;
    this.clock = clock;
    this.runContext = runContext;
  }

  public AtmWithdrawalOrchestrator(
      Registry registry,
      ParticipantClient participantClient,
      TransferPersistenceHelper persistenceHelper,
      AtmWithdrawalRepository withdrawalRepository,
      TransferTraceRecorder traceRecorder,
      FaultService faultService,
      LedgerService ledgerService,
      Clock clock) {
    this(
        registry,
        participantClient,
        persistenceHelper,
        new OwnedCalls(persistenceHelper, clock),
        withdrawalRepository,
        traceRecorder,
        faultService,
        ledgerService,
        clock,
        null);
  }

  public AtmWithdrawalOrchestrator(
      Registry registry,
      ParticipantClient participantClient,
      TransferPersistenceHelper persistenceHelper,
      AtmWithdrawalRepository withdrawalRepository,
      TransferTraceRecorder traceRecorder,
      FaultService faultService,
      Clock clock) {
    this(
        registry,
        participantClient,
        persistenceHelper,
        withdrawalRepository,
        traceRecorder,
        faultService,
        null,
        clock);
  }

  public Transfer orchestrate(
      String transactionId, String networkId, String idempotencyKey, AtmWithdrawalRequest request) {
    try (TrackedUses ignored = trackFaultUses()) {
      return orchestrateTracked(transactionId, networkId, idempotencyKey, request);
    }
  }

  private Transfer orchestrateTracked(
      String transactionId, String networkId, String idempotencyKey, AtmWithdrawalRequest request) {
    AccountRef from =
        new AccountRef(request.from().institutionId(), request.from().accountReference());
    AccountRef atmAccount = new AccountRef(request.terminalId(), ATM_TERMINAL_ACCOUNT);
    Money money = Money.of(request.money().amount(), request.money().currency());

    Institution fromInst;
    Institution atmInst;
    try {
      fromInst =
          registry.requireRoutable(networkId, from.institutionId(), Capability.ACCOUNT_DEBIT);
      registry.requireRoutable(networkId, from.institutionId(), Capability.ACCOUNT_CREDIT);
      atmInst = registry.requireRoutable(networkId, request.terminalId(), Capability.CASH_DISPENSE);
      registry.requireRoutable(networkId, request.terminalId(), Capability.STATUS_QUERY);
      if (atmInst.type() != InstitutionType.ATM) {
        return createAndReject(
            transactionId,
            networkId,
            idempotencyKey,
            from,
            atmAccount,
            money,
            request.reference(),
            ReasonCode.ROUTING_ERROR.code(),
            Emitter.FINSIM,
            "Target institution '%s' must be of type ATM (found %s)."
                .formatted(atmInst.id(), atmInst.type()));
      }
      Network net = registry.network(networkId);
      if (!net.currencies().contains(money.currency())) {
        return createAndReject(
            transactionId,
            networkId,
            idempotencyKey,
            from,
            atmAccount,
            money,
            request.reference(),
            ReasonCode.ROUTING_ERROR.code(),
            Emitter.FINSIM,
            "Currency " + money.currency() + " not supported on network " + networkId);
      }
    } catch (RegistryExceptions.NetworkNotFound ex) {
      throw ex;
    } catch (RegistryExceptions.CapabilityNotSupported ex) {
      return createAndReject(
          transactionId,
          networkId,
          idempotencyKey,
          from,
          atmAccount,
          money,
          request.reference(),
          ReasonCode.CAPABILITY_NOT_SUPPORTED.code(),
          Emitter.FINSIM,
          ex.getMessage());
    } catch (RegistryException ex) {
      return createAndReject(
          transactionId,
          networkId,
          idempotencyKey,
          from,
          atmAccount,
          money,
          request.reference(),
          ReasonCode.ROUTING_ERROR.code(),
          Emitter.FINSIM,
          ex.getMessage());
    }

    // Ask for the stores before the withdrawal exists, so that its age does not include the answer.
    String bankStoreId = stores.storeId(fromInst);
    String atmStoreId = stores.storeId(atmInst);

    Instant now = clock.instant();
    Transfer transfer =
        Transfer.create(
            transactionId,
            networkId,
            idempotencyKey,
            from,
            atmAccount,
            money,
            request.reference(),
            now);
    transfer.accept("accepted", clock.instant());
    transfer.startProcessing("WITHDRAWAL_REQUESTED", clock.instant());
    transfer.recordStoreIds(bankStoreId, atmStoreId);

    AtmWithdrawalEntity withdrawal =
        AtmWithdrawalEntity.initiate(
            SimulationRunContext.resolveRunId(runContext),
            transactionId,
            atmInst.id(),
            money.amount(),
            money.currency(),
            now);

    // Save it together with the check against active holds, before the external debit.
    if (ledgerService != null) {
      try {
        ledgerService.admitDebit(
            SimulationRunContext.resolveRunId(runContext),
            from,
            money,
            () -> persistenceHelper.persistWithdrawal(transfer, withdrawal));
      } catch (InsufficientAvailableBalanceException ex) {
        return createAndReject(
            transactionId,
            networkId,
            idempotencyKey,
            from,
            atmAccount,
            money,
            request.reference(),
            ReasonCode.AM04.code(),
            Emitter.FINSIM,
            ex.getMessage());
      }
    } else {
      persistenceHelper.persistWithdrawal(transfer, withdrawal);
    }

    if (traceRecorder != null) {
      traceRecorder.recordTogether(
          () -> {
            traceRecorder.recordStage(transactionId, "WITHDRAWAL_REQUESTED", now);
            traceRecorder.recordStateChange(
                transactionId, "created", null, TransferState.CREATED, now);
            traceRecorder.recordStateChange(
                transactionId,
                "accepted",
                TransferState.CREATED,
                TransferState.ACCEPTED,
                clock.instant());
            traceRecorder.recordStateChange(
                transactionId,
                "WITHDRAWAL_REQUESTED",
                TransferState.ACCEPTED,
                TransferState.IN_PROGRESS,
                clock.instant());
          });
    }

    // Step 1: Debit issuing bank account
    String debitKey = transactionId + "-debit";
    LegRequestPayload debitPayload =
        new LegRequestPayload(
            transactionId,
            "DEBIT",
            from.accountReference(),
            MoneyPayload.of(money.amount(), money.currency()),
            request.reference(),
            null,
            "SYNTHETIC");

    PaymentCallOutcome debitOutcome =
        sendPaymentLeg(
            transfer, "debit_source", fromInst.id(), fromInst.baseUrl(), debitKey, debitPayload);

    switch (debitOutcome.status()) {
      case REJECTED -> {
        withdrawal.updateHardwareState("NOT_ATTEMPTED", debitOutcome.reasonCode(), clock.instant());
        transfer.reject(
            "debit_source",
            debitOutcome.reasonCode(),
            Emitter.SOURCE,
            debitOutcome.errorMessage(),
            clock.instant());
        persistTransfer(
            transfer,
            () -> {
              withdrawalRepository.save(withdrawal);
              recordStateChange(
                  transactionId, "debit_source", TransferState.IN_PROGRESS, TransferState.REJECTED);
            });
        return transfer;
      }
      case TIMED_OUT -> {
        withdrawal.updateHardwareState("UNKNOWN", null, clock.instant());
        transfer.markUnknown(
            "debit_source",
            PendingAction.NONE,
            debitOutcome.needsReview(),
            debitOutcome.errorMessage(),
            clock.instant());
        persistTransfer(
            transfer,
            () -> {
              withdrawalRepository.save(withdrawal);
              recordStateChange(
                  transactionId, "debit_source", TransferState.IN_PROGRESS, TransferState.UNKNOWN);
            });
        return transfer;
      }
      case COMPLETED -> {
        transfer.recordStage(
            "DEBIT_COMMITTED",
            StageOutcome.PASSED,
            "Committed DEBIT at " + fromInst.id(),
            clock.instant());
        persistTransfer(
            transfer,
            () -> {
              recordAtmLedgerLeg(
                  transfer,
                  "debit",
                  JournalEntryType.STANDARD,
                  from,
                  LedgerService.ATM_CLEARING,
                  money.amount(),
                  "ATM withdrawal debit committed at " + fromInst.id());
              recordStage(transactionId, "DEBIT_COMMITTED");
            });
      }
    }

    // Step 2: Command ATM physical dispense
    if (traceRecorder != null) {
      traceRecorder.recordStage(transactionId, "atm_dispense", clock.instant());
    }
    String dispenseKey = transactionId + "-dispense";
    AtmDispenseRequestPayload dispensePayload =
        new AtmDispenseRequestPayload(
            transactionId,
            atmInst.id(),
            MoneyPayload.of(money.amount(), money.currency()),
            request.reference(),
            "SYNTHETIC");

    AtmCallOutcome atmOutcome =
        sendAtmDispense(
            transfer,
            "atm_dispense",
            atmInst.id(),
            atmInst.baseUrl(),
            dispenseKey,
            dispensePayload);

    return applyAtmDispenseOutcome(transfer, withdrawal, fromInst, atmOutcome);
  }

  public Transfer resolve(Transfer transfer, AtmWithdrawalEntity withdrawal) {
    try (TrackedUses ignored = trackFaultUses()) {
      return resolveTracked(transfer, withdrawal);
    }
  }

  private Transfer resolveTracked(Transfer transfer, AtmWithdrawalEntity withdrawal) {
    if (transfer.getState() != TransferState.UNKNOWN) {
      return transfer;
    }

    Institution fromInst;
    Institution atmInst;
    try {
      fromInst = registry.institution(transfer.getFrom().institutionId());
      atmInst = registry.institution(withdrawal.getTerminalId());
    } catch (Exception ex) {
      transfer.recordStage(
          "resolve",
          StageOutcome.UNKNOWN,
          "Failed to resolve institutions from registry: " + ex.getMessage(),
          clock.instant());
      persistTransfer(transfer);
      return transfer;
    }

    if (transfer.getPendingAction() == PendingAction.COMPENSATE_UNFULFILLED) {
      return resolvePendingCompensation(transfer, withdrawal, fromInst);
    }

    if (transfer.getPendingAction() == PendingAction.QUERY_DISPENSE) {
      return resolvePendingDispense(transfer, withdrawal, fromInst, atmInst);
    }

    // PendingAction.NONE -> debit timed out. Query issuing bank first.
    if (traceRecorder != null) {
      traceRecorder.recordStage(transfer.getId(), "query_debit", clock.instant());
    }
    Optional<LegResponsePayload> debitOpt =
        queryPaymentLegSafe(transfer, "query_debit", fromInst, transfer.getId(), "DEBIT");
    if (debitOpt == null) {
      return transfer;
    }
    if (debitOpt.isEmpty() || "REJECTED".equalsIgnoreCase(debitOpt.get().status())) {
      String reason =
          debitOpt.isPresent() && debitOpt.get().reasonCode() != null
              ? debitOpt.get().reasonCode()
              : ReasonCode.FINSIM_TIMEOUT.code();
      Emitter emitter = debitOpt.isPresent() ? Emitter.SOURCE : Emitter.FINSIM;
      withdrawal.recordOutcome(
          "NOT_DISPENSED",
          BigDecimal.ZERO,
          withdrawal.getRequestedAmount(),
          reason,
          clock.instant());
      transfer.reject(
          "resolve", reason, emitter, "Source confirmed debit not applied", clock.instant());
      persistTransfer(
          transfer,
          () -> {
            withdrawalRepository.save(withdrawal);
            recordStateChange(
                transfer.getId(), "resolve", TransferState.UNKNOWN, TransferState.REJECTED);
          });
      return transfer;
    }
    if ("COMPLETED".equalsIgnoreCase(debitOpt.get().status())) {
      // Debit actually completed at issuing bank -> query ATM status without ever resending
      // dispense!
      transfer.updateResolutionStatus(PendingAction.QUERY_DISPENSE, false, clock.instant());
      persistTransfer(
          transfer,
          () -> {
            recordAtmLedgerLeg(
                transfer,
                "debit",
                JournalEntryType.STANDARD,
                transfer.getFrom(),
                LedgerService.ATM_CLEARING,
                transfer.getMoney().amount(),
                "ATM withdrawal debit confirmed at " + fromInst.id());
            recordStage(transfer.getId(), "DEBIT_COMMITTED");
          });
      return resolvePendingDispense(transfer, withdrawal, fromInst, atmInst);
    }
    transfer.recordStage(
        "query_debit",
        StageOutcome.UNKNOWN,
        "Issuing bank reported non-terminal debit status: " + debitOpt.get().status(),
        clock.instant());
    persistTransfer(transfer);
    return transfer;
  }

  private Transfer resolvePendingDispense(
      Transfer transfer,
      AtmWithdrawalEntity withdrawal,
      Institution fromInst,
      Institution atmInst) {
    if (traceRecorder != null) {
      traceRecorder.recordStage(transfer.getId(), "query_dispense", clock.instant());
    }
    Optional<AtmDispenseResponsePayload> atmStatusOpt;
    try {
      atmStatusOpt = queryAtmStatusWithFault(transfer, atmInst);
    } catch (Exception ex) {
      ParticipantStores.flagReplacedStore(transfer, ex, clock.instant());
      transfer.recordStage(
          "query_dispense",
          StageOutcome.UNKNOWN,
          "ATM status query timed out or failed: " + ex.getMessage(),
          clock.instant());
      persistTransfer(transfer);
      return transfer;
    }

    // ADR 0002 safety rule: a 404 from the store of before the debit proves that the dispense never
    // arrived -> never re-send dispense; compensate full amount!
    if (atmStatusOpt.isEmpty()) {
      BigDecimal requested = withdrawal.getRequestedAmount();
      withdrawal.recordOutcome(
          AtmDispenseStatus.NOT_DISPENSED.name(),
          BigDecimal.ZERO,
          requested,
          ReasonCode.FINSIM_TIMEOUT.code(),
          clock.instant());
      transfer.recordStage(
          "DISPENSE_STATUS_CONFIRMED",
          StageOutcome.FAILED,
          "ATM returned 404 LEG_NOT_FOUND; zero dispensed, issuing full compensation",
          clock.instant());
      persistBeforeCompensation(
          transfer,
          () -> {
            withdrawalRepository.save(withdrawal);
            recordStage(transfer.getId(), "DISPENSE_STATUS_CONFIRMED");
          });
      return resolvePendingCompensation(transfer, withdrawal, fromInst);
    }

    AtmDispenseResponsePayload payload = atmStatusOpt.get();
    DispenseConservation validated;
    try {
      if (!transfer.getId().equals(payload.transactionId())) {
        throw new IllegalArgumentException(
            "ATM dispense status transactionId '%s' does not match withdrawal '%s'"
                .formatted(payload.transactionId(), transfer.getId()));
      }
      if (!withdrawal.getTerminalId().equals(payload.terminalId())) {
        throw new IllegalArgumentException(
            "ATM dispense status terminalId '%s' does not match withdrawal terminal '%s'"
                .formatted(payload.terminalId(), withdrawal.getTerminalId()));
      }
      if (!"SYNTHETIC".equals(payload.provenance())) {
        throw new IllegalArgumentException("ATM dispense status requires SYNTHETIC provenance");
      }
      AtmDispenseStatus parsedStatus =
          AtmDispenseStatus.valueOf(payload.status().trim().toUpperCase());
      validated =
          DispenseConservation.parse(
              payload.requestedAmount(),
              payload.dispensedAmount(),
              payload.unfulfilledAmount(),
              payload.currency(),
              parsedStatus);
      if (validated.requestedAmount().compareTo(withdrawal.getRequestedAmount()) != 0
          || !validated.currency().equals(withdrawal.getCurrency())) {
        throw new IllegalArgumentException(
            "ATM dispense status requested amount/currency disagrees with original withdrawal");
      }
    } catch (Exception ex) {
      withdrawal.markConflictingOutcome(ReasonCode.ATM_CONFLICTING_OUTCOME.code(), clock.instant());
      transfer.updateResolutionStatus(PendingAction.QUERY_DISPENSE, true, clock.instant());
      transfer.recordStage(
          "query_dispense",
          StageOutcome.UNKNOWN,
          "[reasonCode=ATM_CONFLICTING_OUTCOME] Invalid ATM dispense payload: " + ex.getMessage(),
          clock.instant());
      persistTransfer(transfer, () -> withdrawalRepository.save(withdrawal));
      return transfer;
    }

    if (!validated.status().isAuthoritative()) {
      withdrawal.updateHardwareState(
          AtmDispenseStatus.DIAGNOSTICS_PENDING.name(), payload.reasonCode(), clock.instant());
      transfer.updateResolutionStatus(PendingAction.QUERY_DISPENSE, false, clock.instant());
      transfer.recordStage(
          "query_dispense",
          StageOutcome.UNKNOWN,
          "ATM reported DIAGNOSTICS_PENDING; awaiting physical settlement",
          clock.instant());
      persistTransfer(transfer, () -> withdrawalRepository.save(withdrawal));
      return transfer;
    }

    // Conflicting outcome protection: if an authoritative outcome was already captured and differs,
    // halt!
    if (withdrawal.hasAuthoritativeOutcome() && isConflictingOutcome(withdrawal, validated)) {
      withdrawal.markConflictingOutcome(ReasonCode.ATM_CONFLICTING_OUTCOME.code(), clock.instant());
      transfer.updateResolutionStatus(PendingAction.QUERY_DISPENSE, true, clock.instant());
      transfer.recordStage(
          "query_dispense",
          StageOutcome.UNKNOWN,
          "[reasonCode=ATM_CONFLICTING_OUTCOME] Conflicting physical outcome reported by ATM "
              + atmInst.id(),
          clock.instant());
      persistTransfer(transfer, () -> withdrawalRepository.save(withdrawal));
      return transfer;
    }

    return handleConfirmedOutcome(transfer, withdrawal, fromInst, validated, payload.reasonCode());
  }

  /**
   * Processes an asynchronous/callback physical confirmation notice. Identical repeats are
   * idempotent no-ops; contradictory outcomes flag {@code conflictingEventDetected = true} and
   * reject with {@code ATM_CONFLICTING_OUTCOME} without triggering duplicate compensation.
   */
  public AtmWithdrawalEntity confirmDispense(
      Transfer transfer, AtmWithdrawalEntity withdrawal, AtmDispenseResponsePayload notice) {
    try (TrackedUses ignored = trackFaultUses()) {
      return confirmDispenseTracked(transfer, withdrawal, notice);
    }
  }

  private AtmWithdrawalEntity confirmDispenseTracked(
      Transfer transfer, AtmWithdrawalEntity withdrawal, AtmDispenseResponsePayload notice) {
    if (notice == null || notice.status() == null || notice.status().isBlank()) {
      throw new InvalidTransferRequestException("Dispense confirmation status is required.");
    }
    if (notice.terminalId() != null
        && !notice.terminalId().isBlank()
        && !notice.terminalId().equals(withdrawal.getTerminalId())) {
      withdrawal.markConflictingOutcome(ReasonCode.ATM_CONFLICTING_OUTCOME.code(), clock.instant());
      withdrawalRepository.save(withdrawal);
      throw new ConflictingDispenseOutcomeException(
          "Confirmation terminalId '%s' does not match withdrawal terminal '%s'."
              .formatted(notice.terminalId(), withdrawal.getTerminalId()));
    }
    if (notice.transactionId() != null
        && !notice.transactionId().isBlank()
        && !notice.transactionId().equals(transfer.getId())) {
      throw new InvalidTransferRequestException(
          "Confirmation transactionId '%s' does not match path transactionId '%s'."
              .formatted(notice.transactionId(), transfer.getId()));
    }

    AtmDispenseStatus parsedStatus;
    try {
      parsedStatus = AtmDispenseStatus.valueOf(notice.status().trim().toUpperCase());
    } catch (IllegalArgumentException ex) {
      throw new InvalidTransferRequestException(
          "Unsupported ATM dispense status in confirmation: " + notice.status());
    }
    DispenseConservation validated;
    try {
      validated =
          DispenseConservation.parse(
              notice.requestedAmount(),
              notice.dispensedAmount(),
              notice.unfulfilledAmount(),
              notice.currency(),
              parsedStatus);
    } catch (IllegalArgumentException ex) {
      throw new InvalidTransferRequestException(ex.getMessage());
    }

    if (validated.requestedAmount().compareTo(withdrawal.getRequestedAmount()) != 0
        || !validated.currency().equals(withdrawal.getCurrency())) {
      withdrawal.markConflictingOutcome(ReasonCode.ATM_CONFLICTING_OUTCOME.code(), clock.instant());
      withdrawalRepository.save(withdrawal);
      throw new ConflictingDispenseOutcomeException(
          "Confirmation requested amount/currency disagrees with original withdrawal.");
    }

    if (!validated.status().isAuthoritative()) {
      if (withdrawal.hasAuthoritativeOutcome()) {
        withdrawal.markConflictingOutcome(
            ReasonCode.ATM_CONFLICTING_OUTCOME.code(), clock.instant());
        withdrawalRepository.save(withdrawal);
        throw new ConflictingDispenseOutcomeException(
            "Received DIAGNOSTICS_PENDING after authoritative outcome was already recorded.");
      }
      return withdrawal;
    }

    if (withdrawal.hasAuthoritativeOutcome()) {
      if (isConflictingOutcome(withdrawal, validated)) {
        withdrawal.markConflictingOutcome(
            ReasonCode.ATM_CONFLICTING_OUTCOME.code(), clock.instant());
        if (transfer.getState() == TransferState.UNKNOWN) {
          transfer.updateResolutionStatus(transfer.getPendingAction(), true, clock.instant());
        }
        transfer.recordStage(
            "DISPENSE_OUTCOME_CONFLICT",
            StageOutcome.FAILED,
            "[reasonCode=ATM_CONFLICTING_OUTCOME] Rejected conflicting confirmation (%s dispensed=%s)"
                .formatted(validated.status().name(), validated.dispensedAmount().toPlainString()),
            clock.instant());
        persistTransfer(
            transfer,
            () -> {
              withdrawalRepository.save(withdrawal);
              recordStage(transfer.getId(), "DISPENSE_OUTCOME_CONFLICT");
            });
        throw new ConflictingDispenseOutcomeException(
            "Conflicting physical dispense outcome reported for withdrawal "
                + transfer.getId()
                + "; manual review required.");
      }
      // Identical duplicate DISPENSE_STATUS_CONFIRMED notice -> idempotent no-op
      return withdrawal;
    }

    if (transfer.getState() != TransferState.UNKNOWN) {
      return withdrawal;
    }
    if (transfer.getPendingAction() != PendingAction.QUERY_DISPENSE) {
      // Out-of-order notice before debit confirmation and an outstanding dispense request:
      // keep diagnostic trace without compensating, moving cash, or terminating the withdrawal.
      if (traceRecorder != null) {
        traceRecorder.recordStage(
            transfer.getId(), "DISPENSE_CONFIRMATION_OUT_OF_ORDER", clock.instant());
      }
      transfer.recordStage(
          "DISPENSE_CONFIRMATION_OUT_OF_ORDER",
          StageOutcome.UNKNOWN,
          "Ignored out-of-order confirmation (%s dispensed=%s) while pendingAction=%s (debit/dispense not yet confirmed)"
              .formatted(
                  validated.status().name(),
                  validated.dispensedAmount().toPlainString(),
                  transfer.getPendingAction().name()),
          clock.instant());
      persistTransfer(transfer);
      return withdrawal;
    }
    Institution fromInst = registry.institution(transfer.getFrom().institutionId());
    handleConfirmedOutcome(transfer, withdrawal, fromInst, validated, notice.reasonCode());
    return withdrawalRepository.findById(transfer.getId()).orElse(withdrawal);
  }

  private Transfer applyAtmDispenseOutcome(
      Transfer transfer,
      AtmWithdrawalEntity withdrawal,
      Institution fromInst,
      AtmCallOutcome outcome) {
    return switch (outcome.status()) {
      case TIMED_OUT -> {
        withdrawal.updateHardwareState("UNKNOWN", null, clock.instant());
        transfer.markUnknown(
            "atm_dispense",
            PendingAction.QUERY_DISPENSE,
            outcome.needsReview(),
            outcome.errorMessage(),
            clock.instant());
        persistUnknownDispense(transfer, withdrawal);
        yield transfer;
      }
      case DIAGNOSTICS_PENDING -> {
        String reason =
            outcome.response() != null ? outcome.response().reasonCode() : outcome.reasonCode();
        withdrawal.updateHardwareState(
            AtmDispenseStatus.DIAGNOSTICS_PENDING.name(), reason, clock.instant());
        transfer.markUnknown(
            "atm_dispense",
            PendingAction.QUERY_DISPENSE,
            false,
            "ATM returned DIAGNOSTICS_PENDING; awaiting STATUS_QUERY confirmation",
            clock.instant());
        persistUnknownDispense(transfer, withdrawal);
        yield transfer;
      }
      case INVALID_PAYLOAD -> {
        withdrawal.markConflictingOutcome(
            ReasonCode.ATM_CONFLICTING_OUTCOME.code(), clock.instant());
        transfer.markUnknown(
            "atm_dispense",
            PendingAction.QUERY_DISPENSE,
            true,
            "[reasonCode=ATM_CONFLICTING_OUTCOME] " + outcome.errorMessage(),
            clock.instant());
        persistUnknownDispense(transfer, withdrawal);
        yield transfer;
      }
      case REJECTED -> {
        // Explicit 4xx hardware/cassette rejection before dispense -> full compensation
        String reason =
            outcome.reasonCode() != null && !outcome.reasonCode().isBlank()
                ? outcome.reasonCode()
                : ReasonCode.ATM_HARDWARE_FAULT.code();
        BigDecimal requested = withdrawal.getRequestedAmount();
        withdrawal.recordOutcome(
            AtmDispenseStatus.NOT_DISPENSED.name(),
            BigDecimal.ZERO,
            requested,
            reason,
            clock.instant());
        persistBeforeCompensation(transfer, () -> withdrawalRepository.save(withdrawal));
        yield dispatchCompensationCredit(transfer, withdrawal, fromInst, requested, false, reason);
      }
      case COMPLETED -> {
        AtmDispenseResponsePayload body = outcome.response();
        DispenseConservation validated =
            DispenseConservation.parse(
                body.requestedAmount(),
                body.dispensedAmount(),
                body.unfulfilledAmount(),
                body.currency(),
                AtmDispenseStatus.valueOf(body.status().trim().toUpperCase()));
        yield handleConfirmedOutcome(transfer, withdrawal, fromInst, validated, body.reasonCode());
      }
    };
  }

  private void persistUnknownDispense(Transfer transfer, AtmWithdrawalEntity withdrawal) {
    persistTransfer(
        transfer,
        () -> {
          withdrawalRepository.save(withdrawal);
          recordStateChange(
              transfer.getId(), "atm_dispense", TransferState.IN_PROGRESS, TransferState.UNKNOWN);
        });
  }

  /** Saves what the ATM paid out, and that only the compensation is left, before it is sent. */
  private void persistBeforeCompensation(Transfer transfer, Runnable outcome) {
    if (transfer.getState() == TransferState.UNKNOWN) {
      transfer.updateResolutionStatus(
          PendingAction.COMPENSATE_UNFULFILLED, transfer.isNeedsManualReview(), clock.instant());
    }
    persistTransfer(transfer, outcome);
  }

  private Transfer handleConfirmedOutcome(
      Transfer transfer,
      AtmWithdrawalEntity withdrawal,
      Institution fromInst,
      DispenseConservation validated,
      String rawReasonCode) {
    withdrawal.recordOutcome(
        validated.status().name(),
        validated.dispensedAmount(),
        validated.unfulfilledAmount(),
        rawReasonCode,
        clock.instant());
    transfer.recordStage(
        "DISPENSE_STATUS_CONFIRMED",
        validated.dispensedAmount().signum() > 0 ? StageOutcome.PASSED : StageOutcome.FAILED,
        "ATM confirmed %s (dispensed=%s, unfulfilled=%s)"
            .formatted(
                validated.status().name(),
                validated.dispensedAmount().toPlainString(),
                validated.unfulfilledAmount().toPlainString()),
        clock.instant());

    Runnable outcome =
        () -> {
          withdrawalRepository.save(withdrawal);
          recordAtmLedgerLeg(
              transfer,
              "dispense",
              JournalEntryType.STANDARD,
              LedgerService.ATM_CLEARING,
              transfer.getTo(),
              validated.dispensedAmount(),
              "ATM physical cash dispense confirmed at " + withdrawal.getTerminalId());
          recordStage(transfer.getId(), "DISPENSE_STATUS_CONFIRMED");
        };

    if (validated.status() == AtmDispenseStatus.DISPENSED) {
      TransferState prev = transfer.getState();
      transfer.complete("atm_dispense", clock.instant());
      persistTransfer(
          transfer,
          () -> {
            outcome.run();
            recordStateChange(transfer.getId(), "atm_dispense", prev, TransferState.COMPLETED);
          });
      return transfer;
    }
    persistBeforeCompensation(transfer, outcome);
    if (transfer.getState() == TransferState.UNKNOWN) {
      return resolvePendingCompensation(transfer, withdrawal, fromInst);
    }

    boolean completeOnCompensation = validated.status() == AtmDispenseStatus.PARTIALLY_DISPENSED;
    String effectiveReason =
        rawReasonCode != null && !rawReasonCode.isBlank() ? rawReasonCode : ReasonCode.MS03.code();
    return dispatchCompensationCredit(
        transfer,
        withdrawal,
        fromInst,
        validated.unfulfilledAmount(),
        completeOnCompensation,
        effectiveReason);
  }

  private Transfer dispatchCompensationCredit(
      Transfer transfer,
      AtmWithdrawalEntity withdrawal,
      Institution fromInst,
      BigDecimal unfulfilledAmount,
      boolean completeWhenCredited,
      String failureReasonCode) {
    if (traceRecorder != null) {
      traceRecorder.recordStage(transfer.getId(), "compensate_unfulfilled", clock.instant());
    }
    LegRequestPayload creditPayload =
        new LegRequestPayload(
            withdrawal.getAdjustmentTransactionId(),
            "CREDIT",
            transfer.getFrom().accountReference(),
            MoneyPayload.of(unfulfilledAmount, withdrawal.getCurrency()),
            transfer.getReference(),
            null,
            "SYNTHETIC");

    PaymentCallOutcome creditOutcome =
        sendPaymentLeg(
            transfer,
            "compensate_unfulfilled",
            fromInst.id(),
            fromInst.baseUrl(),
            withdrawal.getAdjustmentIdempotencyKey(),
            creditPayload);

    return handleCompensationOutcome(
        transfer, withdrawal, creditOutcome, completeWhenCredited, failureReasonCode);
  }

  /**
   * Asks the bank for the compensation before it is sent, also the first time. It names no debit
   * that a new store could miss, so a bank that lost the debit would pay it out. A bank without
   * {@code STATUS_QUERY} is asked for its store ID instead, each time. It gets the credit under the
   * same key again, so the store that already has it does not pay it twice. After an idempotency
   * conflict it does not get the credit again, since its answer could not tell what it has applied.
   * A credit that the bank has rejected is never sent again: only the bank's own record of it can
   * still settle the withdrawal.
   */
  private Transfer resolvePendingCompensation(
      Transfer transfer, AtmWithdrawalEntity withdrawal, Institution fromInst) {
    if (traceRecorder != null) {
      traceRecorder.recordStage(transfer.getId(), "compensate_unfulfilled", clock.instant());
    }
    boolean rejectedBefore = bankRejectedCompensation(transfer);
    boolean canAsk = fromInst.capabilities().contains(Capability.STATUS_QUERY);
    boolean conflictStays =
        !canAsk && ParticipantClient.hadConflict(transfer, "compensate_unfulfilled");
    Optional<LegResponsePayload> creditOpt;
    if (canAsk) {
      creditOpt =
          queryPaymentLegSafe(
              transfer,
              "compensate_unfulfilled",
              fromInst,
              withdrawal.getAdjustmentTransactionId(),
              "CREDIT");
    } else {
      creditOpt =
          rejectedBefore || conflictStays
              ? Optional.empty()
              : checkStoreBeforeUnaskedCredit(transfer, fromInst);
    }
    if (creditOpt == null) {
      return transfer;
    }

    boolean completeWhenCredited =
        withdrawal.getDispensedAmount() != null && withdrawal.getDispensedAmount().signum() > 0;
    String failureReason =
        withdrawal.getReasonCode() != null && !withdrawal.getReasonCode().isBlank()
            ? withdrawal.getReasonCode()
            : ReasonCode.MS03.code();

    if (creditOpt.isPresent()) {
      String status = creditOpt.get().status();
      if ("COMPLETED".equalsIgnoreCase(status)) {
        return handleCompensationOutcome(
            transfer,
            withdrawal,
            PaymentCallOutcome.completed(creditOpt.get().participantReference()),
            completeWhenCredited,
            failureReason);
      }
      if ("REJECTED".equalsIgnoreCase(status)) {
        return handleCompensationOutcome(
            transfer,
            withdrawal,
            PaymentCallOutcome.rejected(
                creditOpt.get().reasonCode(), "Issuing bank rejected compensating credit"),
            completeWhenCredited,
            failureReason);
      }
      transfer.recordStage(
          "compensate_unfulfilled",
          StageOutcome.UNKNOWN,
          "Issuing bank reported non-terminal compensation status: " + status,
          clock.instant());
      persistTransfer(transfer);
      return transfer;
    }

    if (rejectedBefore) {
      transfer.updateResolutionStatus(PendingAction.COMPENSATE_UNFULFILLED, true, clock.instant());
      transfer.recordStage(
          "compensate_unfulfilled",
          StageOutcome.FAILED,
          "Compensating credit not sent again: the issuing bank has rejected it",
          clock.instant());
      persistTransfer(transfer);
      return transfer;
    }

    if (conflictStays) {
      transfer.updateResolutionStatus(PendingAction.COMPENSATE_UNFULFILLED, true, clock.instant());
      transfer.recordStage(
          "compensate_unfulfilled",
          StageOutcome.UNKNOWN,
          "Compensating credit not sent again after an idempotency conflict: the issuing bank cannot be asked whether it was applied",
          clock.instant());
      persistTransfer(transfer);
      return transfer;
    }

    // 404 on adjustment credit, or no status query -> send with exact same adjustmentIdempotencyKey
    return dispatchCompensationCredit(
        transfer,
        withdrawal,
        fromInst,
        withdrawal.getUnfulfilledAmount(),
        completeWhenCredited,
        failureReason);
  }

  /**
   * Whether the bank has rejected the compensation. {@link #handleCompensationOutcome} saves that
   * as a stage of its own, and FinSim's own refusal to call the bank as another one. Earlier
   * versions saved both alike, so each of their rejections counts as the bank's.
   */
  private static boolean bankRejectedCompensation(Transfer transfer) {
    return transfer.getStageHistory().stream()
        .anyMatch(
            entry ->
                COMPENSATION_REJECTED.equals(entry.stage())
                    || ("compensate_unfulfilled".equals(entry.stage())
                        && entry.details() != null
                        && entry.details().startsWith("[reasonCode=")));
  }

  /** Empty if the credit may go out, or {@code null} with the transfer saved as still UNKNOWN. */
  private Optional<LegResponsePayload> checkStoreBeforeUnaskedCredit(
      Transfer transfer, Institution fromInst) {
    try {
      stores.requireProvableStore(fromInst, transfer.getSourceStoreId());
      askForStoreOfDebit(transfer, fromInst);
      return Optional.empty();
    } catch (Exception ex) {
      ParticipantStores.flagReplacedStore(transfer, ex, clock.instant());
      transfer.recordStage(
          "compensate_unfulfilled",
          StageOutcome.UNKNOWN,
          "Compensating credit not sent; remains UNKNOWN: " + ex.getMessage(),
          clock.instant());
      persistTransfer(transfer);
      return null;
    }
  }

  private void askForStoreOfDebit(Transfer transfer, Institution fromInst) {
    String storeId = transfer.getSourceStoreId();
    long start = System.currentTimeMillis();
    Instant callAt = clock.instant();
    Object answer = Collections.singletonMap("storeId", storeId);
    try {
      stores.requireStoreOfDebit(fromInst, storeId);
    } catch (RuntimeException ex) {
      answer = Map.of("error", String.valueOf(ex.getMessage()));
      throw ex;
    } finally {
      if (traceRecorder != null) {
        traceRecorder.recordOutboundCall(
            transfer.getId(),
            "compensate_unfulfilled",
            fromInst.id(),
            Map.of("query", "store ID"),
            answer,
            System.currentTimeMillis() - start,
            callAt);
      }
    }
  }

  private Transfer handleCompensationOutcome(
      Transfer transfer,
      AtmWithdrawalEntity withdrawal,
      PaymentCallOutcome outcome,
      boolean completeWhenCredited,
      String failureReasonCode) {
    TransferState prev = transfer.getState();
    switch (outcome.status()) {
      case COMPLETED -> {
        transfer.recordStage(
            "COMPENSATING_CREDIT_POSTED",
            StageOutcome.PASSED,
            "Posted compensating credit %s %s"
                .formatted(
                    withdrawal.getUnfulfilledAmount().toPlainString(), withdrawal.getCurrency()),
            clock.instant());
        if (completeWhenCredited) {
          transfer.complete("compensate_unfulfilled", clock.instant());
        } else {
          transfer.reject(
              "compensate_unfulfilled",
              failureReasonCode,
              Emitter.DESTINATION,
              "Full compensating credit posted after NOT_DISPENSED",
              clock.instant());
        }
        persistTransfer(
            transfer,
            () -> {
              recordAtmLedgerLeg(
                  transfer,
                  "adjustment",
                  JournalEntryType.ADJUSTMENT,
                  LedgerService.ATM_CLEARING,
                  transfer.getFrom(),
                  withdrawal.getUnfulfilledAmount(),
                  "ATM unfulfilled amount compensating credit");
              recordStage(transfer.getId(), "COMPENSATING_CREDIT_POSTED");
              recordStateChange(
                  transfer.getId(), "compensate_unfulfilled", prev, transfer.getState());
            });
        return transfer;
      }
      case TIMED_OUT -> {
        if (prev == TransferState.UNKNOWN) {
          transfer.updateResolutionStatus(
              PendingAction.COMPENSATE_UNFULFILLED,
              outcome.needsReview()
                  || ParticipantClient.hadConflict(transfer, "compensate_unfulfilled"),
              clock.instant());
          transfer.recordStage(
              "compensate_unfulfilled",
              StageOutcome.UNKNOWN,
              "Compensating credit timed out: " + outcome.errorMessage(),
              clock.instant());
        } else {
          transfer.markUnknown(
              "compensate_unfulfilled",
              PendingAction.COMPENSATE_UNFULFILLED,
              outcome.needsReview(),
              "Compensating credit timed out: " + outcome.errorMessage(),
              clock.instant());
        }
        persistTransfer(transfer, () -> recordCompensationUnknown(transfer, prev));
        return transfer;
      }
      case REJECTED -> {
        String rejectReason =
            outcome.reasonCode() != null && !outcome.reasonCode().isBlank()
                ? outcome.reasonCode()
                : "AC04";
        boolean notSent = outcome.emittedBy() == Emitter.FINSIM;
        String stage = notSent ? COMPENSATION_NOT_SENT : COMPENSATION_REJECTED;
        String msg =
            "[reasonCode=%s] %s (%s)"
                .formatted(
                    rejectReason,
                    notSent
                        ? "Compensating credit not sent to the issuing bank"
                        : "Issuing bank rejected compensating credit",
                    outcome.errorMessage());
        if (prev == TransferState.UNKNOWN) {
          transfer.updateResolutionStatus(
              PendingAction.COMPENSATE_UNFULFILLED, true, clock.instant());
          transfer.recordStage(stage, StageOutcome.FAILED, msg, clock.instant());
        } else {
          transfer.markUnknown(
              stage, PendingAction.COMPENSATE_UNFULFILLED, true, msg, clock.instant());
        }
        persistTransfer(
            transfer,
            () -> {
              // Read again: saving the outcome of the dispense raised the version of the row.
              AtmWithdrawalEntity stored =
                  withdrawalRepository.findById(transfer.getId()).orElse(withdrawal);
              stored.updateHardwareState(stored.getHardwareState(), rejectReason, clock.instant());
              withdrawalRepository.save(stored);
              recordCompensationUnknown(transfer, prev);
            });
        return transfer;
      }
    }
    return transfer;
  }

  private void recordCompensationUnknown(Transfer transfer, TransferState prev) {
    if (prev != TransferState.UNKNOWN) {
      recordStateChange(transfer.getId(), "compensate_unfulfilled", prev, TransferState.UNKNOWN);
    }
  }

  private boolean isConflictingOutcome(
      AtmWithdrawalEntity existing, DispenseConservation incoming) {
    if (!existing.getHardwareState().equals(incoming.status().name())) {
      return true;
    }
    if (existing.getDispensedAmount() != null
        && existing.getDispensedAmount().compareTo(incoming.dispensedAmount()) != 0) {
      return true;
    }
    return existing.getUnfulfilledAmount() != null
        && existing.getUnfulfilledAmount().compareTo(incoming.unfulfilledAmount()) != 0;
  }

  /** Returns {@code null} after a failure, with the transfer saved as still UNKNOWN. */
  private Optional<LegResponsePayload> queryPaymentLegSafe(
      Transfer transfer, String stage, Institution inst, String legTxId, String direction) {
    String transferId = transfer.getId();
    long start = System.currentTimeMillis();
    Instant callAt = clock.instant();
    try {
      Optional<LegResponsePayload> result =
          stores.queryLeg(inst, legTxId, direction, transfer.getSourceStoreId());
      if (traceRecorder != null) {
        traceRecorder.recordOutboundCall(
            transferId,
            stage,
            inst.id(),
            Map.of("transactionId", legTxId, "leg", direction),
            result.orElse(null),
            System.currentTimeMillis() - start,
            callAt);
      }
      return result;
    } catch (Exception ex) {
      if (traceRecorder != null) {
        traceRecorder.recordOutboundCall(
            transferId,
            stage,
            inst.id(),
            Map.of("transactionId", legTxId, "leg", direction),
            Map.of("error", String.valueOf(ex.getMessage())),
            System.currentTimeMillis() - start,
            callAt);
      }
      ParticipantStores.flagReplacedStore(transfer, ex, clock.instant());
      transfer.recordStage(
          stage,
          StageOutcome.UNKNOWN,
          "Status query failed; remains UNKNOWN: " + ex.getMessage(),
          clock.instant());
      persistTransfer(transfer);
      return null;
    }
  }

  private Optional<AtmDispenseResponsePayload> queryAtmStatusWithFault(
      Transfer transfer, Institution atmInst) {
    String transactionId = transfer.getId();
    String storeId = transfer.getDestinationStoreId();
    long start = System.currentTimeMillis();
    Instant callAt = clock.instant();
    if (faultService != null) {
      FaultDecision decision = faultService.evaluateOutboundCall(atmInst.id(), "query_dispense");
      if (decision.triggered()) {
        recordFaultInjected(transactionId, "query_dispense", atmInst.id(), decision);
        if (decision.faultType() == FaultType.TIMEOUT) {
          if (decision.behavior() == FaultBehavior.RESPONSE_LOST_AFTER_PROCESSING) {
            try {
              stores.queryDispense(atmInst, transactionId, storeId);
            } catch (RuntimeException ex) {
              log.debug("RESPONSE_LOST_AFTER_PROCESSING query error: {}", ex.getMessage());
            }
          }
          if (traceRecorder != null) {
            traceRecorder.recordOutboundCall(
                transactionId,
                "query_dispense",
                atmInst.id(),
                Map.of("transactionId", transactionId),
                Map.of("error", "TIMED_OUT"),
                System.currentTimeMillis() - start,
                callAt);
          }
          throw new IllegalStateException("Simulated timeout querying ATM status");
        } else if (decision.faultType() == FaultType.DELAY && decision.delayMs() > 0) {
          sleepQuietly(decision.delayMs());
        } else if (decision.faultType() == FaultType.DUPLICATE_DELIVERY) {
          long firstStart = System.currentTimeMillis();
          Instant firstCallAt = clock.instant();
          Optional<AtmDispenseResponsePayload> firstResult;
          try {
            firstResult = stores.queryDispense(atmInst, transactionId, storeId);
          } catch (RuntimeException ex) {
            if (traceRecorder != null) {
              traceRecorder.recordOutboundCall(
                  transactionId,
                  "query_dispense",
                  atmInst.id(),
                  Map.of("transactionId", transactionId),
                  Map.of("error", String.valueOf(ex.getMessage())),
                  System.currentTimeMillis() - firstStart,
                  firstCallAt);
            }
            throw ex;
          }
          if (traceRecorder != null) {
            traceRecorder.recordOutboundCall(
                transactionId,
                "query_dispense",
                atmInst.id(),
                Map.of("transactionId", transactionId),
                firstResult.orElse(null),
                System.currentTimeMillis() - firstStart,
                firstCallAt);
          }
          start = System.currentTimeMillis();
          callAt = clock.instant();
        }
      }
    }
    Optional<AtmDispenseResponsePayload> result;
    try {
      result = stores.queryDispense(atmInst, transactionId, storeId);
    } catch (RuntimeException ex) {
      if (traceRecorder != null) {
        traceRecorder.recordOutboundCall(
            transactionId,
            "query_dispense",
            atmInst.id(),
            Map.of("transactionId", transactionId),
            Map.of("error", String.valueOf(ex.getMessage())),
            System.currentTimeMillis() - start,
            callAt);
      }
      throw ex;
    }
    if (traceRecorder != null) {
      traceRecorder.recordOutboundCall(
          transactionId,
          "query_dispense",
          atmInst.id(),
          Map.of("transactionId", transactionId),
          result.orElse(null),
          System.currentTimeMillis() - start,
          callAt);
    }
    return result;
  }

  private PaymentCallOutcome sendPaymentLeg(
      Transfer transfer,
      String stage,
      String targetInstitutionId,
      String baseUrl,
      String idempotencyKey,
      LegRequestPayload payload) {
    String transactionId = transfer.getId();
    long start = System.currentTimeMillis();
    Instant callAt = clock.instant();

    if (faultService != null) {
      FaultDecision decision = faultService.evaluateOutboundCall(targetInstitutionId, stage);
      if (decision.triggered()) {
        recordFaultInjected(transactionId, stage, targetInstitutionId, decision);
        if (decision.faultType() == FaultType.TIMEOUT) {
          if (decision.behavior() == FaultBehavior.RESPONSE_LOST_AFTER_PROCESSING) {
            ownedCalls.send(
                transfer,
                () -> {
                  try {
                    participantClient.applyLeg(baseUrl, idempotencyKey, payload);
                  } catch (RuntimeException ex) {
                    log.warn(
                        "RESPONSE_LOST_AFTER_PROCESSING payment delivery error tx={} stage={}: {}",
                        transactionId,
                        stage,
                        ex.getMessage());
                  }
                  return null;
                });
          }
          PaymentCallOutcome outcome =
              PaymentCallOutcome.timedOut(
                  "Simulated timeout via fault injection on target " + targetInstitutionId);
          if (traceRecorder != null) {
            traceRecorder.recordOutboundCall(
                transactionId,
                stage,
                targetInstitutionId,
                payload,
                outcome,
                System.currentTimeMillis() - start,
                callAt);
          }
          return outcome;
        } else if (decision.faultType() == FaultType.DELAY && decision.delayMs() > 0) {
          sleepQuietly(decision.delayMs());
        } else if (decision.faultType() == FaultType.DUPLICATE_DELIVERY) {
          ownedCalls.send(
              transfer, () -> participantClient.applyLeg(baseUrl, idempotencyKey, payload));
        }
      }
    }

    PaymentCallOutcome outcome =
        ownedCalls.send(
            transfer, () -> participantClient.applyLeg(baseUrl, idempotencyKey, payload));
    if (traceRecorder != null) {
      traceRecorder.recordOutboundCall(
          transactionId,
          stage,
          targetInstitutionId,
          payload,
          outcome,
          System.currentTimeMillis() - start,
          callAt);
    }
    return outcome;
  }

  private AtmCallOutcome sendAtmDispense(
      Transfer transfer,
      String stage,
      String atmId,
      String baseUrl,
      String idempotencyKey,
      AtmDispenseRequestPayload payload) {
    String transactionId = transfer.getId();
    long start = System.currentTimeMillis();
    Instant callAt = clock.instant();

    if (faultService != null) {
      FaultDecision decision = faultService.evaluateOutboundCall(atmId, stage);
      if (decision.triggered()) {
        recordFaultInjected(transactionId, stage, atmId, decision);
        if (decision.faultType() == FaultType.TIMEOUT) {
          if (decision.behavior() == FaultBehavior.RESPONSE_LOST_AFTER_PROCESSING) {
            ownedCalls.send(
                transfer,
                () -> {
                  try {
                    participantClient.dispenseCash(baseUrl, idempotencyKey, payload);
                  } catch (RuntimeException ex) {
                    log.warn(
                        "RESPONSE_LOST_AFTER_PROCESSING dispense delivery error tx={}: {}",
                        transactionId,
                        ex.getMessage());
                  }
                  return null;
                });
          }
          AtmCallOutcome outcome =
              AtmCallOutcome.timedOut("Simulated timeout via fault injection on ATM " + atmId);
          if (traceRecorder != null) {
            traceRecorder.recordOutboundCall(
                transactionId,
                stage,
                atmId,
                payload,
                outcome,
                System.currentTimeMillis() - start,
                callAt);
          }
          return outcome;
        } else if (decision.faultType() == FaultType.DELAY && decision.delayMs() > 0) {
          sleepQuietly(decision.delayMs());
        } else if (decision.faultType() == FaultType.DUPLICATE_DELIVERY) {
          ownedCalls.send(
              transfer, () -> participantClient.dispenseCash(baseUrl, idempotencyKey, payload));
        }
      }
    }

    AtmCallOutcome outcome =
        ownedCalls.send(
            transfer, () -> participantClient.dispenseCash(baseUrl, idempotencyKey, payload));
    if (traceRecorder != null) {
      traceRecorder.recordOutboundCall(
          transactionId,
          stage,
          atmId,
          payload,
          outcome,
          System.currentTimeMillis() - start,
          callAt);
    }
    return outcome;
  }

  private void recordFaultInjected(
      String transactionId, String stage, String target, FaultDecision decision) {
    if (traceRecorder == null) {
      return;
    }
    String faultId =
        decision.matchedRule() != null
            ? decision.matchedRule().faultId()
            : decision.faultType().name();
    traceRecorder.recordFaultInjected(transactionId, stage, target, faultId, clock.instant());
  }

  private void recordStage(String transactionId, String stage) {
    if (traceRecorder != null) {
      traceRecorder.recordStage(transactionId, stage, clock.instant());
    }
  }

  private void recordStateChange(
      String transactionId, String stage, TransferState fromState, TransferState toState) {
    if (traceRecorder != null) {
      traceRecorder.recordStateChange(transactionId, stage, fromState, toState, clock.instant());
    }
  }

  private Transfer createAndReject(
      String transactionId,
      String networkId,
      String idempotencyKey,
      AccountRef from,
      AccountRef to,
      Money money,
      String reference,
      String reasonCode,
      Emitter emitter,
      String details) {
    Instant now = clock.instant();
    Transfer transfer =
        Transfer.create(transactionId, networkId, idempotencyKey, from, to, money, reference, now);
    transfer.reject("validate_routing", reasonCode, emitter, details, now);

    AtmWithdrawalEntity withdrawal =
        AtmWithdrawalEntity.initiate(
            SimulationRunContext.resolveRunId(runContext),
            transactionId,
            to.institutionId(),
            money.amount(),
            money.currency(),
            now);
    withdrawal.updateHardwareState("NOT_ATTEMPTED", reasonCode, now);
    persistenceHelper.persistWithdrawal(transfer, withdrawal);

    if (traceRecorder != null) {
      traceRecorder.recordTogether(
          () -> {
            traceRecorder.recordStage(transactionId, "WITHDRAWAL_REQUESTED", now);
            traceRecorder.recordStateChange(
                transactionId, "created", null, TransferState.CREATED, now);
            traceRecorder.recordStage(transactionId, "validate_routing", now);
            traceRecorder.recordStateChange(
                transactionId,
                "validate_routing",
                TransferState.CREATED,
                TransferState.REJECTED,
                now);
          });
    }
    return transfer;
  }

  private void persistTransfer(Transfer transfer) {
    persistenceHelper.persistTransfer(transfer);
    confirmFaultUses();
  }

  private void persistTransfer(Transfer transfer, Runnable effects) {
    persistenceHelper.persistTransfer(transfer, effects);
    confirmFaultUses();
  }

  private void confirmFaultUses() {
    if (faultService != null) {
      faultService.confirmUses();
    }
  }

  private TrackedUses trackFaultUses() {
    return faultService != null ? faultService.trackUses() : null;
  }

  private void recordAtmLedgerLeg(
      Transfer transfer,
      String suffix,
      JournalEntryType entryType,
      AccountRef debitAccount,
      AccountRef creditAccount,
      BigDecimal amount,
      String description) {
    if (ledgerService == null || amount == null || amount.signum() <= 0) {
      return;
    }
    ledgerService.postEntry(
        new PostJournalCommand(
            SimulationRunContext.resolveRunId(runContext),
            transfer.getId(),
            transfer.getId() + ":" + suffix,
            entryType,
            null,
            null,
            null,
            description,
            List.of(
                new PostingLine(
                    debitAccount,
                    PostingDirection.DEBIT,
                    new Money(amount, transfer.getMoney().currency())),
                new PostingLine(
                    creditAccount,
                    PostingDirection.CREDIT,
                    new Money(amount, transfer.getMoney().currency())))));
  }

  private static void sleepQuietly(long delayMs) {
    try {
      Thread.sleep(delayMs);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
