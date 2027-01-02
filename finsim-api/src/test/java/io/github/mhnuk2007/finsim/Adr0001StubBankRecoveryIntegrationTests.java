package io.github.mhnuk2007.finsim;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.mhnuk2007.finsim.core.PendingAction;
import io.github.mhnuk2007.finsim.core.StageOutcome;
import io.github.mhnuk2007.finsim.core.Transfer;
import io.github.mhnuk2007.finsim.faults.FaultService;
import io.github.mhnuk2007.finsim.ledger.LedgerDtos.LedgerAuditReport;
import io.github.mhnuk2007.finsim.ledger.LedgerService;
import io.github.mhnuk2007.finsim.simulation.SimulationLifecycleService;
import io.github.mhnuk2007.finsim.simulation.SimulationRunContext;
import io.github.mhnuk2007.finsim.transfer.internal.AtmWithdrawalEntity;
import io.github.mhnuk2007.finsim.transfer.internal.AtmWithdrawalRepository;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient;
import io.github.mhnuk2007.finsim.transfer.internal.TransferPersistenceHelper;
import io.github.mhnuk2007.finsim.transfer.internal.TransferRepository;
import io.github.mhnuk2007.finsim.transfer.internal.TransferStageRepository;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.util.ReflectionTestUtils;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class Adr0001StubBankRecoveryIntegrationTests {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String LOST_REPLY = "RESPONSE_LOST_AFTER_PROCESSING";
  private static final StatusReply MISSING =
      new StatusReply(404, "{\"code\":\"LEG_NOT_FOUND\",\"message\":\"missing\"}");

  @Value("${local.server.port}")
  int port;

  @Autowired FaultService faultService;
  @Autowired LedgerService ledgerService;
  @Autowired SimulationLifecycleService lifecycle;
  @Autowired SimulationRunContext runContext;
  @Autowired TransferRepository transferRepository;
  @Autowired TransferStageRepository stageRepository;
  @Autowired TransferPersistenceHelper persistenceHelper;
  @Autowired AtmWithdrawalRepository withdrawalRepository;
  @Autowired ParticipantClient participantClient;

  private final HttpClient http = HttpClient.newHttpClient();
  private final List<String> orderedStatusCalls = Collections.synchronizedList(new ArrayList<>());
  private StubBank bankA;
  private StubBank bankB;
  private StubBank atm;
  private String bankAId;
  private String bankBId;
  private String atmId;
  private String networkId;

  @BeforeEach
  void setUp() throws Exception {
    faultService.clearAll();
    orderedStatusCalls.clear();
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    bankAId = "stub-bank-a-" + suffix;
    bankBId = "stub-bank-b-" + suffix;
    atmId = "stub-atm-" + suffix;
    networkId = "adr0001-net-" + suffix;

    bankA = new StubBank("bank-a", Map.of("ACC-1", new BigDecimal("1000.00")), orderedStatusCalls);
    bankB = new StubBank("bank-b", Map.of("ACC-2", new BigDecimal("500.00")), orderedStatusCalls);

    atm = new StubBank("atm", Map.of(), orderedStatusCalls);

    registerInstitution(bankAId, "Stub Bank A", bankA.baseUrl());
    registerInstitution(bankBId, "Stub Bank B", bankB.baseUrl());
    registerInstitution(atmId, "Stub ATM", atm.baseUrl(), "ATM", "CASH_DISPENSE", "STATUS_QUERY");
    createNetwork(networkId, List.of(bankAId, bankBId, atmId));
  }

  @AfterEach
  void tearDown() {
    faultService.clearAll();
    if (bankA != null) {
      bankA.close();
    }
    if (bankB != null) {
      bankB.close();
    }
    if (atm != null) {
      atm.close();
    }
  }

  private JsonNode loadSharedFixture() throws IOException {
    Path direct = Path.of("contract/fixtures/adr0001-unknown-recovery-cases.json");
    Path parent = Path.of("../contract/fixtures/adr0001-unknown-recovery-cases.json");
    return MAPPER.readTree((Files.exists(direct) ? direct : parent).toFile());
  }

  @Test
  @DisplayName(
      "Issue #301: Runs shared ADR 0001 four-case recovery fixture against real Spring Boot + StubBanks")
  void executesSharedFourCaseFixtureAgainstRealStubBanks() throws Exception {
    JsonNode root = loadSharedFixture();
    JsonNode transferNode = root.path("transfer");
    String fromAcc = transferNode.path("from").path("accountReference").asText();
    String toAcc = transferNode.path("to").path("accountReference").asText();
    String amount = transferNode.path("money").path("amount").asText();
    String currency = transferNode.path("money").path("currency").asText();
    String reference = transferNode.path("reference").asText();

    for (JsonNode testCase : root.path("cases")) {
      String caseId = testCase.path("id").asText();
      faultService.clearAll();
      orderedStatusCalls.clear();
      bankA.reset(Map.of("ACC-1", new BigDecimal("1000.00")));
      bankB.reset(Map.of("ACC-2", new BigDecimal("500.00")));

      JsonNode faultNode = testCase.path("fault");
      String targetInstId = "bank-a".equals(faultNode.path("target").asText()) ? bankAId : bankBId;
      addFault(
          targetInstId,
          faultNode.path("type").asText(),
          faultNode.path("stage").asText(),
          faultNode.path("behavior").asText(),
          faultNode.path("times").asInt());

      String idemKey = "key-301-" + caseId + "-" + UUID.randomUUID();
      String payload = transferJson(bankAId, fromAcc, bankBId, toAcc, amount, currency, reference);

      HttpResponse<String> createRes = postTransfer(networkId, idemKey, payload);
      assertThat(createRes.statusCode()).as(caseId).isEqualTo(201);
      String txId = JsonPath.read(createRes.body(), "$.transactionId");

      JsonNode initialNode = testCase.path("initialTransfer");
      assertThat(JsonPath.<String>read(createRes.body(), "$.state"))
          .as(caseId)
          .isEqualTo(initialNode.path("state").asText());
      assertThat(JsonPath.<String>read(createRes.body(), "$.pendingAction"))
          .as(caseId)
          .isEqualTo(initialNode.path("pendingAction").asText());
      assertThat(bankA.balance("ACC-1"))
          .as(caseId)
          .isEqualByComparingTo(initialNode.path("balances").path("bank-a:ACC-1").asText());
      assertThat(bankB.balance("ACC-2"))
          .as(caseId)
          .isEqualByComparingTo(initialNode.path("balances").path("bank-b:ACC-2").asText());

      // Retry while UNKNOWN must return 409 RECONCILIATION_REQUIRED
      HttpResponse<String> blockedRetry = postTransfer(networkId, idemKey, payload);
      assertThat(blockedRetry.statusCode()).as(caseId).isEqualTo(409);
      assertThat(JsonPath.<String>read(blockedRetry.body(), "$.code"))
          .isEqualTo("RECONCILIATION_REQUIRED");

      // Resolve via real HTTP calls to StubBanks
      HttpResponse<String> resolveRes = postResolve(txId);
      assertThat(resolveRes.statusCode()).as(caseId).isEqualTo(200);

      JsonNode resolveNode = testCase.path("resolve");
      assertThat(JsonPath.<String>read(resolveRes.body(), "$.state"))
          .as(caseId)
          .isEqualTo(resolveNode.path("expectedState").asText());
      assertThat(JsonPath.<String>read(resolveRes.body(), "$.pendingAction"))
          .as(caseId)
          .isEqualTo(resolveNode.path("expectedPendingAction").asText());
      assertThat(JsonPath.<Boolean>read(resolveRes.body(), "$.needsManualReview"))
          .as(caseId)
          .isEqualTo(resolveNode.path("expectedNeedsManualReview").asBoolean());

      if (resolveNode.path("expectedReasonCode").isNull()) {
        assertThat((String) JsonPath.read(resolveRes.body(), "$.reasonCode")).as(caseId).isNull();
      } else {
        assertThat(JsonPath.<String>read(resolveRes.body(), "$.reasonCode"))
            .as(caseId)
            .isEqualTo(resolveNode.path("expectedReasonCode").asText());
      }
      if (resolveNode.path("expectedEmittedBy").isNull()) {
        assertThat((String) JsonPath.read(resolveRes.body(), "$.emittedBy")).as(caseId).isNull();
      } else {
        assertThat(JsonPath.<String>read(resolveRes.body(), "$.emittedBy"))
            .as(caseId)
            .isEqualTo(resolveNode.path("expectedEmittedBy").asText());
      }

      // Assert exact ordered status calls recorded by stub HTTP servers
      List<String> expectedCalls = new ArrayList<>();
      for (JsonNode c : resolveNode.path("expectedStatusCalls")) {
        expectedCalls.add(
            c.path("target").asText()
                + ":"
                + c.path("leg").asText()
                + ":"
                + c.path("httpStatus").asInt());
      }
      assertThat(orderedStatusCalls)
          .as("ordered status calls for %s", caseId)
          .containsExactlyElementsOf(expectedCalls);

      // Assert exact balances & per-leg counts
      assertThat(bankA.balance("ACC-1"))
          .as(caseId)
          .isEqualByComparingTo(resolveNode.path("expectedBalances").path("bank-a:ACC-1").asText());
      assertThat(bankB.balance("ACC-2"))
          .as(caseId)
          .isEqualByComparingTo(resolveNode.path("expectedBalances").path("bank-b:ACC-2").asText());

      JsonNode effectsNode = resolveNode.path("expectedEffects");
      assertThat(bankA.debitCount()).as(caseId).isEqualTo(effectsNode.path("debitCount").asInt());
      assertThat(bankB.creditCount()).as(caseId).isEqualTo(effectsNode.path("creditCount").asInt());
      assertThat(bankA.reversalCount())
          .as(caseId)
          .isEqualTo(effectsNode.path("reversalCount").asInt());

      // Key replay after resolution must return 200 OK and leave balances untouched
      HttpResponse<String> replayRes = postTransfer(networkId, idemKey, payload);
      assertThat(replayRes.statusCode()).as(caseId).isEqualTo(200);
      assertThat(JsonPath.<String>read(replayRes.body(), "$.transactionId")).isEqualTo(txId);
      assertThat(JsonPath.<String>read(replayRes.body(), "$.state"))
          .isEqualTo(resolveNode.path("expectedState").asText());
      assertThat(bankA.balance("ACC-1"))
          .as(caseId)
          .isEqualByComparingTo(resolveNode.path("expectedBalances").path("bank-a:ACC-1").asText());
      assertThat(bankB.balance("ACC-2"))
          .as(caseId)
          .isEqualByComparingTo(resolveNode.path("expectedBalances").path("bank-b:ACC-2").asText());
    }

    LedgerAuditReport audit = ledgerService.auditRunBalances(runContext.activeRunId());
    assertThat(audit.balancedAcrossAllAccounts()).isTrue();
    assertThat(audit.discrepancies()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"DEBIT", "CREDIT"})
  void inconclusiveQueriesNeverAuthorizeAnotherPayment(String leg) throws Exception {
    boolean debit = leg.equals("DEBIT");
    addFault(debit ? bankAId : bankBId, "TIMEOUT", leg, "RESPONSE_LOST_AFTER_PROCESSING", 1);
    HttpResponse<String> created =
        postTransfer(
            networkId,
            "key-305-" + UUID.randomUUID(),
            transferJson(bankAId, "ACC-1", bankBId, "ACC-2", "100.00", "USD", "LOST-REPLY"));
    assertThat(created.statusCode()).isEqualTo(201);
    assertThat(JsonPath.<String>read(created.body(), "$.state")).isEqualTo("UNKNOWN");
    String id = JsonPath.read(created.body(), "$.transactionId");

    StubBank target = debit ? bankA : bankB;
    for (StatusReply reply :
        List.of(
            new StatusReply(200, ""),
            new StatusReply(204, ""),
            new StatusReply(200, "{"),
            new StatusReply(
                404,
                """
                {"code":"NOT_FOUND","message":"No such route"}
                """),
            new StatusReply(
                200,
                """
                {"transactionId":"other","direction":"%s",
                 "status":"COMPLETED","provenance":"SYNTHETIC"}
                """
                    .formatted(leg)))) {
      target.nextReply = reply;
      orderedStatusCalls.clear();
      HttpResponse<String> resolved = postResolve(id);
      assertThat(resolved.statusCode()).isEqualTo(200);
      JsonNode result = MAPPER.readTree(resolved.body());
      assertThat(result.path("state").asText()).as(reply.toString()).isEqualTo("UNKNOWN");
      assertThat(result.path("pendingAction").asText()).isEqualTo(debit ? "NONE" : "RETRY_CREDIT");
      JsonNode history = result.path("stageHistory");
      JsonNode last = history.get(history.size() - 1);
      assertThat(last.path("stage").asText()).isEqualTo(debit ? "query_debit" : "query_credit");
      assertThat(last.path("details").asText()).contains("Failed to query");
      if (debit) {
        assertThat(orderedStatusCalls).containsExactly("bank-a:DEBIT:" + reply.status());
        assertThat(bankB.postKeys).isEmpty();
      } else {
        assertThat(orderedStatusCalls)
            .containsExactly("bank-a:DEBIT:200", "bank-b:CREDIT:" + reply.status());
        assertThat(bankB.postKeys).containsExactly(id + "-credit");
      }
      assertThat(bankA.postKeys).containsExactly(id + "-debit");
      assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("900.00");
      assertThat(bankB.balance("ACC-2")).isEqualByComparingTo(debit ? "500.00" : "600.00");
    }

    // Once the status is authoritative, a genuinely missing credit can be sent exactly once.
    assertThat(JsonPath.<String>read(postResolve(id).body(), "$.state")).isEqualTo("COMPLETED");
    assertThat(bankA.postKeys).containsExactly(id + "-debit");
    assertThat(bankB.postKeys).containsExactly(id + "-credit");
    assertThat(bankB.balance("ACC-2")).isEqualByComparingTo("600.00");
  }

  @Test
  @DisplayName(
      "Issue #301: StubBank covers pending ACCEPTED, 503 unavailable status, explicit AC04 refusal, and lost reversal ACK")
  void coversPendingUnavailableExplicitRefusalAndLostReversalReplyWithStubBanks() throws Exception {
    // 1. Debit RESPONSE_LOST_AFTER_PROCESSING, then 503 on DEBIT GET -> ACCEPTED on CREDIT GET ->
    // completes once
    addFault(bankAId, "TIMEOUT", "DEBIT", "RESPONSE_LOST_AFTER_PROCESSING", 1);
    bankA.nextReply =
        new StatusReply(
            503,
            """
            {"code":"UNAVAILABLE","message":"Temporary 503"}
            """);

    String idem1 = "key-301-edge-" + UUID.randomUUID();
    HttpResponse<String> created =
        postTransfer(
            networkId,
            idem1,
            transferJson(bankAId, "ACC-1", bankBId, "ACC-2", "100.00", "USD", "EDGE-PENDING"));
    assertThat(created.statusCode()).isEqualTo(201);
    String txId1 = JsonPath.read(created.body(), "$.transactionId");
    assertThat(JsonPath.<String>read(created.body(), "$.state")).isEqualTo("UNKNOWN");
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("900.00");

    // 503 on DEBIT status query leaves UNKNOWN without touching bank-b
    HttpResponse<String> unavail = postResolve(txId1);
    assertThat(unavail.statusCode()).isEqualTo(200);
    assertThat(JsonPath.<String>read(unavail.body(), "$.state")).isEqualTo("UNKNOWN");
    assertThat(bankB.creditCount()).isZero();

    // DEBIT succeeds (200 COMPLETED), CREDIT returns 200 ACCEPTED -> stays UNKNOWN (RETRY_CREDIT)
    bankB.nextReply =
        new StatusReply(
            200,
            """
            {"transactionId":"%s","direction":"CREDIT",
             "status":"ACCEPTED","provenance":"SYNTHETIC"}
            """
                .formatted(txId1));
    HttpResponse<String> pending = postResolve(txId1);
    assertThat(pending.statusCode()).isEqualTo(200);
    assertThat(JsonPath.<String>read(pending.body(), "$.state")).isEqualTo("UNKNOWN");
    assertThat(JsonPath.<String>read(pending.body(), "$.pendingAction")).isEqualTo("RETRY_CREDIT");
    assertThat(bankB.creditCount()).isZero();

    // Final resolve: CREDIT returns 404 -> resends CREDIT -> COMPLETED 900 / 600
    HttpResponse<String> done = postResolve(txId1);
    assertThat(done.statusCode()).isEqualTo(200);
    assertThat(JsonPath.<String>read(done.body(), "$.state")).isEqualTo("COMPLETED");
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("900.00");
    assertThat(bankB.balance("ACC-2")).isEqualByComparingTo("600.00");
    assertThat(bankB.creditCount()).isEqualTo(1);

    // 2. Explicit credit refusal (ACC-CLOSED AC04) after lost debit ACK + lost reversal ACK
    faultService.clearAll();
    bankA.reset(Map.of("ACC-1", new BigDecimal("1000.00")));
    bankB.reset(Map.of("ACC-2", new BigDecimal("500.00")));

    addFault(bankAId, "TIMEOUT", "DEBIT", "RESPONSE_LOST_AFTER_PROCESSING", 1);
    addFault(bankAId, "TIMEOUT", "REVERSAL", "RESPONSE_LOST_AFTER_PROCESSING", 1);

    HttpResponse<String> createdRev =
        postTransfer(
            networkId,
            "key-301-rev-" + UUID.randomUUID(),
            transferJson(bankAId, "ACC-1", bankBId, "ACC-CLOSED", "100.00", "USD", "EDGE-REV"));
    assertThat(createdRev.statusCode()).isEqualTo(201);
    String txId2 = JsonPath.read(createdRev.body(), "$.transactionId");
    assertThat(JsonPath.<String>read(createdRev.body(), "$.state")).isEqualTo("UNKNOWN");

    // First resolve: DEBIT 200 -> CREDIT 404 -> resent CREDIT rejected AC04 -> reversal sent &
    // applied, reply lost
    HttpResponse<String> pendingRev = postResolve(txId2);
    assertThat(pendingRev.statusCode()).isEqualTo(200);
    assertThat(JsonPath.<String>read(pendingRev.body(), "$.state")).isEqualTo("UNKNOWN");
    assertThat(JsonPath.<String>read(pendingRev.body(), "$.pendingAction"))
        .isEqualTo("REVERSE_DEBIT");
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("1000.00");
    assertThat(bankA.reversalCount()).isEqualTo(1);

    // An unrelated 404 must not resend the reversal, even under the same idempotency key.
    bankA.nextReply =
        new StatusReply(
            404,
            """
            {"code":"NOT_FOUND","message":"No such route"}
            """);
    HttpResponse<String> uncertain = postResolve(txId2);
    assertThat(JsonPath.<String>read(uncertain.body(), "$.state")).isEqualTo("UNKNOWN");
    assertThat(JsonPath.<String>read(uncertain.body(), "$.pendingAction"))
        .isEqualTo("REVERSE_DEBIT");
    assertThat(bankA.postKeys).containsExactly(txId2 + "-debit", txId2 + "-rev");
    assertThat(bankB.postKeys).containsExactly(txId2 + "-credit");

    // Next resolve: queries <txId>-rev?leg=CREDIT -> 200 COMPLETED -> finalizes REJECTED without
    // double refund
    orderedStatusCalls.clear();
    HttpResponse<String> resolvedRev = postResolve(txId2);
    assertThat(resolvedRev.statusCode()).isEqualTo(200);
    assertThat(JsonPath.<String>read(resolvedRev.body(), "$.state")).isEqualTo("REJECTED");
    assertThat(JsonPath.<String>read(resolvedRev.body(), "$.reasonCode")).isEqualTo("AC04");
    assertThat(JsonPath.<String>read(resolvedRev.body(), "$.emittedBy")).isEqualTo("DESTINATION");
    assertThat(orderedStatusCalls).containsExactly("bank-a:CREDIT:200");
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("1000.00");
    assertThat(bankA.reversalCount()).isEqualTo(1);

    LedgerAuditReport audit = ledgerService.auditRunBalances(runContext.activeRunId());
    assertThat(audit.balancedAcrossAllAccounts()).isTrue();
    assertThat(audit.discrepancies()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"DEBIT", "CREDIT", "REVERSAL"})
  void aReplacedStoreNeverProvesThatALegWasNotReceived(String leg) throws Exception {
    StubBank target = leg.equals("CREDIT") ? bankB : bankA;
    bankA.storeId = "store-a-1";
    bankB.storeId = "store-b-1";
    addFault(
        target == bankA ? bankAId : bankBId, "TIMEOUT", leg, "RESPONSE_LOST_AFTER_PROCESSING", 1);
    String id = startUnknownTransfer(leg.equals("REVERSAL") ? "ACC-CLOSED" : "ACC-2");

    Runnable bringBackTheOldStore =
        target.replaceStore("store-2", Map.of("ACC-1", BigDecimal.TEN, "ACC-2", BigDecimal.TEN));
    String pendingAction =
        switch (leg) {
          case "DEBIT" -> "NONE";
          case "CREDIT" -> "RETRY_CREDIT";
          default -> "REVERSE_DEBIT";
        };
    assertManualReview(id, pendingAction, target == bankA ? "store-a-1" : "store-b-1", "store-2");
    assertThat(target.postKeys).isEmpty();
    if (leg.equals("DEBIT")) {
      assertThat(bankB.postKeys).isEmpty();
    }

    bringBackTheOldStore.run();
    JsonNode result = MAPPER.readTree(postResolve(id).body());
    assertThat(result.path("state").asText())
        .isEqualTo(leg.equals("REVERSAL") ? "REJECTED" : "COMPLETED");
    assertThat(result.path("needsManualReview").asBoolean()).isFalse();
    assertThat(bankA.balance("ACC-1"))
        .isEqualByComparingTo(leg.equals("REVERSAL") ? "1000.00" : "900.00");
    assertThat(bankB.balance("ACC-2"))
        .isEqualByComparingTo(leg.equals("REVERSAL") ? "500.00" : "600.00");
  }

  @ParameterizedTest
  @ValueSource(strings = {"DEBIT", "CREDIT", "REVERSAL"})
  void aLegMissingFromTheSameStoreIsResolvedAsNeverReceived(String leg) throws Exception {
    bankA.storeId = "store-a-1";
    bankB.storeId = "store-b-1";
    addFault(leg.equals("CREDIT") ? bankBId : bankAId, "TIMEOUT", leg, "BEFORE_PROCESSING", 1);
    String id = startUnknownTransfer(leg.equals("REVERSAL") ? "ACC-CLOSED" : "ACC-2");

    JsonNode result = MAPPER.readTree(postResolve(id).body());
    assertThat(result.path("state").asText())
        .isEqualTo(leg.equals("CREDIT") ? "COMPLETED" : "REJECTED");
    assertThat(result.path("needsManualReview").asBoolean()).isFalse();
    assertThat(bankA.balance("ACC-1"))
        .isEqualByComparingTo(leg.equals("CREDIT") ? "900.00" : "1000.00");
    assertThat(bankB.balance("ACC-2"))
        .isEqualByComparingTo(leg.equals("CREDIT") ? "600.00" : "500.00");
  }

  @ParameterizedTest
  @ValueSource(strings = {"DEBIT", "CREDIT", "REVERSAL"})
  void aLegThatAnotherStoreReportsCounts(String leg) throws Exception {
    StubBank target = leg.equals("CREDIT") ? bankB : bankA;
    bankA.storeId = "store-a-1";
    bankB.storeId = "store-b-1";
    addFault(
        target == bankA ? bankAId : bankBId, "TIMEOUT", leg, "RESPONSE_LOST_AFTER_PROCESSING", 1);
    String id = startUnknownTransfer(leg.equals("REVERSAL") ? "ACC-CLOSED" : "ACC-2");

    // A backup that has the leg was restored under a new ID.
    target.storeId = "store-2";
    JsonNode result = MAPPER.readTree(postResolve(id).body());

    assertThat(result.path("state").asText())
        .isEqualTo(leg.equals("REVERSAL") ? "REJECTED" : "COMPLETED");
    assertThat(result.path("needsManualReview").asBoolean()).isFalse();
    assertThat(bankA.balance("ACC-1"))
        .isEqualByComparingTo(leg.equals("REVERSAL") ? "1000.00" : "900.00");
    assertThat(bankB.balance("ACC-2"))
        .isEqualByComparingTo(leg.equals("REVERSAL") ? "500.00" : "600.00");
    assertThat(getTrace(id)).contains("store-2");
  }

  @ParameterizedTest
  @ValueSource(strings = {"BEFORE_PROCESSING", "RESPONSE_LOST_AFTER_PROCESSING"})
  void aStoreReplacedBeforeTheDebitProvesOnlyWhatItHas(String behavior) throws Exception {
    bankA.storeId = "store-a-1";
    bankB.storeId = "store-b-1";
    assertThat(startTransfer("ACC-2").path("state").asText()).isEqualTo("COMPLETED");

    bankA.replaceStore("store-2", Map.of("ACC-1", new BigDecimal("1000.00")));
    addFault(bankAId, "TIMEOUT", "DEBIT", behavior, 1);
    String id = startUnknownTransfer("ACC-2");

    if (behavior.equals("BEFORE_PROCESSING")) {
      assertManualReview(id, "NONE", "store-a-1", "store-2");
      assertThat(bankB.balance("ACC-2")).isEqualByComparingTo("600.00");
    } else {
      JsonNode result = MAPPER.readTree(postResolve(id).body());
      assertThat(result.path("state").asText()).isEqualTo("COMPLETED");
      assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("900.00");
      assertThat(bankB.balance("ACC-2")).isEqualByComparingTo("700.00");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"CREDIT", "REVERSAL"})
  void aStoreReplacedBetweenTheLookupAndTheDeliveryAppliesTheLegOnceOrRefusesIt(String leg)
      throws Exception {
    StubBank target = leg.equals("CREDIT") ? bankB : bankA;
    bankA.storeId = "store-a-1";
    bankB.storeId = "store-b-1";
    addFault(target == bankA ? bankAId : bankBId, "TIMEOUT", leg, "BEFORE_PROCESSING", 1);
    String id = startUnknownTransfer(leg.equals("REVERSAL") ? "ACC-CLOSED" : "ACC-2");

    target.afterNextMissingLeg =
        () ->
            target.replaceStore(
                "store-2", Map.of("ACC-1", BigDecimal.TEN, "ACC-2", BigDecimal.TEN));
    JsonNode result = MAPPER.readTree(postResolve(id).body());

    assertThat(target.postKeys)
        .containsExactly(leg.equals("CREDIT") ? id + "-credit" : id + "-rev");
    assertThat(getTrace(id)).contains("store-2");
    if (leg.equals("CREDIT")) {
      assertThat(result.path("state").asText()).isEqualTo("COMPLETED");
      assertThat(bankB.balance("ACC-2")).isEqualByComparingTo("110");
      return;
    }
    // The new store does not know the debit, so it refuses the refund.
    assertThat(result.path("state").asText()).isEqualTo("UNKNOWN");
    assertThat(result.path("needsManualReview").asBoolean()).isTrue();
    assertManualReview(id, "REVERSE_DEBIT", "store-a-1", "store-2");
    assertThat(target.postKeys).hasSize(1);
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("10");
  }

  @Test
  void aCreditThatArrivesAfterTheLookupIsNotPaidBack() throws Exception {
    addFault(bankBId, "TIMEOUT", "CREDIT", LOST_REPLY, 1);
    String id = startUnknownTransfer("ACC-2");

    // The lookup comes before the credit, and the credit sent again after it.
    bankB.nextReply = MISSING;
    JsonNode result = MAPPER.readTree(postResolve(id).body());

    assertThat(result.path("state").asText()).isEqualTo("COMPLETED");
    assertThat(bankB.postKeys).containsExactly(id + "-credit", id + "-credit");
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("900.00");
    assertThat(bankB.balance("ACC-2")).isEqualByComparingTo("600.00");
  }

  /**
   * A version before the one amount format sent the first credit, and the bank applied it after the
   * lookup. {@code pendingReversal}: that version then saved the conflict as a rejection.
   */
  @ParameterizedTest
  @CsvSource({"100.00000000, false", "100, false", "100.00000000, true"})
  void aConflictAboutTheCreditNeverPaysTheDebitBack(String firstAmount, boolean pendingReversal)
      throws Exception {
    bankB.firstAmount = firstAmount;
    addFault(bankBId, "TIMEOUT", "CREDIT", LOST_REPLY, 1);
    String id = startUnknownTransfer("ACC-2");
    if (pendingReversal) {
      saveConflictAsRejection(id);
    }
    bankB.nextReply = MISSING;

    JsonNode conflict = MAPPER.readTree(postResolve(id).body());

    assertThat(conflict.path("state").asText()).isEqualTo("UNKNOWN");
    assertThat(conflict.path("pendingAction").asText()).isEqualTo("RETRY_CREDIT");
    assertThat(conflict.path("needsManualReview").asBoolean()).isTrue();
    assertThat(getTrace(id)).contains("IDEMPOTENCY_CONFLICT");
    assertThat(bankB.postKeys).containsExactly(id + "-credit", id + "-credit");

    assertTimeoutKeepsReview(id, bankB, bankBId, "CREDIT", "RETRY_CREDIT");

    JsonNode settled = MAPPER.readTree(postResolve(id).body());

    assertThat(settled.path("state").asText()).isEqualTo("COMPLETED");
    assertThat(settled.path("needsManualReview").asBoolean()).isFalse();
    assertThat(bankA.postKeys).containsExactly(id + "-debit");
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("900.00");
    assertThat(bankB.balance("ACC-2")).isEqualByComparingTo("600.00");
  }

  @Test
  void aTimeoutKeepsTheReviewOfAConflictThatAnEarlierVersionSaved() throws Exception {
    bankB.firstAmount = "100.00000000";
    addFault(bankBId, "TIMEOUT", "CREDIT", LOST_REPLY, 1);
    String id = startUnknownTransfer("ACC-2");
    saveConflictAsRejection(id);

    assertTimeoutKeepsReview(id, bankB, bankBId, "CREDIT", "RETRY_CREDIT");
    assertThat(bankA.postKeys).containsExactly(id + "-debit");
  }

  @Test
  void aTimeoutKeepsTheReviewOfAConflictAboutTheReversal() throws Exception {
    bankA.firstAmount = "100";
    addFault(bankAId, "TIMEOUT", "REVERSAL", LOST_REPLY, 1);
    String id = startUnknownTransfer("ACC-CLOSED");
    bankA.nextReply = MISSING;

    JsonNode conflict = MAPPER.readTree(postResolve(id).body());

    assertThat(conflict.path("state").asText()).isEqualTo("UNKNOWN");
    assertThat(conflict.path("pendingAction").asText()).isEqualTo("REVERSE_DEBIT");
    assertThat(conflict.path("needsManualReview").asBoolean()).isTrue();

    assertTimeoutKeepsReview(id, bankA, bankAId, "REVERSAL", "REVERSE_DEBIT");

    JsonNode settled = MAPPER.readTree(postResolve(id).body());

    assertThat(settled.path("state").asText()).isEqualTo("REJECTED");
    assertThat(settled.path("reasonCode").asText()).isEqualTo("AC04");
    assertThat(settled.path("needsManualReview").asBoolean()).isFalse();
    assertThat(bankA.reversalCount()).isEqualTo(1);
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("1000.00");
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aConflictAboutTheCompensationIsNoRejection(boolean statusQuery) throws Exception {
    String bankId = statusQuery ? bankAId : registerBankWithoutStatusQuery();
    atm.cash = new BigDecimal("80.00");
    addFault(bankId, "TIMEOUT", "COMPENSATE_UNFULFILLED", LOST_REPLY, 1);
    bankA.firstAmount = "120";
    String id = startUnknownWithdrawal(bankId);
    bankA.nextReply = statusQuery ? MISSING : null;

    JsonNode conflict = MAPPER.readTree(postResolve(id).body());

    assertThat(conflict.path("state").asText()).isEqualTo("UNKNOWN");
    assertThat(conflict.path("pendingAction").asText()).isEqualTo("COMPENSATE_UNFULFILLED");
    assertThat(conflict.path("needsManualReview").asBoolean()).isTrue();
    assertThat(conflict.path("stageHistory").toString())
        .doesNotContain("COMPENSATING_CREDIT_REJECTED");

    if (statusQuery) {
      assertTimeoutKeepsReview(
          id, bankA, bankId, "COMPENSATE_UNFULFILLED", "COMPENSATE_UNFULFILLED");
    } else {
      // The bank can't be asked for the credit, so it does not get it a third time.
      addFault(bankId, "TIMEOUT", "COMPENSATE_UNFULFILLED", LOST_REPLY, 1);
      int sent = bankA.postKeys.size();
      JsonNode withheld = MAPPER.readTree(postResolve(id).body());
      assertThat(withheld.path("pendingAction").asText()).isEqualTo("COMPENSATE_UNFULFILLED");
      assertThat(withheld.path("needsManualReview").asBoolean()).isTrue();
      assertThat(bankA.postKeys).hasSize(sent);
    }

    JsonNode next = MAPPER.readTree(postResolve(id).body());

    // Only a bank that can be asked for the credit can settle it.
    assertThat(next.path("state").asText()).isEqualTo(statusQuery ? "COMPLETED" : "UNKNOWN");
    assertThat(next.path("needsManualReview").asBoolean()).isEqualTo(!statusQuery);
    assertThat(bankA.creditCount()).isEqualTo(1);
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("920.00");
  }

  @Test
  void aBankThatStopsSendingItsIdIsNotTakenForOneWithoutAnId() throws Exception {
    bankA.storeId = "store-a-1";
    bankB.storeId = "store-b-1";
    addFault(bankAId, "TIMEOUT", "DEBIT", "BEFORE_PROCESSING", 2);
    String before = startUnknownTransfer("ACC-2");
    bankA.storeId = null;
    String after = startUnknownTransfer("ACC-2");

    assertManualReview(before, "NONE", "store-a-1", "without a usable ID");
    assertManualReview(after, "NONE", "store-a-1", "without a usable ID");
    assertThat(bankB.postKeys).isEmpty();
    // What a restarted API falls back to.
    assertThat(transferRepository.findLastStoreId(bankAId)).contains("store-a-1");
    assertThat(transferRepository.findLastStoreId(bankBId)).contains("store-b-1");
    assertThat(transferRepository.findLastStoreId("no-such-bank")).isEmpty();
  }

  @Test
  void aFirstIdDoesNotProveThatTheStoreIsTheSame() throws Exception {
    addFault(bankAId, "TIMEOUT", "DEBIT", "RESPONSE_LOST_AFTER_PROCESSING", 1);
    String id = startUnknownTransfer("ACC-2");

    bankA.replaceStore("store-2", Map.of("ACC-1", new BigDecimal("1000.00")));

    assertManualReview(id, "NONE", "without a usable ID", "store-2");
    assertThat(bankB.postKeys).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"DEBIT", "CREDIT", "REVERSAL"})
  void withoutStoreIdsAMissingLegOfAnEndedRunDecidesNothing(String leg) throws Exception {
    StubBank target = leg.equals("CREDIT") ? bankB : bankA;
    addFault(target == bankA ? bankAId : bankBId, "TIMEOUT", leg, LOST_REPLY, 1);
    String id = startUnknownTransfer(leg.equals("REVERSAL") ? "ACC-CLOSED" : "ACC-2");

    // A restored database, and a new bank that has no store ID either.
    lifecycle.initializeOnStartup();
    Runnable bringBackTheOldStore =
        target.replaceStore(null, Map.of("ACC-1", BigDecimal.TEN, "ACC-2", BigDecimal.TEN));
    String pendingAction =
        switch (leg) {
          case "DEBIT" -> "NONE";
          case "CREDIT" -> "RETRY_CREDIT";
          default -> "REVERSE_DEBIT";
        };
    assertManualReviewOfAnEndedRun(id, pendingAction);
    assertThat(target.postKeys).isEmpty();

    // A leg that is found counts, as before.
    bringBackTheOldStore.run();
    if (leg.equals("DEBIT")) {
      // The debit is proven now. The credit is missing too, and nobody knows that it was never
      // sent.
      assertManualReviewOfAnEndedRun(id, "NONE");
      assertThat(bankB.postKeys).isEmpty();
      return;
    }
    JsonNode result = MAPPER.readTree(postResolve(id).body());
    assertThat(result.path("state").asText())
        .isEqualTo(leg.equals("REVERSAL") ? "REJECTED" : "COMPLETED");
    assertThat(result.path("needsManualReview").asBoolean()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"DEBIT", "ATM_DISPENSE", "COMPENSATE_UNFULFILLED"})
  void withoutStoreIdsAMissingLegOfAnEndedRunDecidesNoWithdrawal(String stage) throws Exception {
    StubBank target = stage.equals("ATM_DISPENSE") ? atm : bankA;
    atm.cash = new BigDecimal("80.00");
    addFault(target == atm ? atmId : bankAId, "TIMEOUT", stage, LOST_REPLY, 1);
    String id = startUnknownWithdrawal(bankAId);

    lifecycle.initializeOnStartup();
    Runnable bringBackTheOldStore =
        target.replaceStore(null, Map.of("ACC-1", new BigDecimal("1000.00")));
    String pendingAction =
        switch (stage) {
          case "DEBIT" -> "NONE";
          case "ATM_DISPENSE" -> "QUERY_DISPENSE";
          default -> stage;
        };
    assertManualReviewOfAnEndedRun(id, pendingAction);
    assertThat(target.postKeys).isEmpty();

    bringBackTheOldStore.run();
    if (stage.equals("COMPENSATE_UNFULFILLED")) {
      assertWithdrawal(postResolve(id), "COMPLETED", "920.00");
    }
  }

  @Test
  void withASavedStoreIdAMissingLegOfAnEndedRunIsResolvedAsBefore() throws Exception {
    bankA.storeId = "store-a-1";
    bankB.storeId = "store-b-1";
    addFault(bankAId, "TIMEOUT", "DEBIT", "BEFORE_PROCESSING", 1);
    String id = startUnknownTransfer("ACC-2");

    lifecycle.initializeOnStartup();

    JsonNode result = MAPPER.readTree(postResolve(id).body());
    assertThat(result.path("state").asText()).isEqualTo("REJECTED");
    assertThat(result.path("needsManualReview").asBoolean()).isFalse();
  }

  @ParameterizedTest
  @CsvSource(
      value = {
        "DEBIT, store-2",
        "DEBIT, NULL",
        "DEBIT, two words",
        "ATM_DISPENSE, store-2",
        "ATM_DISPENSE, NULL",
        "ATM_DISPENSE, two words",
        "COMPENSATE_UNFULFILLED, store-2",
        "COMPENSATE_UNFULFILLED, NULL",
        "COMPENSATE_UNFULFILLED, two words"
      },
      nullValues = "NULL")
  void aReplacedStoreNeverDecidesAWithdrawal(String stage, String newStoreId) throws Exception {
    StubBank target = stage.equals("ATM_DISPENSE") ? atm : bankA;
    nameStoresOfAWithdrawal();
    atm.cash = new BigDecimal("80.00");
    addFault(target == atm ? atmId : bankAId, "TIMEOUT", stage, LOST_REPLY, 1);
    String id = startUnknownWithdrawal(bankAId);

    Runnable bringBackTheOldStore =
        target.replaceStore(newStoreId, Map.of("ACC-1", new BigDecimal("1000.00")));
    String pendingAction =
        switch (stage) {
          case "DEBIT" -> "NONE";
          case "ATM_DISPENSE" -> "QUERY_DISPENSE";
          default -> stage;
        };
    assertManualReview(
        id,
        pendingAction,
        target == atm ? "atm-1" : "store-a-1",
        "store-2".equals(newStoreId) ? newStoreId : "without a usable ID");
    assertThat(target.postKeys).isEmpty();
    if (stage.equals("DEBIT")) {
      assertThat(atm.postKeys).isEmpty();
    } else if (target == atm) {
      assertThat(bankA.postKeys).containsExactly(id + "-debit");
    }

    bringBackTheOldStore.run();
    // Without the debit's reply the ATM was never asked for cash, so all of it goes back.
    boolean paidOut = !stage.equals("DEBIT");
    assertWithdrawal(
        postResolve(id), paidOut ? "COMPLETED" : "REJECTED", paidOut ? "920.00" : "1000.00");
  }

  @ParameterizedTest
  @ValueSource(strings = {"DEBIT", "ATM_DISPENSE", "COMPENSATE_UNFULFILLED"})
  void aWithdrawalLegMissingFromTheSameStoreWasNeverReceived(String stage) throws Exception {
    nameStoresOfAWithdrawal();
    atm.cash = new BigDecimal("80.00");
    addFault(
        stage.equals("ATM_DISPENSE") ? atmId : bankAId, "TIMEOUT", stage, "BEFORE_PROCESSING", 1);
    String id = startUnknownWithdrawal(bankAId);

    boolean paidOut = stage.equals("COMPENSATE_UNFULFILLED");
    assertWithdrawal(
        postResolve(id), paidOut ? "COMPLETED" : "REJECTED", paidOut ? "920.00" : "1000.00");
  }

  @Test
  void aDispenseThatAnotherStoreReportsCounts() throws Exception {
    nameStoresOfAWithdrawal();
    atm.cash = new BigDecimal("80.00");
    addFault(atmId, "TIMEOUT", "ATM_DISPENSE", LOST_REPLY, 1);
    String id = startUnknownWithdrawal(bankAId);

    atm.storeId = "store-2";

    assertWithdrawal(postResolve(id), "COMPLETED", "920.00");
  }

  @Test
  void theFirstIdOfAnAtmDoesNotProveThatItNeverPaid() throws Exception {
    addFault(atmId, "TIMEOUT", "ATM_DISPENSE", LOST_REPLY, 1);
    String id = startUnknownWithdrawal(bankAId);

    atm.replaceStore("store-2", Map.of());

    assertManualReview(id, "QUERY_DISPENSE", "without a usable ID", "store-2");
    assertThat(bankA.postKeys).containsExactly(id + "-debit");
  }

  @Test
  void aConfirmationSettlesTheWithdrawalOfAReplacedAtm() throws Exception {
    nameStoresOfAWithdrawal();
    atm.cash = new BigDecimal("80.00");
    addFault(atmId, "TIMEOUT", "ATM_DISPENSE", LOST_REPLY, 1);
    String id = startUnknownWithdrawal(bankAId);
    atm.replaceStore("store-2", Map.of());
    assertManualReview(id, "QUERY_DISPENSE", "atm-1", "store-2");

    for (int attempt = 0; attempt < 2; attempt++) {
      assertThat(confirm80Of200(id).statusCode()).isEqualTo(200);
      assertWithdrawal(postResolve(id), "COMPLETED", "920.00");
      assertThat(bankA.creditCount()).isEqualTo(1);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aBankThatLostTheDebitDoesNotPayItBack(boolean atmReplacedToo) throws Exception {
    nameStoresOfAWithdrawal();
    atm.cash = new BigDecimal("80.00");
    addFault(atmId, "TIMEOUT", "ATM_DISPENSE", LOST_REPLY, 1);
    String id = startUnknownWithdrawal(bankAId);
    Runnable bringBackTheOldBank =
        bankA.replaceStore("store-2", Map.of("ACC-1", new BigDecimal("1000.00")));
    if (atmReplacedToo) {
      atm.replaceStore("store-3", Map.of());
      assertManualReview(id, "QUERY_DISPENSE", "atm-1", "store-3");
      assertThat(confirm80Of200(id).statusCode()).isEqualTo(200);
    }

    assertManualReview(id, "COMPENSATE_UNFULFILLED", "store-a-1", "store-2");
    assertThat(bankA.postKeys).isEmpty();
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("1000.00");

    bringBackTheOldBank.run();
    assertWithdrawal(postResolve(id), "COMPLETED", "920.00");
  }

  @Test
  void aBankWithoutStatusQueryStillGetsItsFirstCompensation() throws Exception {
    String id = startPartialWithdrawalWithoutStatusQuery();

    assertWithdrawal(postResolve(id), "COMPLETED", "920.00");
    assertThat(orderedStatusCalls).containsExactly("atm:DISPENSE:200");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void withoutStatusQueryABankOfAnEndedRunGetsNoUnprovenCompensation(boolean atmReplacedToo)
      throws Exception {
    String id = startPartialWithdrawalWithoutStatusQuery();

    lifecycle.initializeOnStartup();
    bankA.replaceStore(null, Map.of("ACC-1", new BigDecimal("1000.00")));
    if (atmReplacedToo) {
      atm.replaceStore(null, Map.of());
      assertManualReviewOfAnEndedRun(id, "QUERY_DISPENSE");
      assertThat(confirm80Of200(id).statusCode()).isEqualTo(200);
    }

    assertManualReviewOfAnEndedRun(id, "COMPENSATE_UNFULFILLED");
    assertManualReviewOfAnEndedRun(id, "COMPENSATE_UNFULFILLED");
    assertNoCompensation(id);
    assertTracedHealthRequests(id, 0);
  }

  @Test
  void withoutStatusQueryAReplacedStoreGetsNoCompensation() throws Exception {
    nameStoresOfAWithdrawal();
    String id = startPartialWithdrawalWithoutStatusQuery();
    bankA.replaceStore("store-2", Map.of("ACC-1", new BigDecimal("1000.00")));

    assertManualReview(id, "COMPENSATE_UNFULFILLED", "store-a-1", "store-2");
    assertNoCompensation(id);
  }

  @Test
  void withoutStatusQueryABankThatNowSendsItsFirstIdGetsNoCompensation() throws Exception {
    String id = startPartialWithdrawalWithoutStatusQuery();

    bankA.replaceStore("store-2", Map.of("ACC-1", new BigDecimal("1000.00")));

    assertManualReview(id, "COMPENSATE_UNFULFILLED", "without a usable ID", "store-2");
    assertNoCompensation(id);
    // The second Resolve knows the new ID already, and asks nobody.
    assertTracedHealthRequests(id, 1);
  }

  @ParameterizedTest
  @CsvSource({"store-a-1, 503", "store-a-1, 0", ", 503", ", 0"})
  void withoutStatusQueryTheCompensationWaitsForTheHealthEndpoint(String storeId, int status)
      throws Exception {
    bankA.storeId = storeId;
    String id = startPartialWithdrawalWithoutStatusQuery();

    bankA.healthStatus = status;
    for (int attempt = 0; attempt < 2; attempt++) {
      JsonNode result = MAPPER.readTree(postResolve(id).body());
      assertThat(result.path("state").asText()).isEqualTo("UNKNOWN");
      assertThat(result.path("pendingAction").asText()).isEqualTo("COMPENSATE_UNFULFILLED");
      assertThat(result.path("needsManualReview").asBoolean()).isFalse();
    }
    assertThat(bankA.postKeys).hasSize(1);
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("800.00");

    bankA.healthStatus = 200;
    assertWithdrawal(postResolve(id), "COMPLETED", "920.00");
  }

  @ParameterizedTest
  @CsvSource({"store-a-1", "''"})
  void withoutStatusQueryALostCompensationIsSentAgainAndCountsOnce(String storeId)
      throws Exception {
    bankA.storeId = storeId.isEmpty() ? null : storeId;
    String id = startPartialWithdrawalWithoutStatusQuery();
    addFault(bankAId + "-plain", "TIMEOUT", "COMPENSATE_UNFULFILLED", LOST_REPLY, 1);
    assertThat(MAPPER.readTree(postResolve(id).body()).path("state").asText()).isEqualTo("UNKNOWN");
    assertThat(bankA.creditCount()).isEqualTo(1);

    bankA.healthStatus = 503;
    assertThat(MAPPER.readTree(postResolve(id).body()).path("state").asText()).isEqualTo("UNKNOWN");
    bankA.healthStatus = 200;
    assertWithdrawal(postResolve(id), "COMPLETED", "920.00");

    assertThat(bankA.creditCount()).isEqualTo(1);
    assertThat(bankA.postKeys)
        .containsExactly(
            id + "-debit",
            "finsim:adjustment:" + id + ":reversal",
            "finsim:adjustment:" + id + ":reversal");
    // The bank does not declare STATUS_QUERY, so it is never asked for the credit.
    assertThat(orderedStatusCalls).containsExactly("atm:DISPENSE:200");
  }

  @ParameterizedTest
  @CsvSource({
    "false, false, store-a-1, AC04",
    "false, false, , AC04",
    "false, true, store-a-1, AC04",
    "true, false, store-a-1, AC04",
    "true, true, , AC04",
    "false, false, store-a-1, ROUTING_ERROR",
    "false, true, , ROUTING_ERROR",
    "true, false, store-a-1, ROUTING_ERROR",
    "true, true, , ROUTING_ERROR"
  })
  void aRejectedCompensationIsNeverSentAgain(
      boolean statusQuery, boolean atOnce, String storeId, String reasonCode) throws Exception {
    bankA.storeId = storeId;
    String bankId = statusQuery ? bankAId : registerBankWithoutStatusQuery();
    atm.cash = new BigDecimal("80.00");
    if (!atOnce) {
      addFault(atmId, "TIMEOUT", "ATM_DISPENSE", LOST_REPLY, 1);
    }
    bankA.creditRejection = reasonCode;
    String id = startUnknownWithdrawal(bankId);
    if (!atOnce) {
      postResolve(id);
    }

    // The bank would take the credit now, and the one sent again would get no answer.
    bankA.creditRejection = null;
    addFault(bankId, "TIMEOUT", "COMPENSATE_UNFULFILLED", LOST_REPLY, 1);
    bankA.healthRequests.set(0);
    for (int attempt = 0; attempt < 3; attempt++) {
      JsonNode result = MAPPER.readTree(postResolve(id).body());
      assertThat(result.path("state").asText()).isEqualTo("UNKNOWN");
      assertThat(result.path("pendingAction").asText()).isEqualTo("COMPENSATE_UNFULFILLED");
      assertThat(result.path("needsManualReview").asBoolean()).isTrue();
      assertThat(result.path("stageHistory").toString())
          .contains("COMPENSATING_CREDIT_REJECTED")
          .contains("[reasonCode=" + reasonCode + "] Issuing bank rejected compensating credit");
    }

    assertThat(bankA.postKeys)
        .containsExactly(id + "-debit", "finsim:adjustment:" + id + ":reversal");
    assertThat(bankA.healthRequests).hasValue(0);
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("800.00");
    AtmWithdrawalEntity withdrawal = withdrawalRepository.findById(id).orElseThrow();
    assertThat(withdrawal.getReasonCode()).isEqualTo(reasonCode);
    assertThat(withdrawal.getDispensedAmount()).isEqualByComparingTo("80.00");
    assertThat(withdrawal.getUnfulfilledAmount()).isEqualByComparingTo("120.00");
  }

  @ParameterizedTest
  @CsvSource({
    "false, two words",
    "false, ''",
    "false, 'store-1,store-2'",
    "false, store-1|store-2",
    "true, two words",
    "true, store-1|store-2"
  })
  void anInvalidStoreIdGetsNoCompensation(boolean statusQuery, String invalid) throws Exception {
    String id;
    if (statusQuery) {
      atm.cash = new BigDecimal("80.00");
      addFault(atmId, "TIMEOUT", "ATM_DISPENSE", LOST_REPLY, 1);
      id = startUnknownWithdrawal(bankAId);
    } else {
      id = startPartialWithdrawalWithoutStatusQuery();
    }

    bankA.storeId = invalid;
    assertManualReview(
        id, "COMPENSATE_UNFULFILLED", "without a usable ID", "sent with an invalid ID");
    assertThat(bankA.postKeys).containsExactly(id + "-debit");
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("800.00");

    bankA.storeId = null;
    assertWithdrawal(postResolve(id), "COMPLETED", "920.00");
  }

  @ParameterizedTest
  @CsvSource({"false, , 1", "false, store-2, 1", "true, , 0", "true, store-2, 0"})
  void afterAStartOfTheApiTheTraceHasEveryHealthRequest(
      boolean runEnded, String newStoreId, int expected) throws Exception {
    String id = startPartialWithdrawalWithoutStatusQuery();
    if (runEnded) {
      lifecycle.initializeOnStartup();
    }
    bankA.storeId = newStoreId;
    // What a new process starts with.
    ((Map<?, ?>) ReflectionTestUtils.getField(participantClient, "storeIds")).clear();
    bankA.healthRequests.set(0);

    JsonNode result = MAPPER.readTree(postResolve(id).body());

    boolean sent = !runEnded && newStoreId == null;
    assertThat(result.path("state").asText()).isEqualTo(sent ? "COMPLETED" : "UNKNOWN");
    assertThat(result.path("needsManualReview").asBoolean()).isEqualTo(!sent);
    assertTracedHealthRequests(id, expected);
  }

  @Test
  void withoutStatusQueryTheSameStoreGetsItsCompensationAfterTheRun() throws Exception {
    nameStoresOfAWithdrawal();
    String id = startPartialWithdrawalWithoutStatusQuery();

    lifecycle.initializeOnStartup();

    assertWithdrawal(postResolve(id), "COMPLETED", "920.00");
  }

  /** A debit of 200 at a bank without {@code STATUS_QUERY}, and a lost answer of 80 dispensed. */
  private String startPartialWithdrawalWithoutStatusQuery() throws Exception {
    String bankId = registerBankWithoutStatusQuery();
    atm.cash = new BigDecimal("80.00");
    addFault(atmId, "TIMEOUT", "ATM_DISPENSE", LOST_REPLY, 1);
    return startUnknownWithdrawal(bankId);
  }

  private String registerBankWithoutStatusQuery() throws Exception {
    String bankId = bankAId + "-plain";
    registerInstitution(
        bankId, "Plain Bank", bankA.baseUrl(), "BANK", "ACCOUNT_DEBIT", "ACCOUNT_CREDIT");
    addMember(networkId, bankId);
    return bankId;
  }

  private void assertNoCompensation(String id) throws Exception {
    assertThat(bankA.postKeys).isEmpty();
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo("1000.00");
    AtmWithdrawalEntity withdrawal = withdrawalRepository.findById(id).orElseThrow();
    assertThat(withdrawal.getDispensedAmount()).isEqualByComparingTo("80.00");
    assertThat(withdrawal.getUnfulfilledAmount()).isEqualByComparingTo("120.00");
  }

  /**
   * The trace has a call for each time that Resolve asked the bank for its health, and no other.
   */
  private void assertTracedHealthRequests(String id, int expected) throws Exception {
    assertThat(bankA.healthRequests).hasValue(expected);
    long traced = 0;
    for (JsonNode event : MAPPER.readTree(getTrace(id)).path("events")) {
      if ("OUTBOUND_CALL".equals(event.path("kind").asText())
          && "compensate_unfulfilled".equals(event.path("stage").asText())
          && event.toString().contains("store ID")) {
        traced++;
      }
    }
    assertThat(traced).isEqualTo(expected);
  }

  private void nameStoresOfAWithdrawal() {
    bankA.storeId = "store-a-1";
    atm.storeId = "atm-1";
  }

  private String startUnknownWithdrawal(String bankId) throws Exception {
    HttpResponse<String> created =
        post(
            "/api/v1/networks/" + networkId + "/atm/withdrawals",
            """
            {
              "from": { "institutionId": "%s", "accountReference": "ACC-1" },
              "terminalId": "%s",
              "money": { "amount": "200.00", "currency": "USD" },
              "reference": "STORE-ID"
            }
            """
                .formatted(bankId, atmId));
    assertThat(created.statusCode()).isEqualTo(201);
    JsonNode withdrawal = MAPPER.readTree(created.body());
    assertThat(withdrawal.path("state").asText()).isEqualTo("UNKNOWN");
    return withdrawal.path("transactionId").asText();
  }

  private HttpResponse<String> confirm80Of200(String id) throws Exception {
    return post(
        "/api/v1/atm/withdrawals/" + id + "/confirmations",
        MAPPER.writeValueAsString(
            StubBank.dispense(atmId, id, new BigDecimal("200.00"), new BigDecimal("80.00"))));
  }

  private HttpResponse<String> post(String path, String json) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", "key-563-" + UUID.randomUUID())
            .POST(BodyPublishers.ofString(json))
            .build(),
        BodyHandlers.ofString());
  }

  private void assertWithdrawal(HttpResponse<String> resolved, String state, String balance)
      throws Exception {
    JsonNode result = MAPPER.readTree(resolved.body());
    assertThat(result.path("state").asText()).isEqualTo(state);
    assertThat(result.path("needsManualReview").asBoolean()).isFalse();
    assertThat(bankA.balance("ACC-1")).isEqualByComparingTo(balance);
  }

  /** Resolves twice: FinSim decides nothing, and the last stage and the trace name both stores. */
  private void assertManualReview(String id, String pendingAction, String before, String now)
      throws Exception {
    for (int attempt = 0; attempt < 2; attempt++) {
      JsonNode result = MAPPER.readTree(postResolve(id).body());
      assertThat(result.path("state").asText()).isEqualTo("UNKNOWN");
      assertThat(result.path("needsManualReview").asBoolean()).isTrue();
      assertThat(result.path("pendingAction").asText()).isEqualTo(pendingAction);
      JsonNode history = result.path("stageHistory");
      assertThat(history.get(history.size() - 1).path("details").asText())
          .contains(before + " before the debit")
          .contains(now + " now");
      assertThat(getTrace(id)).contains(before + " before the debit");
    }
  }

  /** Resolves twice: FinSim decides nothing, and says why. */
  private void assertManualReviewOfAnEndedRun(String id, String pendingAction) throws Exception {
    for (int attempt = 0; attempt < 2; attempt++) {
      JsonNode result = MAPPER.readTree(postResolve(id).body());
      assertThat(result.path("state").asText()).isEqualTo("UNKNOWN");
      assertThat(result.path("needsManualReview").asBoolean()).isTrue();
      assertThat(result.path("pendingAction").asText()).isEqualTo(pendingAction);
      JsonNode history = result.path("stageHistory");
      assertThat(history.get(history.size() - 1).path("details").asText())
          .contains("heard no store ID")
          .contains("run of this payment has ended");
    }
  }

  private JsonNode startTransfer(String toAccount) throws Exception {
    HttpResponse<String> created =
        postTransfer(
            networkId,
            "key-563-" + UUID.randomUUID(),
            transferJson(bankAId, "ACC-1", bankBId, toAccount, "100.00", "USD", "STORE-ID"));
    assertThat(created.statusCode()).isEqualTo(201);
    return MAPPER.readTree(created.body());
  }

  /** An earlier version took the conflict about the credit for a rejection. */
  private void saveConflictAsRejection(String id) {
    Transfer transfer =
        transferRepository
            .findById(id)
            .orElseThrow()
            .toDomain(stageRepository.findByTransferIdOrderByIdAsc(id));
    transfer.updateResolutionStatus(PendingAction.REVERSE_DEBIT, false, Instant.now());
    transfer.recordStage(
        "resolve_credit",
        StageOutcome.UNKNOWN,
        "[reasonCode=IDEMPOTENCY_CONFLICT] Other request",
        Instant.now());
    persistenceHelper.persistTransfer(transfer);
  }

  /** The bank answers {@code 404} for the leg, and nothing when it is sent again. */
  private void assertTimeoutKeepsReview(
      String id, StubBank bank, String bankId, String stage, String pendingAction)
      throws Exception {
    addFault(bankId, "TIMEOUT", stage, LOST_REPLY, 1);
    int sent = bank.postKeys.size();
    bank.nextReply = MISSING;

    JsonNode result = MAPPER.readTree(postResolve(id).body());

    assertThat(bank.postKeys).hasSize(sent + 1);
    assertThat(result.path("state").asText()).isEqualTo("UNKNOWN");
    assertThat(result.path("pendingAction").asText()).isEqualTo(pendingAction);
    assertThat(result.path("needsManualReview").asBoolean()).isTrue();
  }

  private String startUnknownTransfer(String toAccount) throws Exception {
    JsonNode created = startTransfer(toAccount);
    assertThat(created.path("state").asText()).isEqualTo("UNKNOWN");
    return created.path("transactionId").asText();
  }

  private String getTrace(String txId) throws Exception {
    return http.send(
            HttpRequest.newBuilder(
                    URI.create("http://localhost:" + port + "/api/v1/transfers/" + txId + "/trace"))
                .build(),
            BodyHandlers.ofString())
        .body();
  }

  private void registerInstitution(String id, String name, String baseUrl) throws Exception {
    registerInstitution(
        id, name, baseUrl, "BANK", "ACCOUNT_DEBIT", "ACCOUNT_CREDIT", "STATUS_QUERY");
  }

  private void registerInstitution(
      String id, String name, String baseUrl, String type, String... capabilities)
      throws Exception {
    String json =
        """
        {
          "id": "%s",
          "name": "%s",
          "type": "%s",
          "baseUrl": "%s",
          "capabilities": ["%s"]
        }
        """
            .formatted(id, name, type, baseUrl, String.join("\", \"", capabilities));
    HttpResponse<String> res =
        http.send(
            HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/institutions"))
                .header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(json))
                .build(),
            BodyHandlers.ofString());
    assertThat(res.statusCode()).isEqualTo(201);
  }

  private void createNetwork(String netId, List<String> members) throws Exception {
    String json =
        """
        {
          "id": "%s",
          "name": "ADR 0001 Test Network",
          "currencies": ["USD"]
        }
        """
            .formatted(netId);
    HttpResponse<String> res =
        http.send(
            HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/networks"))
                .header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(json))
                .build(),
            BodyHandlers.ofString());
    assertThat(res.statusCode()).isEqualTo(201);

    for (String member : members) {
      addMember(netId, member);
    }
  }

  private void addMember(String netId, String member) throws Exception {
    HttpResponse<String> res =
        http.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://localhost:" + port + "/api/v1/networks/" + netId + "/members"))
                .header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString("{\"institutionId\":\"" + member + "\"}"))
                .build(),
            BodyHandlers.ofString());
    assertThat(res.statusCode()).isEqualTo(200);
  }

  private void addFault(String target, String type, String stage, String behavior, int times)
      throws Exception {
    String json =
        """
        {
          "target": "%s",
          "type": "%s",
          "stage": "%s",
          "behavior": "%s",
          "probability": 1.0,
          "times": %d
        }
        """
            .formatted(target, type, stage, behavior, times);
    HttpResponse<String> res =
        http.send(
            HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/faults"))
                .header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(json))
                .build(),
            BodyHandlers.ofString());
    assertThat(res.statusCode()).isEqualTo(201);
  }

  private HttpResponse<String> postTransfer(String netId, String key, String json)
      throws Exception {
    return http.send(
        HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/api/v1/networks/" + netId + "/transfers"))
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", key)
            .POST(BodyPublishers.ofString(json))
            .build(),
        BodyHandlers.ofString());
  }

  private HttpResponse<String> postResolve(String txId) throws Exception {
    return http.send(
        HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/api/v1/transfers/" + txId + "/resolve"))
            .POST(BodyPublishers.noBody())
            .build(),
        BodyHandlers.ofString());
  }

  private static String transferJson(
      String fromInst,
      String fromAcc,
      String toInst,
      String toAcc,
      String amount,
      String currency,
      String ref) {
    return """
        {
          "from": { "institutionId": "%s", "accountReference": "%s" },
          "to": { "institutionId": "%s", "accountReference": "%s" },
          "money": { "amount": "%s", "currency": "%s" },
          "reference": "%s"
        }
        """
        .formatted(fromInst, fromAcc, toInst, toAcc, amount, currency, ref);
  }

  private record StatusReply(int status, String body) {}

  private static final class StubBank {
    private final String alias;
    private final List<String> orderedStatusCalls;
    private final Map<String, BigDecimal> accounts = new HashMap<>();
    private final Map<String, Map<String, Object>> idempotentRequests = new HashMap<>();
    private final Map<String, Map<String, Object>> idempotentResponses = new HashMap<>();
    private final Map<String, Map<String, Object>> legs = new HashMap<>();
    private final AtomicInteger debits = new AtomicInteger();
    private final AtomicInteger credits = new AtomicInteger();
    private final AtomicInteger reversals = new AtomicInteger();
    private final HttpServer server;
    private long seq;
    private volatile StatusReply nextReply;
    // Several IDs, separated by "|", are sent as several headers.
    private volatile String storeId;
    private volatile String creditRejection;
    // The next credit counts as sent with this text of its amount.
    private volatile String firstAmount;
    // 0 closes the connection without an answer.
    private volatile int healthStatus = 200;
    private final AtomicInteger healthRequests = new AtomicInteger();
    // What an ATM pays out at most.
    private volatile BigDecimal cash = new BigDecimal("1000.00");
    private volatile Runnable afterNextMissingLeg = () -> {};
    // Count attempts before idempotency replay can hide a duplicate POST.
    private final List<String> postKeys = Collections.synchronizedList(new ArrayList<>());

    StubBank(String alias, Map<String, BigDecimal> initial, List<String> orderedStatusCalls)
        throws IOException {
      this.alias = alias;
      this.orderedStatusCalls = orderedStatusCalls;
      this.accounts.putAll(initial);
      this.server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
      this.server.createContext("/finsim/v1/payments", this::handlePayments);
      this.server.createContext("/finsim/v1/atm/dispenses", this::handleDispenses);
      this.server.createContext(
          "/finsim/v1/institution/health",
          exchange -> {
            healthRequests.incrementAndGet();
            if (healthStatus == 0) {
              exchange.close();
            } else {
              writeJson(exchange, healthStatus, Map.of("status", "UP"));
            }
          });
      this.server.start();
    }

    String baseUrl() {
      return "http://localhost:" + server.getAddress().getPort();
    }

    synchronized void reset(Map<String, BigDecimal> initial) {
      accounts.clear();
      accounts.putAll(initial);
      idempotentRequests.clear();
      idempotentResponses.clear();
      legs.clear();
      debits.set(0);
      credits.set(0);
      reversals.set(0);
      healthRequests.set(0);
      nextReply = null;
      postKeys.clear();
    }

    /** Starts an empty store under a new ID. The result brings the old one back. */
    synchronized Runnable replaceStore(String newStoreId, Map<String, BigDecimal> initial) {
      String oldStoreId = storeId;
      Map<String, BigDecimal> oldAccounts = Map.copyOf(accounts);
      Map<String, Map<String, Object>> oldRequests = Map.copyOf(idempotentRequests);
      Map<String, Map<String, Object>> oldResponses = Map.copyOf(idempotentResponses);
      Map<String, Map<String, Object>> oldLegs = Map.copyOf(legs);
      reset(initial);
      storeId = newStoreId;
      return () -> {
        synchronized (this) {
          reset(oldAccounts);
          idempotentRequests.putAll(oldRequests);
          idempotentResponses.putAll(oldResponses);
          legs.putAll(oldLegs);
          storeId = oldStoreId;
        }
      };
    }

    synchronized BigDecimal balance(String account) {
      return accounts.get(account);
    }

    int debitCount() {
      return debits.get();
    }

    int creditCount() {
      return credits.get();
    }

    int reversalCount() {
      return reversals.get();
    }

    void close() {
      server.stop(0);
    }

    @SuppressWarnings("unchecked")
    private synchronized void handlePayments(HttpExchange exchange) throws IOException {
      String path = exchange.getRequestURI().getPath();
      if ("POST".equals(exchange.getRequestMethod()) && "/finsim/v1/payments".equals(path)) {
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        postKeys.add(key);
        Map<String, Object> body =
            MAPPER.readValue(exchange.getRequestBody().readAllBytes(), Map.class);
        Map<String, Object> existing = key != null ? idempotentResponses.get(key) : null;
        if (existing != null) {
          if (body.equals(idempotentRequests.get(key))) {
            writeJson(exchange, 200, existing);
          } else {
            writeJson(
                exchange, 409, Map.of("code", "IDEMPOTENCY_CONFLICT", "message", "Other request"));
          }
          return;
        }

        String txId = (String) body.get("transactionId");
        String dir = (String) body.get("direction");
        String acc = (String) body.get("accountReference");
        String reversalOf = (String) body.get("reversalOf");
        BigDecimal amt =
            new BigDecimal((String) ((Map<String, Object>) body.get("money")).get("amount"));

        String rejection = creditRejection;
        if (rejection != null && "CREDIT".equals(dir)) {
          writeJson(exchange, 422, Map.of("code", rejection, "message", "Credit refused"));
          return;
        }
        if ("ACC-CLOSED".equals(acc)) {
          writeJson(exchange, 422, Map.of("code", "AC04", "message", "Account is closed"));
          return;
        }

        if (reversalOf != null && !legs.containsKey(reversalOf + ":DEBIT")) {
          writeJson(exchange, 422, Map.of("code", "MS03", "message", "No such debit"));
          return;
        }

        if ("DEBIT".equals(dir)) {
          accounts.compute(acc, (k, v) -> v.subtract(amt));
          debits.incrementAndGet();
        } else {
          accounts.compute(acc, (k, v) -> v.add(amt));
          if (reversalOf != null && !reversalOf.isBlank()) {
            reversals.incrementAndGet();
          } else {
            credits.incrementAndGet();
          }
        }

        Map<String, Object> leg = new HashMap<>();
        leg.put("transactionId", txId);
        leg.put("direction", dir);
        leg.put("status", "COMPLETED");
        leg.put("participantReference", alias + "-" + (++seq));
        leg.put("provenance", "SYNTHETIC");
        legs.put(txId + ":" + dir, leg);
        if (key != null) {
          if (firstAmount != null && "CREDIT".equals(dir)) {
            body.put("money", Map.of("amount", firstAmount, "currency", "USD"));
            firstAmount = null;
          }
          idempotentRequests.put(key, body);
          idempotentResponses.put(key, leg);
        }
        writeJson(exchange, 201, leg);
        return;
      }

      if ("GET".equals(exchange.getRequestMethod()) && path.startsWith("/finsim/v1/payments/")) {
        String txId = path.substring("/finsim/v1/payments/".length());
        String query = exchange.getRequestURI().getQuery();
        String dir = query != null && query.startsWith("leg=") ? query.substring(4) : "";

        StatusReply reply = nextReply;
        if (reply != null) {
          nextReply = null;
          orderedStatusCalls.add(alias + ":" + dir + ":" + reply.status());
          byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
          setHeaders(exchange);
          exchange.sendResponseHeaders(reply.status(), bytes.length == 0 ? -1 : bytes.length);
          if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
          }
          exchange.close();
          return;
        }

        Map<String, Object> leg = legs.get(txId + ":" + dir);
        if (leg == null) {
          orderedStatusCalls.add(alias + ":" + dir + ":404");
          writeJson(exchange, 404, Map.of("code", "LEG_NOT_FOUND", "message", "missing"));
          Runnable next = afterNextMissingLeg;
          afterNextMissingLeg = () -> {};
          next.run();
          return;
        }
        orderedStatusCalls.add(alias + ":" + dir + ":200");
        writeJson(exchange, 200, leg);
        return;
      }
      writeJson(exchange, 404, Map.of("code", "NOT_FOUND", "message", "missing"));
    }

    @SuppressWarnings("unchecked")
    private synchronized void handleDispenses(HttpExchange exchange) throws IOException {
      if ("POST".equals(exchange.getRequestMethod())) {
        postKeys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
        Map<String, Object> body =
            MAPPER.readValue(exchange.getRequestBody().readAllBytes(), Map.class);
        String txId = (String) body.get("transactionId");
        BigDecimal asked =
            new BigDecimal((String) ((Map<String, Object>) body.get("money")).get("amount"));
        Map<String, Object> dispense =
            dispense((String) body.get("terminalId"), txId, asked, asked.min(cash));
        legs.put(txId + ":DISPENSE", dispense);
        writeJson(exchange, 201, dispense);
        return;
      }
      String path = exchange.getRequestURI().getPath();
      Map<String, Object> dispense =
          legs.get(path.substring("/finsim/v1/atm/dispenses/".length()) + ":DISPENSE");
      orderedStatusCalls.add(alias + ":DISPENSE:" + (dispense != null ? 200 : 404));
      if (dispense == null) {
        writeJson(exchange, 404, Map.of("code", "LEG_NOT_FOUND", "message", "missing"));
      } else {
        writeJson(exchange, 200, dispense);
      }
    }

    static Map<String, Object> dispense(
        String terminalId, String txId, BigDecimal asked, BigDecimal paid) {
      Map<String, Object> dispense = new HashMap<>();
      dispense.put("eventType", "DISPENSE_STATUS_CONFIRMED");
      dispense.put("terminalId", terminalId);
      dispense.put("transactionId", txId);
      dispense.put("currency", "USD");
      dispense.put("requestedAmount", asked.toPlainString());
      dispense.put("dispensedAmount", paid.toPlainString());
      dispense.put("unfulfilledAmount", asked.subtract(paid).toPlainString());
      dispense.put("status", paid.compareTo(asked) < 0 ? "PARTIALLY_DISPENSED" : "DISPENSED");
      dispense.put("provenance", "SYNTHETIC");
      return dispense;
    }

    private void writeJson(HttpExchange exchange, int status, Map<String, Object> body)
        throws IOException {
      byte[] bytes = MAPPER.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
      setHeaders(exchange);
      exchange.sendResponseHeaders(status, bytes.length);
      exchange.getResponseBody().write(bytes);
      exchange.close();
    }

    private void setHeaders(HttpExchange exchange) {
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      if (storeId != null) {
        for (String id : storeId.split("\\|")) {
          exchange.getResponseHeaders().add("FinSim-Store-Id", id);
        }
      }
    }
  }
}
