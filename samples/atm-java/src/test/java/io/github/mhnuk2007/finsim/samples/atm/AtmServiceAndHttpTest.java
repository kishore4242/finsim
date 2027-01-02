package io.github.mhnuk2007.finsim.samples.atm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.jayway.jsonpath.JsonPath;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AtmServiceAndHttpTest {

  private static final String DISPENSES = "/finsim/v1/atm/dispenses";

  @Value("${local.server.port}")
  int port;

  @MockitoSpyBean AtmService atmService;

  private final HttpClient http = HttpClient.newHttpClient();

  @BeforeEach
  void resetAtm() {
    atmService.reset();
  }

  private HttpResponse<String> get(String path) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
        BodyHandlers.ofString());
  }

  private HttpResponse<String> post(String path, String key, String json) throws Exception {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Content-Type", "application/json")
            .POST(BodyPublishers.ofString(json));
    if (key != null) {
      builder.header("Idempotency-Key", key);
    }
    return http.send(builder.build(), BodyHandlers.ofString());
  }

  private static String dispenseBody(String txId, String amount) {
    return """
        {"transactionId":"%s","terminalId":"atm-01",\
        "money":{"amount":"%s","currency":"USD"},"reference":"ATM-TEST","provenance":"SYNTHETIC"}"""
        .formatted(txId, amount);
  }

  @Test
  void healthAndCapabilitiesDeclareAtmCashDispenseAndStatusQuery() throws Exception {
    HttpResponse<String> health = get("/finsim/v1/institution/health");
    assertThat(health.statusCode()).isEqualTo(200);
    assertThat(JsonPath.<String>read(health.body(), "$.status")).isEqualTo("UP");

    HttpResponse<String> caps = get("/finsim/v1/institution/capabilities");
    assertThat(caps.statusCode()).isEqualTo(200);
    assertThat(JsonPath.<String>read(caps.body(), "$.institutionType")).isEqualTo("ATM");
    assertThat(JsonPath.<List<String>>read(caps.body(), "$.capabilities"))
        .containsExactlyInAnyOrder("CASH_DISPENSE", "STATUS_QUERY");
  }

  @Test
  void everyReplyNamesTheStoreAndAResetMakesANewOne() throws Exception {
    String storeId =
        get("/finsim/v1/institution/health").headers().firstValue("FinSim-Store-Id").orElse("");

    assertThat(storeId).matches("[\\x21-\\x7E]{1,64}");
    String dispenses = "/finsim/v1/atm/dispenses";
    for (HttpResponse<String> response :
        List.of(
            post(dispenses, "atm-key-store", dispenseBody("tx-5630000000000001", "20.00")),
            post(dispenses, "atm-key-store", "{ not json"),
            get(dispenses + "/tx-5630000000000001"),
            get(dispenses + "/tx-5630000000000002"),
            get("/no-such-path"))) {
      assertThat(response.headers().firstValue("FinSim-Store-Id")).contains(storeId);
    }

    post("/sample/cassettes/reset", null, "");
    HttpResponse<String> lost = get(dispenses + "/tx-5630000000000001");
    assertThat(lost.statusCode()).isEqualTo(404);
    assertThat(lost.headers().firstValue("FinSim-Store-Id").orElse(storeId)).isNotEqualTo(storeId);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aResetDuringAStatusQueryNeverGivesTheOldStoreTheAnswerOfTheNewOne(boolean beforeTheLookup)
      throws Exception {
    String txId = "tx-5630000000000003";
    String oldStore = storeIdOf(post(DISPENSES, "atm-key-race", dispenseBody(txId, "200.00")));
    doAnswer(resetOnce(beforeTheLookup)).when(atmService).status(any());

    HttpResponse<String> raced = get(DISPENSES + "/" + txId);
    HttpResponse<String> next = get(DISPENSES + "/" + txId);

    assertThat(next.statusCode()).isEqualTo(404);
    assertThat(storeIdOf(next)).isNotEqualTo(oldStore);
    assertThat(raced.statusCode()).isEqualTo(beforeTheLookup ? 404 : 200);
    assertThat(storeIdOf(raced)).isEqualTo(beforeTheLookup ? storeIdOf(next) : oldStore);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aResetDuringADispenseNamesTheStoreThatRecordedIt(boolean beforeTheDispense)
      throws Exception {
    String txId = "tx-5630000000000004";
    String oldStore = storeIdOf(get(DISPENSES + "/" + txId));
    doAnswer(resetOnce(beforeTheDispense)).when(atmService).dispense(any(), any());

    HttpResponse<String> raced = post(DISPENSES, "atm-key-race", dispenseBody(txId, "200.00"));
    HttpResponse<String> status = get(DISPENSES + "/" + txId);

    assertThat(raced.statusCode()).isEqualTo(201);
    assertThat(storeIdOf(status)).isNotEqualTo(oldStore);
    assertThat(status.statusCode()).isEqualTo(beforeTheDispense ? 200 : 404);
    assertThat(storeIdOf(raced)).isEqualTo(beforeTheDispense ? storeIdOf(status) : oldStore);
  }

  /** Resets the ATM right before or right after the first call, as another request could. */
  private Answer<Object> resetOnce(boolean before) {
    AtomicBoolean done = new AtomicBoolean();
    return call -> {
      boolean reset = done.compareAndSet(false, true);
      if (reset && before) {
        atmService.reset();
      }
      Object result = call.callRealMethod();
      if (reset && !before) {
        atmService.reset();
      }
      return result;
    };
  }

  private static String storeIdOf(HttpResponse<String> response) {
    List<String> ids = response.headers().allValues("FinSim-Store-Id");
    assertThat(ids).hasSize(1);
    return ids.getFirst();
  }

  @Test
  void dispenseDecrementsCassettesIdempotentlyAndHandlesPartialJamAndPowerLoss() throws Exception {
    String key = "atm-key-" + UUID.randomUUID();
    String txId = "tx-1111222233334444";

    HttpResponse<String> first =
        post("/finsim/v1/atm/dispenses", key, dispenseBody(txId, "200.00"));
    assertThat(first.statusCode()).isEqualTo(201);
    assertThat(JsonPath.<String>read(first.body(), "$.status")).isEqualTo("DISPENSED");
    assertThat(JsonPath.<String>read(first.body(), "$.dispensedAmount")).isEqualTo("200.00");
    assertThat(JsonPath.<String>read(first.body(), "$.unfulfilledAmount")).isEqualTo("0.00");
    assertThat(JsonPath.<String>read(first.body(), "$.provenance")).isEqualTo("SYNTHETIC");

    // Identical replay returns 200 without decrementing cash twice
    HttpResponse<String> replay =
        post("/finsim/v1/atm/dispenses", key, dispenseBody(txId, "200.00"));
    assertThat(replay.statusCode()).isEqualTo(200);
    HttpResponse<String> cassettes = get("/sample/cassettes");
    assertThat(JsonPath.<String>read(cassettes.body(), "$.totalCash")).isEqualTo("3450");

    // Different body with same key -> 409 IDEMPOTENCY_CONFLICT
    HttpResponse<String> conflict =
        post("/finsim/v1/atm/dispenses", key, dispenseBody(txId, "100.00"));
    assertThat(conflict.statusCode()).isEqualTo(409);

    // Armed PARTIAL_JAM: request 200, dispense 80
    post(
        "/sample/faults",
        null,
        """
        {"mode":"PARTIAL_JAM","partialAmount":"80.00"}""");
    String jamTx = "tx-2222333344445555";
    HttpResponse<String> jam =
        post(
            "/finsim/v1/atm/dispenses",
            "atm-jam-" + UUID.randomUUID(),
            dispenseBody(jamTx, "200.00"));
    assertThat(jam.statusCode()).isEqualTo(201);
    assertThat(JsonPath.<String>read(jam.body(), "$.status")).isEqualTo("PARTIALLY_DISPENSED");
    assertThat(JsonPath.<String>read(jam.body(), "$.dispensedAmount")).isEqualTo("80.00");
    assertThat(JsonPath.<String>read(jam.body(), "$.unfulfilledAmount")).isEqualTo("120.00");
    assertThat(JsonPath.<String>read(jam.body(), "$.reasonCode")).isEqualTo("ATM_HARDWARE_FAULT");

    // Armed POWER_LOSS_AFTER_PARTIAL: DIAGNOSTICS_PENDING first, then settles to
    // PARTIALLY_DISPENSED
    post(
        "/sample/faults",
        null,
        """
        {"mode":"POWER_LOSS_AFTER_PARTIAL","partialAmount":"60.00","pendingPolls":1}""");
    String powerTx = "tx-3333444455556666";
    HttpResponse<String> powerRes =
        post(
            "/finsim/v1/atm/dispenses",
            "atm-pwr-" + UUID.randomUUID(),
            dispenseBody(powerTx, "100.00"));
    assertThat(powerRes.statusCode()).isEqualTo(201);
    assertThat(JsonPath.<String>read(powerRes.body(), "$.status")).isEqualTo("DIAGNOSTICS_PENDING");

    HttpResponse<String> poll1 = get("/finsim/v1/atm/dispenses/" + powerTx);
    assertThat(JsonPath.<String>read(poll1.body(), "$.status")).isEqualTo("DIAGNOSTICS_PENDING");
    HttpResponse<String> poll2 = get("/finsim/v1/atm/dispenses/" + powerTx);
    assertThat(JsonPath.<String>read(poll2.body(), "$.status")).isEqualTo("PARTIALLY_DISPENSED");
    assertThat(JsonPath.<String>read(poll2.body(), "$.dispensedAmount")).isEqualTo("60.00");

    // Unknown dispense returns 404
    assertThat(get("/finsim/v1/atm/dispenses/tx-unknown").statusCode()).isEqualTo(404);
  }
}
