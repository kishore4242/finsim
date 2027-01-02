package io.github.mhnuk2007.finsim.transfer.internal;

import io.github.mhnuk2007.finsim.core.AccountRef;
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
import io.github.mhnuk2007.finsim.ledger.LedgerDtos.JournalEntryView;
import io.github.mhnuk2007.finsim.ledger.LedgerDtos.PostJournalCommand;
import io.github.mhnuk2007.finsim.ledger.LedgerDtos.PostingLine;
import io.github.mhnuk2007.finsim.ledger.LedgerExceptions.InsufficientAvailableBalanceException;
import io.github.mhnuk2007.finsim.ledger.LedgerService;
import io.github.mhnuk2007.finsim.registry.Capability;
import io.github.mhnuk2007.finsim.registry.Institution;
import io.github.mhnuk2007.finsim.registry.Network;
import io.github.mhnuk2007.finsim.registry.Registry;
import io.github.mhnuk2007.finsim.registry.RegistryException;
import io.github.mhnuk2007.finsim.registry.RegistryExceptions;
import io.github.mhnuk2007.finsim.sim.FaultBehavior;
import io.github.mhnuk2007.finsim.sim.FaultDecision;
import io.github.mhnuk2007.finsim.sim.FaultType;
import io.github.mhnuk2007.finsim.simulation.SimulationRunContext;
import io.github.mhnuk2007.finsim.transfer.TransferDtos.CreateTransferRequest;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.LegRequestPayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.MoneyPayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.PaymentCallOutcome;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class TransferOrchestrator {

  private static final Logger log = LoggerFactory.getLogger(TransferOrchestrator.class);

  private final Registry registry;
  private final ParticipantClient participantClient;
  private final ParticipantStores stores;
  private final TransferPersistenceHelper persistenceHelper;
  private final OwnedCalls ownedCalls;
  private final TransferTraceRecorder traceRecorder;
  private final FaultService faultService;
  private final LedgerService ledgerService;
  private final Clock clock;
  private final SimulationRunContext runContext;

  @Autowired
  public TransferOrchestrator(
      Registry registry,
      ParticipantClient participantClient,
      TransferPersistenceHelper persistenceHelper,
      OwnedCalls ownedCalls,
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
    this.traceRecorder = traceRecorder;
    this.faultService = faultService;
    this.ledgerService = ledgerService;
    this.clock = clock;
    this.runContext = runContext;
  }

  public TransferOrchestrator(
      Registry registry,
      ParticipantClient participantClient,
      TransferPersistenceHelper persistenceHelper,
      TransferTraceRecorder traceRecorder,
      FaultService faultService,
      LedgerService ledgerService,
      Clock clock) {
    this(
        registry,
        participantClient,
        persistenceHelper,
        new OwnedCalls(persistenceHelper, clock),
        traceRecorder,
        faultService,
        ledgerService,
        clock,
        null);
  }

  public TransferOrchestrator(
      Registry registry,
      ParticipantClient participantClient,
      TransferPersistenceHelper persistenceHelper,
      TransferTraceRecorder traceRecorder,
      FaultService faultService,
      Clock clock) {
    this(registry, participantClient, persistenceHelper, traceRecorder, faultService, null, clock);
  }

  public TransferOrchestrator(
      Registry registry,
      ParticipantClient participantClient,
      TransferPersistenceHelper persistenceHelper,
      FaultService faultService,
      Clock clock) {
    this(registry, participantClient, persistenceHelper, null, faultService, clock);
  }

  public TransferOrchestrator(
      Registry registry,
      ParticipantClient participantClient,
      TransferPersistenceHelper persistenceHelper,
      Clock clock) {
    this(registry, participantClient, persistenceHelper, null, null, clock);
  }

  public TransferOrchestrator(
      Registry registry,
      ParticipantClient participantClient,
      TransferRepository transferRepository,
      TransferStageRepository stageRepository,
      FaultService faultService,
      Clock clock) {
    this(
        registry,
        participantClient,
        new TransferPersistenceHelper(transferRepository, stageRepository),
        null,
        faultService,
        clock);
  }

  public TransferOrchestrator(
      Registry registry,
      ParticipantClient participantClient,
      TransferRepository transferRepository,
      TransferStageRepository stageRepository,
      Clock clock) {
    this(
        registry,
        participantClient,
        new TransferPersistenceHelper(transferRepository, stageRepository),
        null,
        null,
        clock);
  }

  public Transfer orchestrate(
      String transactionId,
      String networkId,
      String idempotencyKey,
      CreateTransferRequest request) {

    return orchestrate(transactionId, networkId, idempotencyKey, request, false);
  }

  public Transfer orchestrate(
      String transactionId,
      String networkId,
      String idempotencyKey,
      CreateTransferRequest request,
      boolean settlesAuthorizationHold) {
    try (TrackedUses ignored = trackFaultUses()) {
      return orchestrateTracked(
          transactionId, networkId, idempotencyKey, request, settlesAuthorizationHold);
    }
  }

  private Transfer orchestrateTracked(
      String transactionId,
      String networkId,
      String idempotencyKey,
      CreateTransferRequest request,
      boolean settlesAuthorizationHold) {
    AccountRef from =
        new AccountRef(request.from().institutionId(), request.from().accountReference());
    AccountRef to = new AccountRef(request.to().institutionId(), request.to().accountReference());
    Money money = Money.of(request.money().amount(), request.money().currency());

    // 1. Validate routability and network membership
    Institution fromInst;
    Institution toInst;
    try {
      fromInst =
          registry.requireRoutable(networkId, from.institutionId(), Capability.ACCOUNT_DEBIT);
      toInst = registry.requireRoutable(networkId, to.institutionId(), Capability.ACCOUNT_CREDIT);
      Network net = registry.network(networkId);
      if (!net.currencies().contains(money.currency())) {
        return createAndReject(
            transactionId,
            networkId,
            idempotencyKey,
            from,
            to,
            money,
            request.reference(),
            settlesAuthorizationHold,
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
          to,
          money,
          request.reference(),
          settlesAuthorizationHold,
          ReasonCode.CAPABILITY_NOT_SUPPORTED.code(),
          Emitter.FINSIM,
          ex.getMessage());
    } catch (RegistryException ex) {
      return createAndReject(
          transactionId,
          networkId,
          idempotencyKey,
          from,
          to,
          money,
          request.reference(),
          settlesAuthorizationHold,
          ReasonCode.ROUTING_ERROR.code(),
          Emitter.FINSIM,
          ex.getMessage());
    }

    // Ask for the stores before the transfer exists, so that its age does not include the answer.
    String sourceStoreId = stores.storeId(fromInst);
    String destinationStoreId = stores.storeId(toInst);

    // 2. Initialize Transfer aggregate in CREATED state, transition to ACCEPTED, then IN_PROGRESS
    Instant now = clock.instant();
    Transfer transfer =
        Transfer.create(
            transactionId, networkId, idempotencyKey, from, to, money, request.reference(), now);
    if (settlesAuthorizationHold) {
      transfer.useAuthorizationHoldSettlement();
    }
    transfer.accept("accepted", clock.instant());
    transfer.startProcessing("debit_source", clock.instant());
    transfer.recordStoreIds(sourceStoreId, destinationStoreId);

    // 2b. Save it together with the check against active holds, before the external debit.
    if (ledgerService != null && !settlesAuthorizationHold) {
      try {
        ledgerService.admitDebit(
            SimulationRunContext.resolveRunId(runContext),
            from,
            money,
            () -> persistenceHelper.persistTransfer(transfer));
      } catch (InsufficientAvailableBalanceException ex) {
        return createAndReject(
            transactionId,
            networkId,
            idempotencyKey,
            from,
            to,
            money,
            request.reference(),
            false,
            ReasonCode.AM04.code(),
            Emitter.FINSIM,
            ex.getMessage());
      }
    } else {
      persistTransfer(transfer);
    }

    if (traceRecorder != null) {
      traceRecorder.recordTogether(
          () -> {
            traceRecorder.recordStage(transactionId, "created", now);
            traceRecorder.recordStateChange(
                transactionId, "created", null, TransferState.CREATED, now);
            traceRecorder.recordStage(transactionId, "accepted", clock.instant());
            traceRecorder.recordStateChange(
                transactionId,
                "accepted",
                TransferState.CREATED,
                TransferState.ACCEPTED,
                clock.instant());
            traceRecorder.recordStage(transactionId, "debit_source", clock.instant());
            traceRecorder.recordStateChange(
                transactionId,
                "debit_source",
                TransferState.ACCEPTED,
                TransferState.IN_PROGRESS,
                clock.instant());
          });
    }

    // 3. Execute Step 1: Outbound DEBIT to source institution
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
        sendLeg(
            transfer, "debit_source", fromInst.id(), fromInst.baseUrl(), debitKey, debitPayload);

    switch (debitOutcome.status()) {
      case REJECTED -> {
        transfer.reject(
            "debit_source",
            debitOutcome.reasonCode(),
            Emitter.SOURCE,
            debitOutcome.errorMessage(),
            clock.instant());
        persistTransfer(
            transfer,
            () ->
                recordStateChange(
                    transfer, "debit_source", TransferState.IN_PROGRESS, TransferState.REJECTED));
        return transfer;
      }
      case TIMED_OUT -> {
        transfer.markUnknown(
            "debit_source",
            PendingAction.NONE,
            debitOutcome.needsReview(),
            debitOutcome.errorMessage(),
            clock.instant());
        persistTransfer(
            transfer,
            () ->
                recordStateChange(
                    transfer, "debit_source", TransferState.IN_PROGRESS, TransferState.UNKNOWN));
        return transfer;
      }
      case COMPLETED -> {
        // Defer ledger posting until credit outcome is known so happy-path transfers emit a single
        // direct entry without using FINSIM_CLEARING.
      }
    }

    // 4. Execute Step 2: Outbound CREDIT to destination institution
    if (traceRecorder != null) {
      traceRecorder.recordStage(transactionId, "credit_destination", clock.instant());
    }
    String creditKey = transactionId + "-credit";
    LegRequestPayload creditPayload =
        new LegRequestPayload(
            transactionId,
            "CREDIT",
            to.accountReference(),
            MoneyPayload.of(money.amount(), money.currency()),
            request.reference(),
            null,
            "SYNTHETIC");

    PaymentCallOutcome creditOutcome =
        sendLeg(
            transfer,
            "credit_destination",
            toInst.id(),
            toInst.baseUrl(),
            creditKey,
            creditPayload);

    switch (creditOutcome.status()) {
      case COMPLETED -> {
        transfer.complete("credit_destination", clock.instant());
        persistTransfer(
            transfer,
            () -> {
              recordLedgerLeg(
                  transfer,
                  "settle",
                  JournalEntryType.STANDARD,
                  null,
                  from,
                  to,
                  "Transfer settled from " + fromInst.id() + " to " + toInst.id());
              recordStateChange(
                  transfer,
                  "credit_destination",
                  TransferState.IN_PROGRESS,
                  TransferState.COMPLETED);
            });
      }
      case TIMED_OUT -> {
        // A timeout on credit moves the transfer to UNKNOWN (never REJECTED!)
        transfer.markUnknown(
            "credit_destination",
            PendingAction.RETRY_CREDIT,
            creditOutcome.needsReview(),
            creditOutcome.errorMessage(),
            clock.instant());
        persistTransfer(
            transfer,
            () -> {
              recordLedgerDebit(transfer, "committed");
              recordStateChange(
                  transfer, "credit_destination", TransferState.IN_PROGRESS, TransferState.UNKNOWN);
            });
      }
      case REJECTED -> {
        // Destination definitively rejected credit after debit succeeded.
        // Move to UNKNOWN with REVERSE_DEBIT so compensating reversal can be safely executed.
        String destReason = normalizeRejectionReason(creditOutcome.reasonCode());
        transfer.markUnknown(
            "credit_destination",
            PendingAction.REVERSE_DEBIT,
            false,
            formatRejectionContext(destReason, creditOutcome.errorMessage()),
            clock.instant());
        persistTransfer(
            transfer,
            () -> {
              recordLedgerDebit(transfer, "committed");
              recordStateChange(
                  transfer, "credit_destination", TransferState.IN_PROGRESS, TransferState.UNKNOWN);
            });
        return executeReversal(transfer, fromInst, destReason);
      }
    }
    return transfer;
  }

  public Transfer resolve(Transfer transfer) {
    try (TrackedUses ignored = trackFaultUses()) {
      return resolveTracked(transfer);
    }
  }

  private Transfer resolveTracked(Transfer transfer) {
    if (transfer.getState() != TransferState.UNKNOWN) {
      return transfer;
    }

    // Issue #306: If a previous attempt already committed the single-step ':settle' journal
    // entry before crashing prior to the final transfer save, complete in place without
    // contacting participants or emitting duplicate ':debit' / ':credit' entries.
    if (ledgerService != null) {
      String settleKey = transfer.getId() + ":settle";
      String runId = SimulationRunContext.resolveRunId(runContext);
      boolean alreadySettledInLedger =
          ledgerService.listEntriesForTransaction(runId, transfer.getId()).stream()
              .anyMatch(e -> settleKey.equals(e.idempotencyKey()));
      if (alreadySettledInLedger) {
        Instant resolvedAt = clock.instant();
        transfer.complete("resolve", resolvedAt);
        persistTransfer(
            transfer,
            () ->
                recordResolution(
                    transfer, "stale_ledger_recovery", TransferState.COMPLETED, resolvedAt));
        return transfer;
      }
    }

    Institution fromInst;
    try {
      fromInst = registry.institution(transfer.getFrom().institutionId());
    } catch (Exception ex) {
      transfer.recordStage(
          "resolve",
          StageOutcome.UNKNOWN,
          "Failed to look up institutions in registry: " + ex.getMessage(),
          clock.instant());
      persistTransfer(transfer);
      return transfer;
    }

    // ADR 0001: Once destination credit was definitively rejected (PendingAction.REVERSE_DEBIT),
    // never query or re-send destination CREDIT; resolve the compensating reversal leg instead.
    if (transfer.getPendingAction() == PendingAction.REVERSE_DEBIT) {
      return resolvePendingReversal(transfer, fromInst);
    }

    Institution toInst;
    try {
      toInst = registry.institution(transfer.getTo().institutionId());
    } catch (Exception ex) {
      transfer.recordStage(
          "resolve",
          StageOutcome.UNKNOWN,
          "Failed to look up institutions in registry: " + ex.getMessage(),
          clock.instant());
      persistTransfer(transfer);
      return transfer;
    }

    // 1. Query debit leg at source institution
    if (traceRecorder != null) {
      traceRecorder.recordStage(transfer.getId(), "query_debit", clock.instant());
    }
    long debitStart = System.currentTimeMillis();
    Instant debitCallAt = clock.instant();
    Optional<ParticipantClient.LegResponsePayload> debitLegOpt;
    try {
      debitLegOpt =
          queryLegStatus(
              transfer, fromInst, transfer.getId(), "DEBIT", transfer.getSourceStoreId());
      if (traceRecorder != null) {
        traceRecorder.recordOutboundCall(
            transfer.getId(),
            "query_debit",
            fromInst.id(),
            Map.of("transactionId", transfer.getId(), "leg", "DEBIT"),
            debitLegOpt.orElse(null),
            System.currentTimeMillis() - debitStart,
            debitCallAt);
      }
    } catch (Exception ex) {
      if (traceRecorder != null) {
        traceRecorder.recordOutboundCall(
            transfer.getId(),
            "query_debit",
            fromInst.id(),
            Map.of("transactionId", transfer.getId(), "leg", "DEBIT"),
            Map.of("error", String.valueOf(ex.getMessage())),
            System.currentTimeMillis() - debitStart,
            debitCallAt);
      }
      // Row 7: Query timed out or errored -> stays UNKNOWN
      ParticipantStores.flagReplacedStore(transfer, ex, clock.instant());
      transfer.recordStage(
          "query_debit",
          StageOutcome.UNKNOWN,
          "Failed to query debit leg at source: " + ex.getMessage(),
          clock.instant());
      persistTransfer(transfer);
      return transfer;
    }

    // Row 1: Debit leg not found (404) -> Nothing was applied -> REJECTED (FINSIM_TIMEOUT, FINSIM)
    if (debitLegOpt.isEmpty()) {
      transfer.reject(
          "resolve",
          ReasonCode.FINSIM_TIMEOUT.code(),
          Emitter.FINSIM,
          "Debit leg was not found at source institution",
          clock.instant());
      persistTransfer(
          transfer,
          () -> recordResolution(transfer, "resolve", TransferState.REJECTED, clock.instant()));
      return transfer;
    }

    ParticipantClient.LegResponsePayload debitLeg = debitLegOpt.get();

    // Row 2: Debit leg was REJECTED by source -> REJECTED (source code, SOURCE)
    if ("REJECTED".equalsIgnoreCase(debitLeg.status())) {
      String code =
          debitLeg.reasonCode() != null && !debitLeg.reasonCode().isBlank()
              ? debitLeg.reasonCode()
              : "REJECTED";
      transfer.reject(
          "resolve",
          code,
          Emitter.SOURCE,
          "Debit leg was rejected by source institution",
          clock.instant());
      persistTransfer(
          transfer,
          () -> recordResolution(transfer, "resolve", TransferState.REJECTED, clock.instant()));
      return transfer;
    }

    // If debit is not COMPLETED, cannot decide -> stays UNKNOWN
    if (!"COMPLETED".equalsIgnoreCase(debitLeg.status())) {
      transfer.recordStage(
          "query_debit",
          StageOutcome.UNKNOWN,
          "Source reported debit status " + debitLeg.status(),
          clock.instant());
      persistTransfer(transfer);
      return transfer;
    }

    // 2. Debit is COMPLETED. Each save below posts it. Query credit leg at destination institution
    if (traceRecorder != null) {
      traceRecorder.recordStage(transfer.getId(), "query_credit", clock.instant());
    }
    long creditStart = System.currentTimeMillis();
    Instant creditCallAt = clock.instant();
    Optional<ParticipantClient.LegResponsePayload> creditLegOpt;
    try {
      creditLegOpt =
          queryLegStatus(
              transfer, toInst, transfer.getId(), "CREDIT", transfer.getDestinationStoreId());
      if (traceRecorder != null) {
        traceRecorder.recordOutboundCall(
            transfer.getId(),
            "query_credit",
            toInst.id(),
            Map.of("transactionId", transfer.getId(), "leg", "CREDIT"),
            creditLegOpt.orElse(null),
            System.currentTimeMillis() - creditStart,
            creditCallAt);
      }
    } catch (Exception ex) {
      if (traceRecorder != null) {
        traceRecorder.recordOutboundCall(
            transfer.getId(),
            "query_credit",
            toInst.id(),
            Map.of("transactionId", transfer.getId(), "leg", "CREDIT"),
            Map.of("error", String.valueOf(ex.getMessage())),
            System.currentTimeMillis() - creditStart,
            creditCallAt);
      }
      // Row 7: Credit query timed out or errored -> stays UNKNOWN
      ParticipantStores.flagReplacedStore(transfer, ex, clock.instant());
      transfer.recordStage(
          "query_credit",
          StageOutcome.UNKNOWN,
          "Failed to query credit leg at destination: " + ex.getMessage(),
          clock.instant());
      persistTransfer(transfer, () -> recordLedgerDebit(transfer, "confirmed"));
      return transfer;
    }

    // Row 3: Destination credit is COMPLETED -> Both legs applied -> COMPLETED
    if (creditLegOpt.isPresent() && "COMPLETED".equalsIgnoreCase(creditLegOpt.get().status())) {
      transfer.complete("resolve", clock.instant());
      persistTransfer(
          transfer,
          () -> {
            recordLedgerDebit(transfer, "confirmed");
            recordLedgerCredit(transfer, "confirmed");
            recordResolution(transfer, "resolve", TransferState.COMPLETED, clock.instant());
          });
      return transfer;
    }

    // Row 6: Destination credit is ACCEPTED (not yet COMPLETED) -> Destination is still processing
    // -> stays UNKNOWN
    if (creditLegOpt.isPresent() && "ACCEPTED".equalsIgnoreCase(creditLegOpt.get().status())) {
      transfer.updateResolutionStatus(PendingAction.RETRY_CREDIT, false, clock.instant());
      transfer.recordStage(
          "query_credit",
          StageOutcome.UNKNOWN,
          "Destination reported credit status ACCEPTED",
          clock.instant());
      persistTransfer(transfer, () -> recordLedgerDebit(transfer, "confirmed"));
      return transfer;
    }

    // Row 4: Credit not found (404) at destination -> Re-send credit once with the SAME idempotency
    // key
    if (creditLegOpt.isEmpty()) {
      if (traceRecorder != null) {
        traceRecorder.recordStage(transfer.getId(), "resolve_credit", clock.instant());
      }
      String creditKey = transfer.getId() + "-credit";
      LegRequestPayload creditPayload =
          new LegRequestPayload(
              transfer.getId(),
              "CREDIT",
              transfer.getTo().accountReference(),
              MoneyPayload.of(transfer.getMoney().amount(), transfer.getMoney().currency()),
              transfer.getReference(),
              null,
              "SYNTHETIC");

      PaymentCallOutcome creditOutcome =
          sendLeg(
              transfer, "resolve_credit", toInst.id(), toInst.baseUrl(), creditKey, creditPayload);

      switch (creditOutcome.status()) {
        case COMPLETED -> {
          transfer.complete("resolve_credit", clock.instant());
          persistTransfer(
              transfer,
              () -> {
                recordLedgerDebit(transfer, "confirmed");
                recordLedgerCredit(transfer, "resolved");
                recordStateChange(
                    transfer, "resolve_credit", TransferState.UNKNOWN, TransferState.COMPLETED);
              });
          return transfer;
        }
        case TIMED_OUT -> {
          transfer.updateResolutionStatus(
              PendingAction.RETRY_CREDIT,
              creditOutcome.needsReview()
                  || ParticipantClient.hadConflict(
                      transfer, "credit_destination", "resolve_credit"),
              clock.instant());
          transfer.recordStage(
              "resolve_credit",
              StageOutcome.UNKNOWN,
              "Re-sending credit timed out: " + creditOutcome.errorMessage(),
              clock.instant());
          persistTransfer(transfer, () -> recordLedgerDebit(transfer, "confirmed"));
          return transfer;
        }
        case REJECTED -> {
          // Re-send resulted in definitive rejection -> proceed to Row 5 (reversal)
          return reverseDebit(
              transfer,
              fromInst,
              "resolve_credit",
              creditOutcome.reasonCode(),
              creditOutcome.errorMessage());
        }
      }
    }

    // Row 5: Credit was definitively REJECTED by destination -> Reverse debit
    ParticipantClient.LegResponsePayload creditLeg = creditLegOpt.get();
    if ("REJECTED".equalsIgnoreCase(creditLeg.status())) {
      return reverseDebit(
          transfer,
          fromInst,
          "query_credit",
          creditLeg.reasonCode(),
          "Destination reported credit status REJECTED");
    }

    // Any other unexpected state -> stays UNKNOWN
    transfer.recordStage(
        "resolve",
        StageOutcome.UNKNOWN,
        "Ambiguous participant state during resolution",
        clock.instant());
    persistTransfer(transfer, () -> recordLedgerDebit(transfer, "confirmed"));
    return transfer;
  }

  /** Saves that only the reversal is left, and why, before the reversal is sent. */
  private Transfer reverseDebit(
      Transfer transfer, Institution fromInst, String stage, String reasonCode, String message) {
    transfer.updateResolutionStatus(PendingAction.REVERSE_DEBIT, false, clock.instant());
    transfer.recordStage(
        stage, StageOutcome.UNKNOWN, formatRejectionContext(reasonCode, message), clock.instant());
    persistTransfer(transfer, () -> recordLedgerDebit(transfer, "confirmed"));
    return executeReversal(transfer, fromInst, reasonCode);
  }

  private Transfer resolvePendingReversal(Transfer transfer, Institution fromInst) {
    String destReason = extractPendingReversalReason(transfer);
    String revTxId = transfer.getId() + "-rev";

    if (traceRecorder != null) {
      traceRecorder.recordStage(transfer.getId(), "query_reversal", clock.instant());
    }
    long revStart = System.currentTimeMillis();
    Instant revCallAt = clock.instant();
    Optional<ParticipantClient.LegResponsePayload> revLegOpt;
    try {
      revLegOpt =
          queryLegStatus(transfer, fromInst, revTxId, "CREDIT", transfer.getSourceStoreId());
      if (traceRecorder != null) {
        traceRecorder.recordOutboundCall(
            transfer.getId(),
            "query_reversal",
            fromInst.id(),
            Map.of("transactionId", revTxId, "leg", "CREDIT"),
            revLegOpt.orElse(null),
            System.currentTimeMillis() - revStart,
            revCallAt);
      }
    } catch (Exception ex) {
      if (traceRecorder != null) {
        traceRecorder.recordOutboundCall(
            transfer.getId(),
            "query_reversal",
            fromInst.id(),
            Map.of("transactionId", revTxId, "leg", "CREDIT"),
            Map.of("error", String.valueOf(ex.getMessage())),
            System.currentTimeMillis() - revStart,
            revCallAt);
      }
      ParticipantStores.flagReplacedStore(transfer, ex, clock.instant());
      transfer.recordStage(
          "query_reversal",
          StageOutcome.UNKNOWN,
          formatRejectionContext(
              destReason, "Failed to query reversal leg at source: " + ex.getMessage()),
          clock.instant());
      persistTransfer(transfer);
      return transfer;
    }

    if (revLegOpt.isPresent()) {
      ParticipantClient.LegResponsePayload revLeg = revLegOpt.get();
      if ("COMPLETED".equalsIgnoreCase(revLeg.status())) {
        transfer.reject(
            "resolve_reversal",
            destReason,
            Emitter.DESTINATION,
            "Reversal completed after destination rejection",
            clock.instant());
        persistTransfer(
            transfer,
            () -> {
              recordLedgerReversal(transfer, fromInst);
              recordResolution(
                  transfer, "resolve_reversal", TransferState.REJECTED, clock.instant());
            });
        return transfer;
      }
      if ("REJECTED".equalsIgnoreCase(revLeg.status())) {
        transfer.updateResolutionStatus(PendingAction.REVERSE_DEBIT, true, clock.instant());
        transfer.recordStage(
            "resolve_reversal",
            StageOutcome.FAILED,
            formatRejectionContext(
                destReason, "Reversal was rejected by source: " + revLeg.reasonCode()),
            clock.instant());
        persistTransfer(transfer);
        return transfer;
      }
      transfer.updateResolutionStatus(PendingAction.REVERSE_DEBIT, false, clock.instant());
      transfer.recordStage(
          "query_reversal",
          StageOutcome.UNKNOWN,
          formatRejectionContext(destReason, "Source reported reversal status " + revLeg.status()),
          clock.instant());
      persistTransfer(transfer);
      return transfer;
    }

    if (ParticipantClient.IDEMPOTENCY_CONFLICT.equals(destReason)) {
      // Earlier versions took a conflict for a rejection. Nothing was paid back yet, so the
      // destination decides again.
      transfer.updateResolutionStatus(PendingAction.RETRY_CREDIT, true, clock.instant());
      transfer.recordStage(
          "query_reversal",
          StageOutcome.UNKNOWN,
          "An idempotency conflict does not justify the reversal; asking the destination again",
          clock.instant());
      persistTransfer(transfer);
      return resolveTracked(transfer);
    }

    return executeReversal(transfer, fromInst, destReason);
  }

  private Transfer executeReversal(
      Transfer transfer, Institution fromInst, String rejectionReason) {
    if (traceRecorder != null) {
      traceRecorder.recordStage(transfer.getId(), "resolve_reversal", clock.instant());
    }
    String destReason = normalizeRejectionReason(rejectionReason);
    String revTxId = transfer.getId() + "-rev";
    String revKey = transfer.getId() + "-rev";
    LegRequestPayload revPayload =
        new LegRequestPayload(
            revTxId,
            "CREDIT",
            transfer.getFrom().accountReference(),
            MoneyPayload.of(transfer.getMoney().amount(), transfer.getMoney().currency()),
            "Reversal of " + transfer.getId(),
            transfer.getId(),
            "SYNTHETIC");

    PaymentCallOutcome revOutcome =
        sendLeg(
            transfer, "resolve_reversal", fromInst.id(), fromInst.baseUrl(), revKey, revPayload);

    switch (revOutcome.status()) {
      case COMPLETED -> {
        // Reversal succeeded: terminal REJECTED state with destination's reason code
        transfer.reject(
            "resolve_reversal",
            destReason,
            Emitter.DESTINATION,
            "Reversal completed after destination rejection",
            clock.instant());
        persistTransfer(
            transfer,
            () -> {
              recordLedgerReversal(transfer, fromInst);
              recordStateChange(
                  transfer, "resolve_reversal", TransferState.UNKNOWN, TransferState.REJECTED);
            });
        return transfer;
      }
      case TIMED_OUT -> {
        // Reversal call timed out: stays UNKNOWN with pendingAction: REVERSE_DEBIT,
        // needsManualReview: false, or true after an idempotency conflict, this one or an earlier
        transfer.updateResolutionStatus(
            PendingAction.REVERSE_DEBIT,
            revOutcome.needsReview() || ParticipantClient.hadConflict(transfer, "resolve_reversal"),
            clock.instant());
        transfer.recordStage(
            "resolve_reversal",
            StageOutcome.UNKNOWN,
            formatRejectionContext(
                destReason, "Reversal leg timed out: " + revOutcome.errorMessage()),
            clock.instant());
        persistTransfer(transfer);
        return transfer;
      }
      case REJECTED -> {
        // Reversal rejected by source: stays UNKNOWN, pendingAction: REVERSE_DEBIT,
        // needsManualReview: true
        transfer.updateResolutionStatus(PendingAction.REVERSE_DEBIT, true, clock.instant());
        transfer.recordStage(
            "resolve_reversal",
            StageOutcome.FAILED,
            formatRejectionContext(
                destReason, "Reversal was rejected by source: " + revOutcome.errorMessage()),
            clock.instant());
        persistTransfer(transfer);
        return transfer;
      }
    }
    return transfer;
  }

  private Optional<ParticipantClient.LegResponsePayload> queryLegStatus(
      Transfer transfer,
      Institution institution,
      String transactionId,
      String direction,
      String storeId) {
    if (transfer.settlesAuthorizationHold()
        && !institution.capabilities().contains(Capability.STATUS_QUERY)) {
      throw new RegistryExceptions.CapabilityNotSupported(
          institution.id(), Capability.STATUS_QUERY);
    }
    return stores.queryLeg(institution, transactionId, direction, storeId);
  }

  private static String normalizeRejectionReason(String rejectionReason) {
    return rejectionReason != null && !rejectionReason.isBlank() ? rejectionReason : "REJECTED";
  }

  private static String formatRejectionContext(String reasonCode, String message) {
    String prefix = "[reasonCode=" + normalizeRejectionReason(reasonCode) + "]";
    return message != null && !message.isBlank() ? prefix + " " + message : prefix;
  }

  private static String extractPendingReversalReason(Transfer transfer) {
    var history = transfer.getStageHistory();
    for (int i = history.size() - 1; i >= 0; i--) {
      String details = history.get(i).details();
      if (details != null) {
        int start = details.indexOf("[reasonCode=");
        if (start >= 0) {
          int codeStart = start + "[reasonCode=".length();
          int end = details.indexOf(']', codeStart);
          if (end > codeStart) {
            String extracted = details.substring(codeStart, end).trim();
            if (!extracted.isBlank()) {
              return extracted;
            }
          }
        }
      }
    }
    return "REJECTED";
  }

  private PaymentCallOutcome sendLeg(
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
        if (traceRecorder != null) {
          String faultId =
              decision.matchedRule() != null
                  ? decision.matchedRule().faultId()
                  : decision.faultType().name();
          traceRecorder.recordFaultInjected(
              transactionId, stage, targetInstitutionId, faultId, clock.instant());
        }
        if (decision.faultType() == FaultType.TIMEOUT) {
          if (decision.behavior() == FaultBehavior.RESPONSE_LOST_AFTER_PROCESSING) {
            // Forward the payment leg so the participant processes it, then drop the response.
            ownedCalls.send(
                transfer,
                () -> {
                  try {
                    PaymentCallOutcome delivered =
                        participantClient.applyLeg(baseUrl, idempotencyKey, payload);
                    log.debug(
                        "RESPONSE_LOST_AFTER_PROCESSING forwarded leg tx={} stage={} target={} status={} reasonCode={}",
                        transactionId,
                        stage,
                        targetInstitutionId,
                        delivered != null ? delivered.status() : null,
                        delivered != null ? delivered.reasonCode() : null);
                  } catch (RuntimeException ex) {
                    log.warn(
                        "RESPONSE_LOST_AFTER_PROCESSING leg delivery failed tx={} stage={} target={}: {}",
                        transactionId,
                        stage,
                        targetInstitutionId,
                        ex.getMessage());
                  }
                  return null;
                });
          }
          long durationMs = System.currentTimeMillis() - start;
          PaymentCallOutcome outcome =
              PaymentCallOutcome.timedOut(
                  "Simulated timeout via fault injection on target " + targetInstitutionId);
          if (traceRecorder != null) {
            traceRecorder.recordOutboundCall(
                transactionId, stage, targetInstitutionId, payload, outcome, durationMs, callAt);
          }
          return outcome;
        } else if (decision.faultType() == FaultType.DELAY) {
          if (decision.delayMs() > 0) {
            try {
              Thread.sleep(decision.delayMs());
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
        } else if (decision.faultType() == FaultType.DUPLICATE_DELIVERY) {
          ownedCalls.send(
              transfer, () -> participantClient.applyLeg(baseUrl, idempotencyKey, payload));
        }
      }
    }

    PaymentCallOutcome outcome =
        ownedCalls.send(
            transfer, () -> participantClient.applyLeg(baseUrl, idempotencyKey, payload));
    long durationMs = System.currentTimeMillis() - start;
    if (traceRecorder != null) {
      traceRecorder.recordOutboundCall(
          transactionId, stage, targetInstitutionId, payload, outcome, durationMs, callAt);
    }
    return outcome;
  }

  private Transfer createAndReject(
      String transactionId,
      String networkId,
      String idempotencyKey,
      AccountRef from,
      AccountRef to,
      Money money,
      String reference,
      boolean settlesAuthorizationHold,
      String reasonCode,
      Emitter emitter,
      String details) {
    Instant now = clock.instant();
    Transfer transfer =
        Transfer.create(transactionId, networkId, idempotencyKey, from, to, money, reference, now);
    if (settlesAuthorizationHold) {
      transfer.useAuthorizationHoldSettlement();
    }
    transfer.reject("validate_routing", reasonCode, emitter, details, now);
    persistTransfer(transfer);

    if (traceRecorder != null) {
      traceRecorder.recordTogether(
          () -> {
            traceRecorder.recordStage(transactionId, "created", now);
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

  /** See {@link OwnedCalls#isUnderWay}. */
  public boolean isCallUnderWay(String transferId) {
    return ownedCalls.isUnderWay(transferId);
  }

  public void persistTransfer(Transfer transfer) {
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

  private void recordStateChange(
      Transfer transfer, String stage, TransferState fromState, TransferState toState) {
    if (traceRecorder != null) {
      traceRecorder.recordStateChange(transfer.getId(), stage, fromState, toState, clock.instant());
    }
  }

  private void recordResolution(
      Transfer transfer, String stage, TransferState toState, Instant at) {
    if (traceRecorder != null) {
      traceRecorder.recordStage(transfer.getId(), stage, at);
      traceRecorder.recordStateChange(transfer.getId(), stage, TransferState.UNKNOWN, toState, at);
    }
  }

  private TrackedUses trackFaultUses() {
    return faultService != null ? faultService.trackUses() : null;
  }

  private void recordLedgerDebit(Transfer transfer, String how) {
    recordLedgerLeg(
        transfer,
        "debit",
        JournalEntryType.STANDARD,
        null,
        transfer.getFrom(),
        LedgerService.TRANSFER_CLEARING,
        "Transfer debit " + how + " at " + transfer.getFrom().institutionId());
  }

  private void recordLedgerCredit(Transfer transfer, String how) {
    recordLedgerLeg(
        transfer,
        "credit",
        JournalEntryType.STANDARD,
        null,
        LedgerService.TRANSFER_CLEARING,
        transfer.getTo(),
        "Transfer credit " + how + " at " + transfer.getTo().institutionId());
  }

  private void recordLedgerReversal(Transfer transfer, Institution fromInst) {
    if (ledgerService == null || transfer.settlesAuthorizationHold()) {
      return;
    }
    String debitKey = transfer.getId() + ":debit";
    String debitEntryId =
        ledgerService
            .listEntriesForTransaction(
                SimulationRunContext.resolveRunId(runContext), transfer.getId())
            .stream()
            .filter(e -> debitKey.equals(e.idempotencyKey()))
            .map(JournalEntryView::id)
            .findFirst()
            .orElse(null);
    recordLedgerLeg(
        transfer,
        "reversal",
        JournalEntryType.REVERSAL,
        debitEntryId,
        LedgerService.TRANSFER_CLEARING,
        transfer.getFrom(),
        "Transfer debit reversal committed at " + fromInst.id());
  }

  private void recordLedgerLeg(
      Transfer transfer,
      String suffix,
      JournalEntryType entryType,
      String reversesEntryId,
      AccountRef debitAccount,
      AccountRef creditAccount,
      String description) {
    if (ledgerService == null || transfer.settlesAuthorizationHold()) {
      return;
    }
    ledgerService.postEntry(
        new PostJournalCommand(
            SimulationRunContext.resolveRunId(runContext),
            transfer.getId(),
            transfer.getId() + ":" + suffix,
            entryType,
            reversesEntryId,
            null,
            null,
            description,
            List.of(
                new PostingLine(debitAccount, PostingDirection.DEBIT, transfer.getMoney()),
                new PostingLine(creditAccount, PostingDirection.CREDIT, transfer.getMoney()))));
  }
}
