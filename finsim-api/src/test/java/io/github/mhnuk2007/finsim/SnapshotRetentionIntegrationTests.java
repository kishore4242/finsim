package io.github.mhnuk2007.finsim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

import com.jayway.jsonpath.JsonPath;
import io.github.mhnuk2007.finsim.sim.VirtualClockSnapshotParticipant;
import io.github.mhnuk2007.finsim.simulation.SimulationDtos.SnapshotRetention;
import io.github.mhnuk2007.finsim.simulation.SimulationLifecycleService;
import io.github.mhnuk2007.finsim.simulation.internal.SimulationAdvisoryLock;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** Issue #328: the snapshots that a server holds are bounded, listed and retired on request. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "finsim.simulation.max-snapshots=3")
@Import(TestcontainersConfiguration.class)
class SnapshotRetentionIntegrationTests {

  private static final String SNAPSHOTS = "/api/v1/simulations/snapshots";

  @Value("${local.server.port}")
  int port;

  @Autowired SimulationLifecycleService lifecycle;
  @Autowired JdbcTemplate jdbc;
  @MockitoSpyBean SimulationAdvisoryLock advisoryLock;
  @MockitoSpyBean VirtualClockSnapshotParticipant clockParticipant;

  private final HttpClient http = HttpClient.newHttpClient();

  @BeforeEach
  void startWithoutSnapshots() {
    doCallRealMethod().when(advisoryLock).acquireInTransaction();
    doCallRealMethod().when(clockParticipant).prepareRestore(any());
    while (!lifecycle.listSnapshots().isEmpty()) {
      lifecycle.listSnapshots().forEach(held -> lifecycle.retireSnapshot(held.snapshotId()));
    }
    lifecycle.resetToBaseline();
  }

  @Test
  @DisplayName("Issue #328: a capture at the limit is refused, and every held snapshot still works")
  void refusesACaptureAtTheLimitAndChangesNothing() throws Exception {
    List<String> held = List.of(captured("one"), captured("two"), captured("three"));
    var before = lifecycle.status();
    long rows = rowCount();

    HttpResponse<String> refused = capture("four");

    assertThat(refused.statusCode()).as(refused.body()).isEqualTo(409);
    assertThat(code(refused)).isEqualTo("SNAPSHOT_LIMIT_REACHED");
    assertThat(rowCount()).isEqualTo(rows);
    assertThat(lifecycle.status()).isEqualTo(before);
    assertThat(before.snapshots())
        .isEqualTo(new SnapshotRetention(3, 3, lifecycle.listSnapshots().get(2).createdAt()));
    for (String id : held) {
      assertThat(send("POST", SNAPSHOTS + "/" + id + "/restore", "").statusCode()).isEqualTo(200);
    }
  }

  @Test
  @DisplayName("Issue #328: retiring frees a place, keeps the record and ends the restore")
  void retiresASnapshotForGoodAndKeepsItsRecord() throws Exception {
    String id = captured("one");
    captured("two");
    captured("three");
    Map<String, Object> captured = row(id);
    long journal = journalCount();

    assertThat(send("DELETE", SNAPSHOTS + "/" + id, null).statusCode()).isEqualTo(204);
    Map<String, Object> retired = row(id);
    assertThat(send("DELETE", SNAPSHOTS + "/" + id, null).statusCode()).isEqualTo(204);

    assertThat(captured.remove("retired_at")).isNull();
    assertThat(row(id)).isEqualTo(retired).containsAllEntriesOf(captured);
    assertThat(retired.get("retired_at")).isNotNull();
    assertThat(journalCount()).isEqualTo(journal);

    String run = lifecycle.status().activeRunId();
    HttpResponse<String> restore = send("POST", SNAPSHOTS + "/" + id + "/restore", "");
    assertThat(restore.statusCode()).isEqualTo(410);
    assertThat(code(restore)).isEqualTo("SNAPSHOT_RETIRED");
    assertThat(lifecycle.status().activeRunId()).isEqualTo(run);

    assertThat(capture("four").statusCode()).isEqualTo(201);
    assertThat(JsonPath.<List<String>>read(list(), "$[*].name"))
        .containsExactly("four", "three", "two");
  }

  @Test
  @DisplayName("Issue #328: the list tells which snapshots this boot can restore")
  void listsSnapshotsOfAnEarlierBootAsNotRestorable() throws Exception {
    insertOfEarlierBoot("snap-older", "2026-01-01T00:00:00Z");
    insertOfEarlierBoot("snap-old", "2026-01-02T00:00:00Z");
    String id = captured("current");

    String listed = list();
    assertThat(JsonPath.<List<String>>read(listed, "$[*].snapshotId"))
        .containsExactly(id, "snap-old", "snap-older");
    assertThat(JsonPath.<List<Boolean>>read(listed, "$[*].restorable"))
        .containsExactly(true, false, false);
    assertThat(lifecycle.status().snapshots().retained()).isEqualTo(1);

    // One of this boot takes the place of the oldest in the list.
    captured("second");
    assertThat(JsonPath.<List<String>>read(list(), "$[*].name"))
        .containsExactly("second", "current", "snap-old");

    assertThat(send("DELETE", SNAPSHOTS + "/snap-old", null).statusCode()).isEqualTo(204);
    assertThat(JsonPath.<List<String>>read(list(), "$[*].name"))
        .containsExactly("second", "current", "snap-older");

    HttpResponse<String> missing = send("DELETE", SNAPSHOTS + "/snap-missing", null);
    assertThat(missing.statusCode()).isEqualTo(404);
    assertThat(code(missing)).isEqualTo("SNAPSHOT_NOT_FOUND");
  }

  @Test
  @DisplayName("Issue #328: snapshots of one time are listed by their IDs, the last one first")
  void listsSnapshotsOfOneTimeInAStableOrder() throws Exception {
    for (String id : List.of("snap-b", "snap-d", "snap-a", "snap-c")) {
      insertOfEarlierBoot(id, "2026-01-01T00:00:00Z");
    }
    assertThat(JsonPath.<List<String>>read(list(), "$[*].snapshotId"))
        .containsExactly("snap-d", "snap-c", "snap-b");

    List<String> held = List.of(captured("one"), captured("two"), captured("three"));
    jdbc.update("UPDATE simulation_snapshots SET created_at = '2026-01-02T00:00:00Z'");
    assertThat(JsonPath.<List<String>>read(list(), "$[*].snapshotId"))
        .containsExactlyElementsOf(held.stream().sorted(Comparator.reverseOrder()).toList());
  }

  @Test
  @DisplayName("Issue #328: sessions that retire their snapshots leave nothing behind")
  void repeatedSessionsLeaveNothingBehind() throws Exception {
    for (int session = 0; session < 10; session++) {
      String id = captured("session-" + session);
      lifecycle.restoreSnapshot(id);
      lifecycle.resetToBaseline();
      assertThat(lifecycle.status().snapshots().retained()).isEqualTo(1);
      lifecycle.retireSnapshot(id);
    }
    assertThat(lifecycle.status().snapshots()).isEqualTo(new SnapshotRetention(0, 3, null));
  }

  @Test
  @DisplayName("Issue #328: a capture or a restore that fails takes no place and releases none")
  void failuresDoNotChangeWhatIsHeld() throws Exception {
    String id = captured("one");
    SnapshotRetention before = lifecycle.status().snapshots();
    long rows = rowCount();

    doThrow(new IllegalStateException("no database")).when(advisoryLock).acquireInTransaction();
    assertThat(capture("two").statusCode()).isEqualTo(500);
    assertThat(send("POST", SNAPSHOTS + "/" + id + "/restore", "").statusCode()).isEqualTo(500);
    assertThat(lifecycle.status().snapshots()).isEqualTo(before);
    assertThat(rowCount()).isEqualTo(rows);

    doCallRealMethod().when(advisoryLock).acquireInTransaction();
    assertThat(send("POST", SNAPSHOTS + "/" + id + "/restore", "").statusCode()).isEqualTo(200);
  }

  @Test
  @DisplayName("Issue #328: a snapshot retired during its restore is restored to the end")
  void aRestoreInProgressOutlivesTheRetirement() throws Exception {
    String id = captured("one");
    doAnswer(
            call -> {
              lifecycle.retireSnapshot(id);
              return call.callRealMethod();
            })
        .when(clockParticipant)
        .prepareRestore(any());

    assertThat(send("POST", SNAPSHOTS + "/" + id + "/restore", "").statusCode()).isEqualTo(200);

    HttpResponse<String> again = send("POST", SNAPSHOTS + "/" + id + "/restore", "");
    assertThat(again.statusCode()).isEqualTo(410);
    assertThat(lifecycle.status().snapshots().retained()).isZero();
  }

  @Test
  @DisplayName("Issue #328: captures at the same time do not pass the limit")
  void concurrentCapturesDoNotPassTheLimit() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Future<Integer>> attempts = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        String name = "concurrent-" + i;
        attempts.add(pool.submit(() -> captureOnceIdle(name)));
      }
      List<Integer> statuses = new ArrayList<>();
      for (Future<Integer> attempt : attempts) {
        statuses.add(attempt.get(30, TimeUnit.SECONDS));
      }
      assertThat(statuses).filteredOn(status -> status == 201).hasSize(3);
      assertThat(statuses).filteredOn(status -> status == 409).hasSize(5);
      assertThat(lifecycle.status().snapshots().retained()).isEqualTo(3);
    } finally {
      pool.shutdownNow();
    }
  }

  /** Overlapping captures are refused as busy. Only the answer of the limit counts here. */
  private int captureOnceIdle(String name) throws Exception {
    HttpResponse<String> response = capture(name);
    while (response.statusCode() == 409 && "SIMULATION_BUSY".equals(code(response))) {
      Thread.sleep(5);
      response = capture(name);
    }
    return response.statusCode();
  }

  private void insertOfEarlierBoot(String id, String createdAt) {
    jdbc.update(
        """
        INSERT INTO simulation_snapshots
          (snapshot_id, name, source_run_id, boot_id, virtual_timestamp, payload_json,
           checksum_sha256, created_at)
        VALUES (?, ?, 'run-old', 'boot-old', '1970-01-01T00:00:00Z', '{}', 'unused', ?::timestamptz)
        """,
        id,
        id,
        createdAt);
  }

  private Map<String, Object> row(String id) {
    return jdbc.queryForMap("SELECT * FROM simulation_snapshots WHERE snapshot_id = ?", id);
  }

  private long rowCount() {
    return jdbc.queryForObject("SELECT count(*) FROM simulation_snapshots", Long.class);
  }

  private long journalCount() {
    return jdbc.queryForObject("SELECT count(*) FROM journal_entries", Long.class);
  }

  private String captured(String name) throws Exception {
    HttpResponse<String> response = capture(name);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    assertThat(JsonPath.<Boolean>read(response.body(), "$.restorable")).isTrue();
    return JsonPath.read(response.body(), "$.snapshotId");
  }

  private HttpResponse<String> capture(String name) throws Exception {
    return send("POST", SNAPSHOTS, "{\"name\":\"%s\"}".formatted(name));
  }

  private String list() throws Exception {
    HttpResponse<String> response = send("GET", SNAPSHOTS, null);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return response.body();
  }

  private static String code(HttpResponse<String> response) {
    return JsonPath.read(response.body(), "$.code");
  }

  private HttpResponse<String> send(String method, String path, String body) throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body));
    if (body != null) {
      request.header("Content-Type", "application/json");
    }
    return http.send(request.build(), BodyHandlers.ofString());
  }
}
