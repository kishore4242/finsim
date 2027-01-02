package io.github.mhnuk2007.finsim.transfer.internal;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.mhnuk2007.finsim.core.ApiErrorCode;
import io.github.mhnuk2007.finsim.core.AtmDispenseStatus;
import io.github.mhnuk2007.finsim.core.DispenseConservation;
import io.github.mhnuk2007.finsim.core.Emitter;
import io.github.mhnuk2007.finsim.core.IpAddressSupport;
import io.github.mhnuk2007.finsim.core.PaymentLegEvidence;
import io.github.mhnuk2007.finsim.core.ReasonCode;
import io.github.mhnuk2007.finsim.core.Transfer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Collection;
import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Component
public class ParticipantClient {

  /** Names the store behind a reply, so that a store that lost its payments is noticed. */
  static final String STORE_ID_HEADER = "FinSim-Store-Id";

  private static final Logger log = LoggerFactory.getLogger(ParticipantClient.class);
  // No comma: a proxy can join two headers into one.
  private static final Pattern STORE_ID = Pattern.compile("[!-+\\--~]{1,64}");

  private final Map<String, HeardStoreId> storeIds = new ConcurrentHashMap<>();
  private final AtomicLong calls = new AtomicLong();
  private final RestClient restClient;
  private final boolean allowPrivateAddresses;
  private final Set<String> internalHosts;

  public ParticipantClient() {
    this(true);
  }

  public ParticipantClient(boolean allowPrivateAddresses) {
    this(allowPrivateAddresses, List.of());
  }

  @Autowired
  public ParticipantClient(
      @Value("${finsim.registry.allow-private-addresses:true}") boolean allowPrivateAddresses,
      @Value("${finsim.registry.internal-hosts:}") List<String> internalHosts) {
    this(Duration.ofSeconds(2), Duration.ofSeconds(4), allowPrivateAddresses, internalHosts);
  }

  public ParticipantClient(Duration connectTimeout, Duration readTimeout) {
    this(connectTimeout, readTimeout, true);
  }

  public ParticipantClient(
      Duration connectTimeout, Duration readTimeout, boolean allowPrivateAddresses) {
    this(connectTimeout, readTimeout, allowPrivateAddresses, List.of());
  }

  public ParticipantClient(
      Duration connectTimeout,
      Duration readTimeout,
      boolean allowPrivateAddresses,
      Collection<String> internalHosts) {
    SimpleClientHttpRequestFactory factory =
        new SimpleClientHttpRequestFactory() {
          @Override
          protected void prepareConnection(HttpURLConnection connection, String httpMethod)
              throws IOException {
            super.prepareConnection(connection, httpMethod);
            // Issue #188: never auto-follow redirects (the JDK follows GET redirects by default).
            connection.setInstanceFollowRedirects(false);
          }
        };
    factory.setConnectTimeout(connectTimeout);
    factory.setReadTimeout(readTimeout);
    this.restClient =
        RestClient.builder()
            .requestFactory(factory)
            .requestInterceptor(this::rememberStoreId)
            .build();
    this.allowPrivateAddresses = allowPrivateAddresses;
    this.internalHosts = IpAddressSupport.normalizeHosts(internalHosts);
  }

  ParticipantClient(RestClient restClient) {
    this(restClient, true);
  }

  ParticipantClient(RestClient restClient, boolean allowPrivateAddresses) {
    this(restClient, allowPrivateAddresses, List.of());
  }

  ParticipantClient(
      RestClient restClient, boolean allowPrivateAddresses, Collection<String> internalHosts) {
    this.restClient = restClient.mutate().requestInterceptor(this::rememberStoreId).build();
    this.allowPrivateAddresses = allowPrivateAddresses;
    this.internalHosts = IpAddressSupport.normalizeHosts(internalHosts);
  }

  static final String IDEMPOTENCY_CONFLICT = ApiErrorCode.IDEMPOTENCY_CONFLICT.code();

  public enum CallStatus {
    COMPLETED,
    REJECTED,
    TIMED_OUT
  }

  /** The ID of a participant's store, or {@code null} for none, and the call that returned it. */
  private record HeardStoreId(String id, long call) {}

  public record PaymentCallOutcome(
      CallStatus status,
      String reasonCode,
      String participantReference,
      String errorMessage,
      @JsonInclude(JsonInclude.Include.NON_NULL) String storeId,
      @JsonInclude(JsonInclude.Include.NON_NULL) Emitter emittedBy) {

    public PaymentCallOutcome(
        CallStatus status, String reasonCode, String participantReference, String errorMessage) {
      this(status, reasonCode, participantReference, errorMessage, null, null);
    }

    private PaymentCallOutcome from(HttpHeaders headers) {
      return new PaymentCallOutcome(
          status, reasonCode, participantReference, errorMessage, storeIdIn(headers), emittedBy);
    }

    public static PaymentCallOutcome completed(String participantReference) {
      return new PaymentCallOutcome(CallStatus.COMPLETED, null, participantReference, null);
    }

    public static PaymentCallOutcome rejected(String reasonCode, String message) {
      return new PaymentCallOutcome(CallStatus.REJECTED, reasonCode, null, message);
    }

    /** FinSim itself refused the address of the participant, which never got the request. */
    public static PaymentCallOutcome notSent(String message) {
      return new PaymentCallOutcome(
          CallStatus.REJECTED,
          ReasonCode.ROUTING_ERROR.code(),
          null,
          message,
          null,
          Emitter.FINSIM);
    }

    public static PaymentCallOutcome timedOut(String message) {
      return new PaymentCallOutcome(CallStatus.TIMED_OUT, null, null, message);
    }

    /** The participant knows the key with another request, and may have applied that one. */
    public static PaymentCallOutcome conflict(String message) {
      return new PaymentCallOutcome(
          CallStatus.TIMED_OUT, IDEMPOTENCY_CONFLICT, null, conflictDetails(message));
    }

    /** Whether the outcome is open because of a conflict, which repeating the call won't end. */
    boolean needsReview() {
      return status == CallStatus.TIMED_OUT && IDEMPOTENCY_CONFLICT.equals(reasonCode);
    }
  }

  public record LegRequestPayload(
      String transactionId,
      String direction,
      String accountReference,
      MoneyPayload money,
      String reference,
      @JsonInclude(JsonInclude.Include.NON_NULL) String reversalOf,
      String provenance) {}

  public record MoneyPayload(String amount, String currency) {

    /**
     * An amount has the same text before and after it was saved, which adds zeros. Otherwise a
     * participant that gets a payment again refuses the key, since the request has changed.
     */
    static MoneyPayload of(BigDecimal amount, String currency) {
      int scale = Math.max(amount.stripTrailingZeros().scale(), minorUnits(currency));
      return new MoneyPayload(amount.setScale(scale).toPlainString(), currency);
    }

    private static int minorUnits(String currency) {
      try {
        return Currency.getInstance(currency).getDefaultFractionDigits();
      } catch (IllegalArgumentException ex) {
        return 2; // A transfer may name a currency that ISO 4217 does not have.
      }
    }
  }

  public record LegResponsePayload(
      String transactionId,
      String direction,
      String status,
      String reasonCode,
      String participantReference,
      String provenance,
      @JsonInclude(JsonInclude.Include.NON_NULL) String storeId)
      implements PaymentLegEvidence {

    public LegResponsePayload(
        String transactionId,
        String direction,
        String status,
        String reasonCode,
        String participantReference,
        String provenance) {
      this(transactionId, direction, status, reasonCode, participantReference, provenance, null);
    }

    /** The store ID comes from the header only, never from the body. */
    private LegResponsePayload from(HttpHeaders headers) {
      return new LegResponsePayload(
          transactionId,
          direction,
          status,
          reasonCode,
          participantReference,
          provenance,
          storeIdIn(headers));
    }
  }

  public record ParticipantErrorPayload(String code, String message) {}

  public enum AtmCallStatus {
    COMPLETED,
    DIAGNOSTICS_PENDING,
    REJECTED,
    INVALID_PAYLOAD,
    TIMED_OUT
  }

  public record AtmDispenseRequestPayload(
      String transactionId,
      String terminalId,
      MoneyPayload money,
      String reference,
      String provenance) {}

  public record AtmDispenseResponsePayload(
      String eventType,
      String terminalId,
      String transactionId,
      String currency,
      String requestedAmount,
      String dispensedAmount,
      String unfulfilledAmount,
      String status,
      String reasonCode,
      String provenance) {}

  public record AtmCallOutcome(
      AtmCallStatus status,
      AtmDispenseResponsePayload response,
      String reasonCode,
      String errorMessage) {

    public static AtmCallOutcome completed(AtmDispenseResponsePayload response) {
      return new AtmCallOutcome(AtmCallStatus.COMPLETED, response, response.reasonCode(), null);
    }

    public static AtmCallOutcome diagnosticsPending(AtmDispenseResponsePayload response) {
      return new AtmCallOutcome(
          AtmCallStatus.DIAGNOSTICS_PENDING, response, response.reasonCode(), null);
    }

    public static AtmCallOutcome rejected(String reasonCode, String message) {
      return new AtmCallOutcome(AtmCallStatus.REJECTED, null, reasonCode, message);
    }

    public static AtmCallOutcome invalidPayload(String message) {
      return new AtmCallOutcome(
          AtmCallStatus.INVALID_PAYLOAD, null, "ATM_CONFLICTING_OUTCOME", message);
    }

    public static AtmCallOutcome timedOut(String message) {
      return new AtmCallOutcome(AtmCallStatus.TIMED_OUT, null, null, message);
    }

    /** See {@link PaymentCallOutcome#conflict}. */
    public static AtmCallOutcome conflict(String message) {
      return new AtmCallOutcome(
          AtmCallStatus.TIMED_OUT, null, IDEMPOTENCY_CONFLICT, conflictDetails(message));
    }

    boolean needsReview() {
      return status == AtmCallStatus.TIMED_OUT && IDEMPOTENCY_CONFLICT.equals(reasonCode);
    }
  }

  private static String conflictDetails(String message) {
    return IDEMPOTENCY_CONFLICT
        + ": the participant knows this Idempotency-Key with another request, which does not tell whether it was applied: "
        + message;
  }

  /**
   * Whether one of these stages has ended in an idempotency conflict before. The stage history
   * keeps the code, also that of a conflict which an earlier version took for a rejection.
   */
  static boolean hadConflict(Transfer transfer, String... stages) {
    return transfer.getStageHistory().stream()
        .anyMatch(
            entry ->
                List.of(stages).contains(entry.stage())
                    && entry.details() != null
                    && entry.details().contains(IDEMPOTENCY_CONFLICT));
  }

  /**
   * Dispatches a payment leg (DEBIT or CREDIT) to a participant bank.
   *
   * @param baseUrl the participant base URL (e.g. http://localhost:9001)
   * @param idempotencyKey the idempotency key for this leg
   * @param request the payment leg payload
   * @return the outcome (COMPLETED, REJECTED, or TIMED_OUT)
   */
  public PaymentCallOutcome applyLeg(
      String baseUrl, String idempotencyKey, LegRequestPayload request) {
    String url = normalizeUrl(baseUrl) + "/finsim/v1/payments";
    try {
      validateTargetSafety(url);
      ResponseEntity<LegResponsePayload> reply =
          restClient
              .post()
              .uri(url)
              .header("Idempotency-Key", idempotencyKey)
              .contentType(MediaType.APPLICATION_JSON)
              .body(request)
              .retrieve()
              .onStatus(HttpStatusCode::is3xxRedirection, ParticipantClient::rejectRedirect)
              .toEntity(LegResponsePayload.class);

      LegResponsePayload response = reply.getBody();
      validateLeg(response, request.transactionId(), request.direction());
      PaymentCallOutcome outcome =
          switch (response.status()) {
            case "COMPLETED" -> PaymentCallOutcome.completed(response.participantReference());
            case "REJECTED" ->
                PaymentCallOutcome.rejected(
                    response.reasonCode(), "Participant returned REJECTED status");
            default ->
                PaymentCallOutcome.timedOut(
                    "Participant returned asynchronous status: " + response.status());
          };
      return outcome.from(reply.getHeaders());
    } catch (SecurityException ex) {
      return PaymentCallOutcome.notSent(ex.getMessage());
    } catch (ResourceAccessException ex) {
      // Timeout, connection failure, or unresolvable host -> UNKNOWN outcome
      return PaymentCallOutcome.timedOut(ex.getMessage());
    } catch (RestClientResponseException ex) {
      int statusCode = ex.getStatusCode().value();
      if (statusCode == 422 || statusCode == 400 || statusCode == 409) {
        ParticipantErrorPayload error = paymentError(ex);
        if (error == null) {
          return PaymentCallOutcome.timedOut(
              "Invalid participant error body for HTTP " + statusCode);
        }
        PaymentCallOutcome outcome =
            statusCode == 409 && IDEMPOTENCY_CONFLICT.equals(error.code())
                ? PaymentCallOutcome.conflict(error.message())
                : PaymentCallOutcome.rejected(error.code(), error.message());
        return outcome.from(ex.getResponseHeaders());
      }
      // Includes rejected 3xx redirects: an uncertain outcome, never a confirmed one.
      return PaymentCallOutcome.timedOut(
          "HTTP " + ex.getStatusCode().value() + ": " + ex.getMessage());
    } catch (Exception ex) {
      return PaymentCallOutcome.timedOut(ex.getMessage());
    }
  }

  /** A reply that cannot establish whether the requested payment leg took effect. */
  static final class IndeterminateLegException extends RestClientException {
    IndeterminateLegException(String reason) {
      super(reason);
    }
  }

  /** A leg or dispense is missing from a store that is not known to be the one before the debit. */
  static final class ReplacedStoreException extends RestClientException {
    /** Without both IDs, the participant sends an invalid one now. */
    ReplacedStoreException(String expected, String actual) {
      super(
          "The participant's store was %s before the debit and is %s now, so a missing leg does not prove that it was never received"
              .formatted(
                  describe(expected),
                  expected == null && actual == null
                      ? "sent with an invalid ID"
                      : describe(actual)));
    }

    /** The participant has never sent an ID, and the run of the payment has ended. */
    ReplacedStoreException() {
      super(
          "FinSim has heard no store ID from the participant and the simulation run of this payment has ended, so a missing leg does not prove that it was never received");
    }

    private static String describe(String storeId) {
      return storeId != null ? storeId : "without a usable ID";
    }
  }

  /**
   * Returns the last store ID of a participant, or {@code null} when it has never sent one. Asks
   * the participant, and then {@code lastSaved}, only when nothing was heard since the start. A
   * participant that stops sending its ID keeps the last one, so it is not taken for one without.
   */
  public String storeId(String baseUrl, Supplier<String> lastSaved) {
    String participant = normalizeUrl(baseUrl);
    if (!storeIds.containsKey(participant)) {
      try {
        askHealth(participant);
      } catch (RuntimeException ex) {
        log.debug("No store ID from {}: {}", participant, ex.getMessage());
      }
      // Do not ask an unreachable participant again before every payment.
      if (!storeIds.containsKey(participant)) {
        storeIds.putIfAbsent(participant, new HeardStoreId(lastSaved.get(), 0));
      }
    }
    return storeIds.get(participant).id();
  }

  /** As {@link #storeId}, but never asks the participant. */
  String knownStoreId(String baseUrl, Supplier<String> lastSaved) {
    HeardStoreId heard = storeIds.get(normalizeUrl(baseUrl));
    return heard != null ? heard.id() : lastSaved.get();
  }

  /** Asks a participant for its health now. Fails unless it names the store {@code expected}. */
  void requireStoreNow(String baseUrl, String expected) {
    HttpHeaders reply = askHealth(baseUrl);
    String storeId = storeIdIn(reply);
    if (expected == null && storeId != null) {
      throw new ReplacedStoreException(null, storeId);
    }
    requireStore(expected, reply);
  }

  private HttpHeaders askHealth(String baseUrl) {
    String url = normalizeUrl(baseUrl) + "/finsim/v1/institution/health";
    validateTargetSafety(url);
    return restClient
        .get()
        .uri(url)
        .retrieve()
        .onStatus(HttpStatusCode::is3xxRedirection, ParticipantClient::rejectRedirect)
        .toBodilessEntity()
        .getHeaders();
  }

  private ClientHttpResponse rememberStoreId(
      HttpRequest request, byte[] body, ClientHttpRequestExecution execution) throws IOException {
    long call = calls.incrementAndGet();
    ClientHttpResponse response = execution.execute(request, body);
    String storeId = storeIdIn(response.getHeaders());
    if (storeId != null) {
      // A slow reply of an earlier store does not replace the ID from a later call.
      storeIds.merge(
          request.getURI().toString().replaceFirst("/finsim/v1/.*", ""),
          new HeardStoreId(storeId, call),
          (last, heard) -> heard.call() > last.call() ? heard : last);
    }
    return response;
  }

  /** Returns the only store ID in the headers, or {@code null} if it is missing or not valid. */
  private static String storeIdIn(HttpHeaders headers) {
    List<String> storeIds = headers != null ? headers.get(STORE_ID_HEADER) : null;
    return storeIds != null
            && storeIds.size() == 1
            && STORE_ID.matcher(storeIds.getFirst()).matches()
        ? storeIds.getFirst()
        : null;
  }

  /**
   * Returns a matching leg or, only for a contractual 404 LEG_NOT_FOUND, an empty result. Protocol
   * and transport failures propagate to the resolver's UNKNOWN path. In particular, absence
   * authorizes a retry in some ADR 0001 branches, so never infer it from an empty body.
   */
  public Optional<LegResponsePayload> queryLegStatus(
      String baseUrl, String transactionId, String direction) {
    return queryLegStatus(baseUrl, transactionId, direction, null);
  }

  /** As above, and a leg counts as absent only in the store {@code expectedStoreId}, if given. */
  public Optional<LegResponsePayload> queryLegStatus(
      String baseUrl, String transactionId, String direction, String expectedStoreId) {
    String leg = direction.toUpperCase(Locale.ROOT);
    String url = normalizeUrl(baseUrl) + "/finsim/v1/payments/" + transactionId + "?leg=" + leg;
    validateTargetSafety(url);
    try {
      ResponseEntity<LegResponsePayload> reply =
          restClient
              .get()
              .uri(url)
              .retrieve()
              .onStatus(HttpStatusCode::is3xxRedirection, ParticipantClient::rejectRedirect)
              .toEntity(LegResponsePayload.class);
      validateLeg(reply.getBody(), transactionId, leg);
      return Optional.of(reply.getBody().from(reply.getHeaders()));
    } catch (RestClientResponseException ex) {
      if (ex.getStatusCode().value() != 404) {
        throw ex;
      }
      ParticipantErrorPayload error = paymentError(ex);
      if (error != null && "LEG_NOT_FOUND".equals(error.code())) {
        requireStore(expectedStoreId, ex.getResponseHeaders());
        return Optional.empty();
      }
      throw new IndeterminateLegException("Participant 404 without a valid LEG_NOT_FOUND error");
    }
  }

  /** Without an expected ID the reply may have none, but not an invalid one: that names a store. */
  private static void requireStore(String expected, HttpHeaders reply) {
    String storeId = storeIdIn(reply);
    boolean invalid = storeId == null && reply != null && reply.get(STORE_ID_HEADER) != null;
    if (expected != null ? !expected.equals(storeId) : invalid) {
      throw new ReplacedStoreException(expected, storeId);
    }
  }

  private static ParticipantErrorPayload paymentError(RestClientResponseException ex) {
    try {
      // Decoding straight into String fields would coerce numbers into valid-looking evidence.
      Map<?, ?> body = ex.getResponseBodyAs(Map.class);
      if (body != null
          && body.get("code") instanceof String code
          && !code.isBlank()
          && body.get("message") instanceof String message
          && !message.isBlank()) {
        return new ParticipantErrorPayload(code, message);
      }
      return null;
    } catch (RestClientException | IllegalStateException invalidBody) {
      return null;
    }
  }

  private static void validateLeg(
      LegResponsePayload response, String transactionId, String direction) {
    var error = PaymentLegEvidence.validationError(response, transactionId, direction);
    if (error.isPresent()) {
      throw new IndeterminateLegException(error.get());
    }
  }

  /** Issues an idempotent physical cash dispense command to an ATM participant. */
  public AtmCallOutcome dispenseCash(
      String baseUrl, String idempotencyKey, AtmDispenseRequestPayload request) {
    String url = normalizeUrl(baseUrl) + "/finsim/v1/atm/dispenses";
    try {
      validateTargetSafety(url);
      AtmDispenseResponsePayload response =
          restClient
              .post()
              .uri(url)
              .header("Idempotency-Key", idempotencyKey)
              .contentType(MediaType.APPLICATION_JSON)
              .body(request)
              .retrieve()
              .onStatus(HttpStatusCode::is3xxRedirection, ParticipantClient::rejectRedirect)
              .body(AtmDispenseResponsePayload.class);

      return validateAtmResponse(response);
    } catch (SecurityException ex) {
      return AtmCallOutcome.rejected("ROUTING_ERROR", ex.getMessage());
    } catch (ResourceAccessException ex) {
      return AtmCallOutcome.timedOut(ex.getMessage());
    } catch (RestClientResponseException ex) {
      int statusCode = ex.getStatusCode().value();
      if (statusCode == 422 || statusCode == 400 || statusCode == 409) {
        try {
          ParticipantErrorPayload error = ex.getResponseBodyAs(ParticipantErrorPayload.class);
          String code = error != null && error.code() != null ? error.code() : "ATM_HARDWARE_FAULT";
          String message = error != null ? error.message() : ex.getMessage();
          return statusCode == 409 && IDEMPOTENCY_CONFLICT.equals(code)
              ? AtmCallOutcome.conflict(message)
              : AtmCallOutcome.rejected(code, message);
        } catch (Exception ignored) {
          return AtmCallOutcome.rejected("ATM_HARDWARE_FAULT", ex.getResponseBodyAsString());
        }
      }
      return AtmCallOutcome.timedOut("HTTP " + ex.getStatusCode().value() + ": " + ex.getMessage());
    } catch (Exception ex) {
      return AtmCallOutcome.timedOut(ex.getMessage());
    }
  }

  /** A reply that cannot establish the physical dispense outcome of an ATM withdrawal. */
  static final class IndeterminateAtmStatusException extends RestClientException {
    IndeterminateAtmStatusException(String reason) {
      super(reason);
    }
  }

  /**
   * Queries an ATM participant for authoritative physical dispense status during resolution.
   *
   * <p>Returns a validated status payload or, only for a contractual {@code 404 LEG_NOT_FOUND}, an
   * empty result. Empty 2xx bodies, malformed payloads, unrelated 404s, mismatched identity or
   * provenance, contradictory amounts, and transport/5xx errors propagate so the withdrawal remains
   * {@code UNKNOWN / QUERY_DISPENSE} without issuing premature compensation.
   */
  public Optional<AtmDispenseResponsePayload> queryAtmDispenseStatus(
      String baseUrl, String transactionId) {
    return queryAtmDispenseStatus(baseUrl, transactionId, null);
  }

  /** As above, and a dispense counts as absent only in the store {@code expectedStoreId}. */
  public Optional<AtmDispenseResponsePayload> queryAtmDispenseStatus(
      String baseUrl, String transactionId, String expectedStoreId) {
    String url = normalizeUrl(baseUrl) + "/finsim/v1/atm/dispenses/" + transactionId;
    validateTargetSafety(url);
    try {
      AtmDispenseResponsePayload response =
          restClient
              .get()
              .uri(url)
              .retrieve()
              .onStatus(HttpStatusCode::is3xxRedirection, ParticipantClient::rejectRedirect)
              .body(AtmDispenseResponsePayload.class);
      validateAtmStatus(response, transactionId);
      return Optional.of(response);
    } catch (RestClientResponseException ex) {
      if (ex.getStatusCode().value() != 404) {
        throw ex;
      }
      ParticipantErrorPayload error = paymentError(ex);
      if (error != null && "LEG_NOT_FOUND".equals(error.code())) {
        requireStore(expectedStoreId, ex.getResponseHeaders());
        return Optional.empty();
      }
      throw new IndeterminateAtmStatusException(
          "ATM participant 404 without a valid LEG_NOT_FOUND error");
    }
  }

  private static void validateAtmStatus(AtmDispenseResponsePayload response, String transactionId) {
    if (response == null || response.status() == null || response.status().isBlank()) {
      throw new IndeterminateAtmStatusException(
          "ATM participant returned an empty or missing dispense status");
    }
    if (!transactionId.equals(response.transactionId())) {
      throw new IndeterminateAtmStatusException("ATM dispense status transactionId mismatch");
    }
    if (response.terminalId() == null || response.terminalId().isBlank()) {
      throw new IndeterminateAtmStatusException("ATM dispense status missing terminalId");
    }
    if (!"SYNTHETIC".equals(response.provenance())) {
      throw new IndeterminateAtmStatusException(
          "ATM dispense status requires SYNTHETIC provenance");
    }
    AtmDispenseStatus parsedStatus;
    try {
      parsedStatus = AtmDispenseStatus.valueOf(response.status().trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException ex) {
      throw new IndeterminateAtmStatusException(
          "Unrecognized ATM dispense status: " + response.status());
    }
    try {
      DispenseConservation.parse(
          response.requestedAmount(),
          response.dispensedAmount(),
          response.unfulfilledAmount(),
          response.currency(),
          parsedStatus);
    } catch (IllegalArgumentException ex) {
      throw new IndeterminateAtmStatusException("Invalid ATM dispense amounts: " + ex.getMessage());
    }
  }

  private static AtmCallOutcome validateAtmResponse(AtmDispenseResponsePayload response) {
    if (response == null || response.status() == null || response.status().isBlank()) {
      return AtmCallOutcome.timedOut("ATM participant returned empty or missing dispense response");
    }
    AtmDispenseStatus parsedStatus;
    try {
      parsedStatus = AtmDispenseStatus.valueOf(response.status().trim().toUpperCase());
    } catch (IllegalArgumentException ex) {
      return AtmCallOutcome.invalidPayload(
          "Unrecognized ATM dispense status (participants must never emit UNKNOWN): "
              + response.status());
    }
    try {
      DispenseConservation.parse(
          response.requestedAmount(),
          response.dispensedAmount(),
          response.unfulfilledAmount(),
          response.currency(),
          parsedStatus);
    } catch (IllegalArgumentException ex) {
      return AtmCallOutcome.invalidPayload(ex.getMessage());
    }
    return parsedStatus == AtmDispenseStatus.DIAGNOSTICS_PENDING
        ? AtmCallOutcome.diagnosticsPending(response)
        : AtmCallOutcome.completed(response);
  }

  /**
   * Validates the outbound target before any request is dispatched. Fails closed: a missing host,
   * an unresolvable host, or an empty resolution result never allows the request through.
   *
   * <p>Residual limitation (DNS rebinding): addresses are validated here, but the HTTP client
   * resolves the hostname again when it connects. A resolver controlled by an attacker could return
   * a different address at connect time. Closing that gap requires validating at connect time (for
   * example a custom DNS resolver in the HTTP client) and is tracked separately from #188.
   */
  private void validateTargetSafety(String targetUrl) {
    URI uri = URI.create(targetUrl);
    String rawHost = uri.getHost();
    if (rawHost == null || rawHost.isBlank()) {
      throw new SecurityException(
          "Outbound participant call rejected: target URL has no valid host");
    }
    String host = IpAddressSupport.normalizeHost(rawHost);
    if (host.isBlank()) {
      throw new SecurityException(
          "Outbound participant call rejected: target URL has no valid host");
    }
    boolean isInternalHost = internalHosts.contains(host);

    InetAddress[] addresses;
    try {
      addresses = resolveHostAddresses(host);
    } catch (UnknownHostException ex) {
      // Fail closed, but as an uncertain outcome (TIMED_OUT), not a definitive rejection.
      throw new ResourceAccessException("Participant host could not be resolved: " + rawHost, ex);
    }
    if (addresses == null || addresses.length == 0) {
      throw new ResourceAccessException("Participant host resolved to no addresses: " + rawHost);
    }

    for (InetAddress address : addresses) {
      if (IpAddressSupport.isLinkLocalOrAnyLocal(address)) {
        throw new SecurityException(
            "Outbound participant call rejected: link-local or metadata address is not allowed ("
                + rawHost
                + ")");
      }
      if (!allowPrivateAddresses
          && !isInternalHost
          && IpAddressSupport.isPrivateOrLoopback(address)) {
        throw new SecurityException(
            "Outbound participant call rejected: private or loopback address is not allowed in production ("
                + rawHost
                + ")");
      }
    }
  }

  InetAddress[] resolveHostAddresses(String host) throws UnknownHostException {
    return InetAddress.getAllByName(host);
  }

  /**
   * Redirects are never followed and never interpreted as an outcome. Headers are deliberately not
   * copied into the exception so an attacker-chosen Location cannot reach logs or error output.
   */
  private static void rejectRedirect(HttpRequest request, ClientHttpResponse response)
      throws IOException {
    throw new RestClientResponseException(
        "Participant returned an unexpected redirect; redirects are not followed",
        response.getStatusCode(),
        response.getStatusText(),
        new HttpHeaders(),
        null,
        null);
  }

  private static String normalizeUrl(String url) {
    return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
  }
}
