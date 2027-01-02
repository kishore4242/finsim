package io.github.mhnuk2007.finsim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.mhnuk2007.finsim.core.PendingAction;
import io.github.mhnuk2007.finsim.core.Transfer;
import io.github.mhnuk2007.finsim.core.TransferState;
import io.github.mhnuk2007.finsim.faults.FaultRuleDto;
import io.github.mhnuk2007.finsim.faults.FaultService;
import io.github.mhnuk2007.finsim.ledger.LedgerService;
import io.github.mhnuk2007.finsim.registry.Capability;
import io.github.mhnuk2007.finsim.registry.InstitutionType;
import io.github.mhnuk2007.finsim.registry.RegisterInstitution;
import io.github.mhnuk2007.finsim.registry.Registry;
import io.github.mhnuk2007.finsim.sim.FaultBehavior;
import io.github.mhnuk2007.finsim.sim.FaultType;
import io.github.mhnuk2007.finsim.transfer.AtmWithdrawalDtos.AtmWithdrawalRequest;
import io.github.mhnuk2007.finsim.transfer.AtmWithdrawalService;
import io.github.mhnuk2007.finsim.transfer.TransferDtos.AccountRefDto;
import io.github.mhnuk2007.finsim.transfer.TransferDtos.CreateTransferRequest;
import io.github.mhnuk2007.finsim.transfer.TransferDtos.MoneyDto;
import io.github.mhnuk2007.finsim.transfer.TransferExceptions.TransferNotResolvableException;
import io.github.mhnuk2007.finsim.transfer.TransferService;
import io.github.mhnuk2007.finsim.transfer.internal.OwnedCalls;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmCallOutcome;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmDispenseRequestPayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmDispenseResponsePayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.LegRequestPayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.LegResponsePayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.PaymentCallOutcome;
import io.github.mhnuk2007.finsim.transfer.internal.TransferTraceRecorder;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Issue #585: a request that lost its transfer to another one moves no money and no cash. */
// Stale at once: what is shown here must not rest on a threshold longer than a call.
@SpringBootTest(properties = "finsim.transfer.stale-in-progress-after=PT0S")
@Import(TestcontainersConfiguration.class)
class ExecutionOwnershipTests {

  private static final String ATM = "atm-ownership";
  private static final Duration WAIT = Duration.ofSeconds(30);

  /** What a flow sends, posts and leaves on the payer's and the payee's account, in this order. */
  private record Effects(
      List<String> sent, List<String> posted, String payer, String payee, TransferState state) {}

  private static final Effects CREDITED =
      new Effects(
          List.of("debit", "credit"),
          List.of("credit", "debit"),
          "-200.00",
          "200.00",
          TransferState.COMPLETED);

  private static final Effects REVERSED =
      new Effects(
          List.of("debit", "credit", "rev"),
          List.of("debit", "reversal"),
          "0",
          "0",
          TransferState.REJECTED);

  private static final Effects PARTLY_PAID_OUT =
      new Effects(
          List.of("debit", "dispense", "adjustment"),
          List.of("adjustment", "debit", "dispense"),
          "-80.00",
          "80.00",
          TransferState.COMPLETED);

  private static final Effects NEVER_PAID_OUT =
      new Effects(
          List.of("debit", "adjustment"),
          List.of("adjustment", "debit"),
          "0",
          "0",
          TransferState.REJECTED);

  @MockitoBean ParticipantClient participantClient;
  @MockitoSpyBean TransferTraceRecorder recorder;
  @MockitoSpyBean OwnedCalls ownedCalls;
  @Autowired TransferService transfers;
  @Autowired AtmWithdrawalService withdrawals;
  @Autowired FaultService faults;
  @Autowired LedgerService ledger;
  @Autowired Registry registry;
  @Autowired JdbcTemplate jdbc;

  private final String key = "ownership-" + UUID.randomUUID();
  private final String account = "ACC-" + UUID.randomUUID();

  // The participants: what reached them, and what they answer when asked.
  private final List<String> sent = new CopyOnWriteArrayList<>();
  private final Map<String, String> legs = new ConcurrentHashMap<>();
  private final Map<String, AtmDispenseResponsePayload> dispensed = new ConcurrentHashMap<>();
  private final Set<String> rejected = ConcurrentHashMap.newKeySet();
  private volatile Consumer<String> whileOnItsWay = leg -> {};
  private volatile Runnable whileAskedForTheCredit = () -> {};
  private volatile Runnable whileAskedForTheDispense = () -> {};

  @BeforeEach
  void participantsKeepWhatTheyApplied() {
    faults.clearAll();
    registry.register(
        new RegisterInstitution(
            ATM,
            "Ownership ATM",
            InstitutionType.ATM,
            "http://localhost:9016",
            Set.of(Capability.CASH_DISPENSE, Capability.STATUS_QUERY)));
    registry.addMember("sandbox", ATM);

    when(participantClient.applyLeg(any(), any(), any()))
        .thenAnswer(
            call -> {
              LegRequestPayload leg = call.getArgument(2);
              String name = nameOf(call.getArgument(1));
              arrives(name);
              String status = rejected.contains(name) ? "REJECTED" : "COMPLETED";
              legs.put(leg.transactionId() + leg.direction(), status);
              return status.equals("REJECTED")
                  ? PaymentCallOutcome.rejected("AC04", "Account closed")
                  : PaymentCallOutcome.completed("ack");
            });
    when(participantClient.queryLegStatus(any(), any(), any()))
        .thenAnswer(
            call -> {
              String id = call.getArgument(1);
              String direction = call.getArgument(2);
              assertNoTransaction();
              if (direction.equals("CREDIT")) {
                whileAskedForTheCredit.run();
              }
              return Optional.ofNullable(legs.get(id + direction))
                  .map(
                      status ->
                          new LegResponsePayload(
                              id,
                              direction,
                              status,
                              status.equals("REJECTED") ? "AC04" : null,
                              "ack",
                              "SYNTHETIC"));
            });
    when(participantClient.dispenseCash(any(), any(), any()))
        .thenAnswer(
            call -> {
              arrives("dispense");
              var answer =
                  paidOut80(call.<AtmDispenseRequestPayload>getArgument(2).transactionId());
              dispensed.put(answer.transactionId(), answer);
              return AtmCallOutcome.completed(answer);
            });
    when(participantClient.queryAtmDispenseStatus(any(), any()))
        .thenAnswer(
            call -> {
              assertNoTransaction();
              whileAskedForTheDispense.run();
              return Optional.ofNullable(dispensed.get(call.<String>getArgument(1)));
            });
  }

  @AfterEach
  void tearDown() {
    faults.clearAll();
  }

  static Stream<Arguments> callsThatMoveMoneyOrCash() {
    Map<String, Effects> expected =
        Map.of(
            "DEBIT",
            new Effects(List.of(), List.of(), "0", "0", TransferState.REJECTED),
            "CREDIT",
            CREDITED,
            "REVERSAL",
            REVERSED,
            "ATM_DISPENSE",
            NEVER_PAID_OUT,
            "COMPENSATE_UNFULFILLED",
            PARTLY_PAID_OUT);
    return expected.entrySet().stream()
        .flatMap(
            call ->
                Stream.of(FaultType.DELAY, FaultType.TIMEOUT, FaultType.DUPLICATE_DELIVERY)
                    .map(fault -> Arguments.of(call.getKey(), fault, call.getValue())));
  }

  @ParameterizedTest(name = "{0} with {1}")
  @MethodSource("callsThatMoveMoneyOrCash")
  @DisplayName("A request overtaken before a call doesn't send it")
  void overtakenBeforeTheCall(String stage, FaultType fault, Effects expected) {
    boolean atm = stage.equals("ATM_DISPENSE") || stage.equals("COMPENSATE_UNFULFILLED");
    if (stage.equals("REVERSAL")) {
      rejected.add("credit");
    }
    register(stage, fault);
    onTheFault(this::resolveElsewhere);

    assertThatThrownBy(atm ? this::withdraw : this::transfer)
        .isInstanceOf(OptimisticLockingFailureException.class);

    assertSettled(expected, atm);
  }

  @Test
  @DisplayName("A request overtaken before the withdrawal is debited doesn't send the debit")
  void overtakenBeforeTheDebitOfAWithdrawal() {
    register("DEBIT", FaultType.DELAY);
    onTheFault(this::resolveElsewhere);

    assertThatThrownBy(this::withdraw).isInstanceOf(OptimisticLockingFailureException.class);

    assertSettled(new Effects(List.of(), List.of(), "0", "0", TransferState.REJECTED), true);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("callsThatFinish")
  @DisplayName("A request can't be overtaken while its call is on its way")
  void callOnItsWayIsNotOvertaken(String call, Effects expected) {
    boolean atm = call.equals("dispense") || call.equals("adjustment");
    if (call.equals("rev")) {
      rejected.add("credit");
    }
    List<String> answers = new CopyOnWriteArrayList<>();
    onItsWay(call, () -> answers.add(elsewhere(this::resolveOrRefuse).join()));

    assertThat((atm ? withdraw() : transfer()).getState()).isEqualTo(expected.state());

    // A reversal is saved as UNKNOWN before it is sent.
    assertThat(answers).containsExactly(call.equals("rev") ? "UNKNOWN" : "refused");
    verify(participantClient, never()).queryLegStatus(any(), any(), any());
    verify(participantClient, never()).queryAtmDispenseStatus(any(), any());
    assertSettled(expected, atm);
  }

  static Stream<Arguments> callsThatFinish() {
    Effects settled =
        new Effects(
            List.of("debit", "credit"),
            List.of("settle"),
            "-200.00",
            "200.00",
            TransferState.COMPLETED);
    return Stream.of(
        Arguments.of("debit", settled),
        Arguments.of("credit", settled),
        Arguments.of("rev", REVERSED),
        Arguments.of("dispense", PARTLY_PAID_OUT),
        Arguments.of("adjustment", PARTLY_PAID_OUT));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @DisplayName("A second resolution changes nothing while the call of the first is on its way")
  void secondResolutionWhileTheFirstSends(boolean atm) {
    register(atm ? "ATM_DISPENSE" : "CREDIT", FaultType.TIMEOUT, FaultBehavior.BEFORE_PROCESSING);
    assertThat((atm ? withdraw() : transfer()).getState()).isEqualTo(TransferState.UNKNOWN);
    List<String> answers = new CopyOnWriteArrayList<>();
    onItsWay(
        atm ? "adjustment" : "credit", () -> answers.add(elsewhere(this::resolveOrRefuse).join()));

    assertThat(transfers.resolveTransfer(id()).getState().isTerminal()).isTrue();

    assertThat(answers).containsExactly("UNKNOWN");
    assertSettled(atm ? NEVER_PAID_OUT : CREDITED, atm);
  }

  @Test
  @DisplayName("A payment overtaken after its credit was answered posts nothing")
  void overtakenBeforeTheCreditIsSaved() {
    onceRecorded(
        recorded -> {
          assertThat(legs).containsKey(id() + "CREDIT");
          resolveElsewhere();
          return recorded.callRealMethod();
        },
        recorder ->
            recorder.recordOutboundCall(
                anyString(), eq("credit_destination"), any(), any(), any(), anyLong(), any()));

    assertThatThrownBy(this::transfer).isInstanceOf(OptimisticLockingFailureException.class);

    assertSettled(CREDITED, false);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @DisplayName("A request overtaken between two deliveries of a call sends no second one")
  void overtakenBetweenTwoDeliveries(boolean atm) {
    register(atm ? "ATM_DISPENSE" : "CREDIT", FaultType.DUPLICATE_DELIVERY);
    doAnswer(
            delivery -> {
              Object answer = delivery.callRealMethod();
              if (sent.contains(atm ? "dispense" : "credit")) {
                doCallRealMethod().when(ownedCalls).send(any(), any());
                resolveElsewhere();
              }
              return answer;
            })
        .when(ownedCalls)
        .send(any(), any());

    assertThatThrownBy(atm ? this::withdraw : this::transfer)
        .isInstanceOf(OptimisticLockingFailureException.class);

    assertSettled(atm ? PARTLY_PAID_OUT : CREDITED, atm);
  }

  @Test
  @DisplayName("A payment that can't be saved after its posting keeps no posting")
  void failedSaveOfAPaymentPostsNothing() {
    onceRecorded(
        recorded -> {
          assertThat(posted()).containsExactly("settle");
          throw new IllegalStateException("no event");
        },
        recorder ->
            recorder.recordStateChange(
                anyString(), any(), any(), eq(TransferState.COMPLETED), any()));

    assertThatThrownBy(this::transfer).hasMessage("no event");

    assertEffects(
        new Effects(List.of("debit", "credit"), List.of(), "0", "0", TransferState.IN_PROGRESS),
        false);
    assertThat(transfers.resolveTransfer(id()).getState()).isEqualTo(TransferState.COMPLETED);
    assertSettled(CREDITED, false);
  }

  @Test
  @DisplayName("A withdrawal that can't be saved after its posting keeps neither it nor the cash")
  void failedSaveOfAWithdrawalPostsNothing() {
    onceRecorded(
        recorded -> {
          assertThat(posted()).containsExactly("debit", "dispense");
          throw new IllegalStateException("no event");
        },
        recorder -> recorder.recordStage(anyString(), eq("DISPENSE_STATUS_CONFIRMED"), any()));

    assertThatThrownBy(this::withdraw).hasMessage("no event");

    assertThat(withdrawals.getWithdrawal(id()).hardwareState()).isEqualTo("PENDING");
    assertEffects(
        new Effects(
            List.of("debit", "dispense"),
            List.of("debit"),
            "-200.00",
            "0",
            TransferState.IN_PROGRESS),
        true);
    assertThat(transfers.resolveTransfer(id()).getState()).isEqualTo(TransferState.COMPLETED);
    assertSettled(PARTLY_PAID_OUT, true);
  }

  @Test
  @DisplayName("Two resolutions of a payment at once send and post one credit")
  void paymentResolvedTwiceAtOnce() {
    register("CREDIT", FaultType.TIMEOUT, FaultBehavior.BEFORE_PROCESSING);
    assertThat(transfer().getState()).isEqualTo(TransferState.UNKNOWN);
    CyclicBarrier bothAsked = new CyclicBarrier(2);
    whileAskedForTheCredit = () -> awaitOther(bothAsked);

    resolveTwiceAtOnce();

    assertSettled(CREDITED, false);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @DisplayName("Two resolutions of a withdrawal at once send and post one compensation")
  void withdrawalResolvedTwiceAtOnce(boolean paidOut) {
    register("ATM_DISPENSE", FaultType.TIMEOUT, FaultBehavior.BEFORE_PROCESSING);
    assertThat(withdraw().getState()).isEqualTo(TransferState.UNKNOWN);
    if (paidOut) {
      dispensed.put(id(), paidOut80(id()));
    }
    CyclicBarrier bothAsked = new CyclicBarrier(2);
    whileAskedForTheDispense = () -> awaitOther(bothAsked);

    resolveTwiceAtOnce();

    assertSettled(
        paidOut
            ? new Effects(
                List.of("debit", "adjustment"),
                List.of("adjustment", "debit", "dispense"),
                "-80.00",
                "80.00",
                TransferState.COMPLETED)
            : NEVER_PAID_OUT,
        true);
  }

  @Test
  @DisplayName("A confirmation saves the outcome, then sends the compensation outside of it")
  void confirmationSendsTheCompensationOutsideATransaction() {
    register("ATM_DISPENSE", FaultType.TIMEOUT, FaultBehavior.BEFORE_PROCESSING);
    assertThat(withdraw().getState()).isEqualTo(TransferState.UNKNOWN);
    AtomicReference<String> pending = new AtomicReference<>();
    whileOnItsWay = leg -> pending.set(elsewhere(this::pendingAction).join());

    withdrawals.confirmDispense(id(), paidOut80(id()));

    assertThat(pending).hasValue("COMPENSATE_UNFULFILLED");
    Effects settled =
        new Effects(
            List.of("debit", "adjustment"),
            List.of("adjustment", "debit", "dispense"),
            "-80.00",
            "80.00",
            TransferState.COMPLETED);
    assertEffects(settled, true);
    withdrawals.confirmDispense(id(), paidOut80(id()));
    assertEffects(settled, true);
  }

  @Test
  @DisplayName("A credit that /resolve sends and the bank rejects is saved before the reversal")
  void rejectedCreditIsSavedBeforeItsReversal() {
    register("CREDIT", FaultType.TIMEOUT, FaultBehavior.BEFORE_PROCESSING);
    assertThat(transfer().getState()).isEqualTo(TransferState.UNKNOWN);
    rejected.add("credit");
    AtomicReference<String> pending = new AtomicReference<>();
    whileOnItsWay =
        leg -> {
          if (leg.equals("rev")) {
            pending.set(elsewhere(this::pendingAction).join());
          }
        };

    assertThat(transfers.resolveTransfer(id()).getReasonCode()).isEqualTo("AC04");

    assertThat(pending).hasValue("REVERSE_DEBIT");
    assertEffects(REVERSED, false);
  }

  @Test
  @DisplayName("A compensation that the bank rejects at once leaves the withdrawal to a person")
  void rejectedCompensationNeedsReview() {
    rejected.add("adjustment");

    Transfer withdrawal = withdraw();

    assertThat(withdrawal.getState()).isEqualTo(TransferState.UNKNOWN);
    assertThat(withdrawal.getPendingAction()).isEqualTo(PendingAction.COMPENSATE_UNFULFILLED);
    assertThat(withdrawal.isNeedsManualReview()).isTrue();
    assertThat(withdrawals.getWithdrawal(id()).reasonCode()).isEqualTo("AC04");
  }

  private void arrives(String name) {
    assertNoTransaction();
    whileOnItsWay.accept(name);
    sent.add(name);
  }

  private static void assertNoTransaction() {
    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
  }

  /** {@code debit}, {@code credit}, {@code rev} or {@code adjustment}. */
  private static String nameOf(String idempotencyKey) {
    return idempotencyKey.startsWith("finsim:adjustment:")
        ? "adjustment"
        : idempotencyKey.substring(idempotencyKey.lastIndexOf('-') + 1);
  }

  private void register(String stage, FaultType type) {
    register(
        stage,
        type,
        type == FaultType.TIMEOUT
            ? FaultBehavior.RESPONSE_LOST_AFTER_PROCESSING
            : FaultBehavior.BEFORE_PROCESSING);
  }

  private void register(String stage, FaultType type, FaultBehavior behavior) {
    String target =
        switch (stage) {
          case "CREDIT" -> "bank-b";
          case "ATM_DISPENSE" -> ATM;
          default -> "bank-a";
        };
    Integer delayMs = type == FaultType.DELAY ? 1 : null;
    faults.register(new FaultRuleDto(null, target, type, delayMs, 1.0, 1, null, stage, behavior));
  }

  /** FinSim records a fault before the delay or the call that it changes. */
  private void onTheFault(Runnable meanwhile) {
    doAnswer(
            recorded -> {
              Object result = recorded.callRealMethod();
              assertThat(CompletableFuture.runAsync(meanwhile)).succeedsWithin(WAIT);
              return result;
            })
        .when(recorder)
        .recordFaultInjected(anyString(), anyString(), anyString(), anyString(), any());
  }

  /** Runs {@code meanwhile} once, when the call has left FinSim and hasn't reached its bank yet. */
  private void onItsWay(String call, Runnable meanwhile) {
    whileOnItsWay =
        leg -> {
          if (leg.equals(call)) {
            whileOnItsWay = other -> {};
            meanwhile.run();
          }
        };
  }

  private void onceRecorded(Answer<?> answer, Consumer<TransferTraceRecorder> event) {
    event.accept(doAnswer(answer).doCallRealMethod().when(recorder));
  }

  private String resolveOrRefuse() {
    try {
      return transfers.resolveTransfer(id()).getState().name();
    } catch (TransferNotResolvableException ex) {
      return "refused";
    }
  }

  private static <T> CompletableFuture<T> elsewhere(Supplier<T> work) {
    return CompletableFuture.supplyAsync(work).orTimeout(WAIT.toSeconds(), TimeUnit.SECONDS);
  }

  private void resolveElsewhere() {
    assertThat(elsewhere(() -> transfers.resolveTransfer(id())))
        .succeedsWithin(WAIT)
        .satisfies(transfer -> assertThat(transfer.getState().isTerminal()).isTrue());
  }

  private void resolveTwiceAtOnce() {
    var first = elsewhere(() -> transfers.resolveTransfer(id()));
    var second = elsewhere(() -> transfers.resolveTransfer(id()));
    assertThat(CompletableFuture.allOf(first, second)).succeedsWithin(WAIT);
  }

  private static void awaitOther(CyclicBarrier barrier) {
    try {
      barrier.await(WAIT.toSeconds(), TimeUnit.SECONDS);
    } catch (Exception ex) {
      throw new IllegalStateException(ex);
    }
  }

  private void assertEffects(Effects expected, boolean atm) {
    String payee = atm ? "TERMINAL" : account;
    assertThat(sent).isEqualTo(expected.sent());
    assertThat(posted()).isEqualTo(expected.posted());
    assertThat(moved("bank-a", account)).isEqualByComparingTo(expected.payer());
    assertThat(moved(atm ? ATM : "bank-b", payee)).isEqualByComparingTo(expected.payee());
    assertThat(transfers.getTransfer(id()).getState()).isEqualTo(expected.state());
  }

  /**
   * {@code <transfer>:settle} is {@code settle}. Sees what the transaction it runs in has posted.
   */
  private List<String> posted() {
    String run =
        jdbc.queryForObject(
            "select simulation_run_id from transfers where id = ?", String.class, id());
    return ledger.listEntriesForTransaction(run, id()).stream()
        .map(entry -> entry.idempotencyKey().split(":")[1])
        .sorted()
        .toList();
  }

  private BigDecimal moved(String institution, String reference) {
    return jdbc.queryForObject(
        """
        select coalesce(sum(case p.direction when 'CREDIT' then p.amount else -p.amount end), 0)
          from journal_postings p
          join journal_entries e on e.id = p.journal_entry_id
          join accounts a on a.id = p.account_id
         where e.transaction_id = ? and a.institution_id = ? and a.account_reference = ?
        """,
        BigDecimal.class,
        id(),
        institution,
        reference);
  }

  /** The expected effects, also after another {@code /resolve} and the same request again. */
  private void assertSettled(Effects expected, boolean atm) {
    assertEffects(expected, atm);
    assertThat(transfers.resolveTransfer(id()).getState()).isEqualTo(expected.state());
    assertThat((atm ? withdraw() : transfer()).getState()).isEqualTo(expected.state());
    assertEffects(expected, atm);
  }

  private String id() {
    return jdbc.queryForObject(
        "select id from transfers where idempotency_key = ?", String.class, key);
  }

  private String pendingAction() {
    return jdbc.queryForObject(
        "select pending_action from transfers where id = ?", String.class, id());
  }

  private Transfer transfer() {
    return transfers
        .executeTransfer(
            "sandbox",
            key,
            new CreateTransferRequest(
                new AccountRefDto("bank-a", account),
                new AccountRefDto("bank-b", account),
                new MoneyDto("200.00", "USD"),
                "OWNERSHIP"))
        .transfer();
  }

  private Transfer withdraw() {
    return withdrawals
        .executeWithdrawal(
            "sandbox",
            key,
            new AtmWithdrawalRequest(
                new AccountRefDto("bank-a", account),
                ATM,
                new MoneyDto("200.00", "USD"),
                "OWNERSHIP"))
        .transfer();
  }

  private static AtmDispenseResponsePayload paidOut80(String id) {
    return new AtmDispenseResponsePayload(
        "DISPENSE_STATUS_CONFIRMED",
        ATM,
        id,
        "USD",
        "200.00",
        "80.00",
        "120.00",
        "PARTIALLY_DISPENSED",
        "ATM_HARDWARE_FAULT",
        "SYNTHETIC");
  }
}
