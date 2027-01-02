package io.github.mhnuk2007.finsim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.jayway.jsonpath.JsonPath;
import io.github.mhnuk2007.finsim.simulation.RunEnd;
import io.github.mhnuk2007.finsim.simulation.SimulationLifecycleService;
import io.github.mhnuk2007.finsim.simulation.SimulationRunContext;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmCallOutcome;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmDispenseRequestPayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmDispenseResponsePayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.PaymentCallOutcome;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** Issue #563: a request that names a run is executed in that run or not at all. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ExpectedRunIntegrationTests {

  private static final String AUTHORIZATIONS = "/api/v1/authorizations";
  private static final String TRANSFERS = "/api/v1/networks/sandbox/transfers";
  private static final String PAYMENT =
      """
      {"networkId":"sandbox","from":{"institutionId":"bank-a","accountReference":"ACC-1"},
       "to":{"institutionId":"bank-b","accountReference":"ACC-2"},
       "money":{"amount":"%s","currency":"USD"},"reference":"EXPECTED-RUN"}\
      """;
  private static final List<String> TABLES =
      List.of(
          "transfers",
          "transfer_trace_events",
          "atm_withdrawals",
          "authorizations",
          "authorization_captures",
          "authorization_events",
          "accounts",
          "journal_entries");

  @Value("${local.server.port}")
  int port;

  @Autowired SimulationLifecycleService lifecycle;
  @Autowired JdbcTemplate jdbc;
  @MockitoBean ParticipantClient participant;

  private final HttpClient http = HttpClient.newHttpClient();

  private record Operation(String path, String key, String body) {}

  @BeforeEach
  void startFromTheBaseline() throws Exception {
    lifecycle.resetToBaseline();
    when(participant.applyLeg(anyString(), anyString(), any()))
        .thenAnswer(call -> PaymentCallOutcome.completed(call.getArgument(1)));
    when(participant.dispenseCash(any(), any(), any()))
        .thenAnswer(
            call ->
                AtmCallOutcome.completed(
                    new AtmDispenseResponsePayload(
                        "DISPENSE_STATUS_CONFIRMED",
                        "atm-01",
                        call.getArgument(2, AtmDispenseRequestPayload.class).transactionId(),
                        "USD",
                        "10.00",
                        "10.00",
                        "0.00",
                        "DISPENSED",
                        null,
                        "SYNTHETIC")));
    var atm =
        new Operation(
            "/api/v1/institutions",
            "register-atm",
            """
            {"id":"atm-01","name":"Sample ATM","type":"ATM","baseUrl":"http://localhost:9005",
             "capabilities":["CASH_DISPENSE","STATUS_QUERY"]}\
            """);
    var member =
        new Operation(
            "/api/v1/networks/sandbox/members", "join-atm", "{\"institutionId\":\"atm-01\"}");
    assertThat(send(atm, null).statusCode()).isIn(200, 201);
    assertThat(send(member, null).statusCode()).isIn(200, 201);
  }

  @ParameterizedTest
  @EnumSource(RunEnd.class)
  @DisplayName("Issue #563: a request for an ended run is refused, and says what ended the run")
  void requestForAnEndedRunChangesAndSendsNothing(RunEnd endedBy) throws Exception {
    String authorizationId = authorize();
    String ended = runId();
    String snapshotId = lifecycle.captureSnapshot("open hold", null).snapshotId();
    switch (endedBy) {
      case RESET -> lifecycle.resetToBaseline();
      // The new run has the same hold under the same ID, so capture and void would succeed there.
      case SNAPSHOT_RESTORE -> lifecycle.restoreSnapshot(snapshotId);
      // What a restart and a replacement host with the restored database have in common.
      case RECOVERY -> lifecycle.initializeOnStartup();
    }
    String active = runId();
    assertThat(active).isNotEqualTo(ended);

    assertRefused(ended, endedBy, active, authorizationId);
    assertRefused("run-nobody-knows", RunEnd.RECOVERY, active, authorizationId);

    // Later runs do not change what is known about an earlier one.
    lifecycle.initializeOnStartup();
    lifecycle.resetToBaseline();
    assertRefused(ended, endedBy, runId(), authorizationId);
  }

  @ParameterizedTest
  @EnumSource(RunEnd.class)
  @DisplayName(
      "Issue #563: capture and void of a hold of an ended run are refused without a header")
  void holdOfAnEndedRunIsClosed(RunEnd endedBy) throws Exception {
    // The snapshot is older than the hold, so no later run has it.
    String snapshotId = lifecycle.captureSnapshot("no hold", null).snapshotId();
    String authorizationId = authorize();
    String ended = runId();
    Operation captured =
        new Operation(
            AUTHORIZATIONS + "/" + authorizationId + "/capture",
            "captured-before",
            "{\"amount\":\"5\"}");
    assertThat(send(captured, null).statusCode()).isEqualTo(200);
    switch (endedBy) {
      case RESET -> lifecycle.resetToBaseline();
      case SNAPSHOT_RESTORE -> lifecycle.restoreSnapshot(snapshotId);
      case RECOVERY -> lifecycle.initializeOnStartup();
    }

    List<Operation> operations = new ArrayList<>(operations(authorizationId).subList(3, 5));
    // The retry of a capture that was made: its answer is not replayed in another run.
    operations.add(captured);
    assertRefused(operations, null, ended, endedBy, runId());
    // The caller expects the active run, which does not have the hold.
    assertRefused(operations, runId(), ended, endedBy, runId());

    var unknown = send(new Operation(AUTHORIZATIONS + "/unknown/void", "unknown-hold", ""), null);
    assertThat(unknown.statusCode()).isEqualTo(404);
  }

  @Test
  @DisplayName("Issue #563: in the active run the header changes nothing")
  void requestForTheActiveRunIsExecutedAndReplayed() throws Exception {
    String authorizationId = authorize();
    String run = runId();
    for (Operation operation : operations(authorizationId)) {
      var first = send(operation, run);
      assertThat(first.statusCode()).as(operation.path()).isIn(200, 201);
      for (String header : new String[] {run, null}) {
        var replay = send(operation, header);
        assertThat(replay.statusCode()).as(operation.path()).isEqualTo(200);
        assertThat(paymentId(replay)).as(operation.path()).isEqualTo(paymentId(first));
      }
    }

    // Without the header the key belongs to the run that is active, as before.
    lifecycle.resetToBaseline();
    var payment = operations(authorizationId).getFirst();
    var next = send(payment, null);
    assertThat(next.statusCode()).isEqualTo(201);
    assertThat(JsonPath.<String>read(next.body(), "$.simulationRunId")).isEqualTo(runId());
  }

  @Test
  @DisplayName("Issue #563: capture and void work on the active copy of a restored hold only")
  void restoredHoldIsACopyOfItsOwn() throws Exception {
    String authorizationId = authorize();
    String ended = runId();
    lifecycle.restoreSnapshot(lifecycle.captureSnapshot("open hold", null).snapshotId());
    String active = runId();
    String before = hold(authorizationId, ended);
    assertThat(JsonPath.<String>read(before, "$.state")).isEqualTo("AUTHORIZED");

    for (Operation operation : operations(authorizationId).subList(3, 5)) { // capture, void
      assertThat(send(operation, ended).statusCode()).as(operation.path()).isEqualTo(409);
      var done = send(operation, active);
      assertThat(done.statusCode()).as(operation.path()).isEqualTo(200);
      assertThat(JsonPath.<String>read(done.body(), "$.simulationRunId")).isEqualTo(active);
    }
    assertThat(JsonPath.<String>read(hold(authorizationId, active), "$.state")).isEqualTo("VOIDED");
    assertThat(hold(authorizationId, ended)).isEqualTo(before);
  }

  @Test
  @DisplayName("Issue #563: a header that cannot be a run ID is an invalid request")
  void headerThatIsNoRunIdIsRefused() throws Exception {
    List<Operation> operations = operations(authorize());
    var before = stored();
    clearInvocations(participant);
    for (Operation operation : operations) {
      for (String header : List.of("", "  ", "r".repeat(65))) {
        var refused = send(operation, header);
        assertThat(refused.statusCode()).as("%s [%s]", operation.path(), header).isEqualTo(400);
        assertThat(JsonPath.<String>read(refused.body(), "$.code")).isEqualTo("INVALID_REQUEST");
      }
      var longest = send(operation, "r".repeat(64));
      assertThat(JsonPath.<String>read(longest.body(), "$.code")).isEqualTo("SIMULATION_RUN_ENDED");
    }
    assertThat(stored()).isEqualTo(before);
    verifyNoInteractions(participant);
  }

  @Test
  @DisplayName("Issue #563: no payment reaches another run while resets and restores go on")
  void racingResetsAndRestoresNeverMoveAPaymentToAnotherRun() throws Exception {
    String snapshotId = lifecycle.captureSnapshot("before the race", null).snapshotId();
    Map<String, String> named = new ConcurrentHashMap<>();
    Map<String, Integer> statuses = new ConcurrentHashMap<>();
    AtomicInteger executed = new AtomicInteger();
    AtomicInteger refused = new AtomicInteger();
    AtomicBoolean stop = new AtomicBoolean();

    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<?>> payers = new ArrayList<>();
      for (int payer = 0; payer < 4; payer++) {
        String prefix = "race-%d-".formatted(payer);
        String path = payer % 2 == 0 ? TRANSFERS : AUTHORIZATIONS;
        payers.add(
            threads.submit(
                () -> {
                  for (int i = 0; !stop.get(); i++) {
                    String run = runId();
                    // Several requests for one run, so that some of them outlive it.
                    for (int request = 0; request < 3; request++) {
                      var payment =
                          new Operation(
                              path, prefix + i + "-" + request, PAYMENT.formatted("0.01"));
                      named.put(payment.key(), run);
                      var answer = send(payment, run);
                      statuses.put(payment.key(), answer.statusCode());
                      if (answer.statusCode() == 201) {
                        assertThat(JsonPath.<String>read(answer.body(), "$.simulationRunId"))
                            .isEqualTo(run);
                        executed.incrementAndGet();
                      } else {
                        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(409);
                        String code = JsonPath.read(answer.body(), "$.code");
                        assertThat(code).isIn("SIMULATION_RUN_ENDED", "SIMULATION_BUSY");
                        if (code.equals("SIMULATION_RUN_ENDED")) {
                          assertThat(JsonPath.<String>read(answer.body(), "$.runEndedBy"))
                              .isIn("RESET", "SNAPSHOT_RESTORE");
                          refused.incrementAndGet();
                        }
                      }
                    }
                  }
                  return null;
                }));
      }
      try {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        for (int i = 0; i < 20 || executed.get() == 0 || refused.get() == 0; i++) {
          assertThat(System.nanoTime()).as("no request met a new run in time").isLessThan(deadline);
          if (i % 2 == 0) {
            lifecycle.resetToBaseline();
          } else {
            lifecycle.restoreSnapshot(snapshotId);
          }
          Thread.sleep(20);
        }
      } finally {
        stop.set(true);
      }
      for (Future<?> payer : payers) {
        payer.get(30, TimeUnit.SECONDS);
      }
    }

    Map<String, String> runOfKey = new ConcurrentHashMap<>();
    jdbc.query(
        "SELECT idempotency_key, simulation_run_id FROM transfers"
            + " WHERE idempotency_key LIKE 'race-%'",
        row -> {
          assertThat(runOfKey.put(row.getString(1), row.getString(2))).isNull();
        });
    jdbc.query(
        """
        SELECT idempotency_key, simulation_run_id FROM authorization_events
        WHERE operation = 'AUTHORIZE' AND idempotency_key LIKE 'race-%'
        """,
        row -> {
          assertThat(runOfKey.put(row.getString(1), row.getString(2))).isNull();
        });
    assertThat(runOfKey).hasSize(executed.get());
    runOfKey.forEach(
        (key, run) -> {
          assertThat(run).as(key).isEqualTo(named.get(key));
          assertThat(statuses.get(key)).as(key).isEqualTo(201);
        });
  }

  /** Every operation that takes the header, each with a key of its own. */
  private static List<Operation> operations(String authorizationId) {
    String authorization = AUTHORIZATIONS + "/" + authorizationId;
    return List.of(
        new Operation(TRANSFERS, "expected-transfer", PAYMENT.formatted("10")),
        new Operation(
            "/api/v1/networks/sandbox/atm/withdrawals",
            "expected-withdrawal",
            """
            {"from":{"institutionId":"bank-a","accountReference":"ACC-1"},"terminalId":"atm-01",
             "money":{"amount":"10.00","currency":"USD"},"reference":"EXPECTED-RUN"}\
            """),
        new Operation(AUTHORIZATIONS, "expected-authorize", PAYMENT.formatted("10")),
        new Operation(authorization + "/capture", "expected-capture", "{\"amount\":\"5\"}"),
        new Operation(authorization + "/void", "expected-void", ""));
  }

  private void assertRefused(String run, RunEnd endedBy, String active, String authorizationId)
      throws Exception {
    assertRefused(operations(authorizationId), run, run, endedBy, active);
  }

  private void assertRefused(
      List<Operation> operations, String header, String run, RunEnd endedBy, String active)
      throws Exception {
    var before = stored();
    clearInvocations(participant);
    for (Operation operation : operations) {
      var refused = send(operation, header);
      assertThat(refused.statusCode()).as(operation.path()).isEqualTo(409);
      assertThat(JsonPath.<Map<String, Object>>read(refused.body(), "$"))
          .as(operation.path())
          .containsEntry("code", "SIMULATION_RUN_ENDED")
          .containsEntry("runEndedBy", endedBy.name())
          .containsEntry("activeRunId", active);
      assertThat(JsonPath.<String>read(refused.body(), "$.message")).contains(run, active);
    }
    assertThat(stored()).isEqualTo(before);
    verifyNoInteractions(participant);
  }

  /** The content of every table that a payment, a withdrawal or a hold writes. */
  private List<String> stored() {
    return TABLES.stream()
        .map(
            table ->
                table
                    + jdbc.queryForObject(
                        "SELECT count(*) || md5(coalesce("
                            + "string_agg(t::text, '|' ORDER BY t::text), ''))"
                            + " FROM "
                            + table
                            + " t",
                        String.class))
        .toList();
  }

  private String authorize() throws Exception {
    var created =
        send(new Operation(AUTHORIZATIONS, "expected-hold", PAYMENT.formatted("100")), null);
    assertThat(created.statusCode()).isEqualTo(201);
    return JsonPath.read(created.body(), "$.authorizationId");
  }

  private String hold(String authorizationId, String run) throws Exception {
    var uri =
        URI.create(
            "http://localhost:%d%s/%s?simulationRunId=%s"
                .formatted(port, AUTHORIZATIONS, authorizationId, run));
    var found = http.send(HttpRequest.newBuilder(uri).build(), BodyHandlers.ofString());
    assertThat(found.statusCode()).isEqualTo(200);
    return found.body();
  }

  /** The transfer, withdrawal or capture that a request made, else the hold it is about. */
  private static String paymentId(HttpResponse<String> response) {
    Map<String, Object> body = JsonPath.read(response.body(), "$");
    return Stream.of("transactionId", "captureTransferId", "authorizationId")
        .filter(body::containsKey)
        .map(name -> name + "=" + body.get(name))
        .findFirst()
        .orElseThrow();
  }

  private String runId() {
    return lifecycle.status().activeRunId();
  }

  private HttpResponse<String> send(Operation operation, String run) throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + operation.path()))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", operation.key())
            .POST(BodyPublishers.ofString(operation.body()));
    if (run != null) {
      request.header(SimulationRunContext.EXPECTED_RUN_HEADER, run);
    }
    return http.send(request.build(), BodyHandlers.ofString());
  }
}
