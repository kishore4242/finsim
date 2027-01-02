package io.github.mhnuk2007.finsim.samples.atm;

import io.github.mhnuk2007.finsim.samples.atm.AtmService.Reply;
import io.github.mhnuk2007.finsim.samples.atm.AtmService.SampleFaultSpec;
import io.github.mhnuk2007.finsim.samples.atm.Contract.AtmDispenseRequest;
import io.github.mhnuk2007.finsim.samples.atm.Contract.Capabilities;
import io.github.mhnuk2007.finsim.samples.atm.Contract.Health;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * The {@code /finsim/v1/atm/*} participant contract plus non-contract sample inspection helpers.
 */
@RestController
class AtmController {

  private final AtmService atm;

  AtmController(AtmService atm) {
    this.atm = atm;
  }

  @GetMapping("/finsim/v1/institution/health")
  Health health() {
    return new Health("UP", List.of("finsim/v1"));
  }

  @GetMapping("/finsim/v1/institution/capabilities")
  Capabilities capabilities() {
    return new Capabilities(
        "ATM", List.of("CASH_DISPENSE", "STATUS_QUERY"), atm.properties().currencies());
  }

  @PostMapping("/finsim/v1/atm/dispenses")
  ResponseEntity<Object> dispense(
      @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
      @RequestBody AtmDispenseRequest request,
      HttpServletResponse response) {
    return send(atm.dispense(idempotencyKey, request), response);
  }

  @GetMapping("/finsim/v1/atm/dispenses/{transactionId}")
  ResponseEntity<Object> dispenseStatus(
      @PathVariable("transactionId") String transactionId, HttpServletResponse response) {
    return send(atm.status(transactionId), response);
  }

  /** Replaces the filter's store ID: a reset since then would pair it with another store. */
  private static ResponseEntity<Object> send(Reply reply, HttpServletResponse response) {
    response.setHeader(StoreIdFilter.HEADER, reply.storeId());
    return ResponseEntity.status(reply.status()).body(reply.body());
  }

  /** Demo helper (non-contract): inspect physical cassette denomination counts and stock. */
  @GetMapping("/sample/cassettes")
  Map<String, Object> cassettes() {
    return atm.cassetteSnapshot();
  }

  /** Demo helper (non-contract): reset cassette stock and armed fault behavior. */
  @PostMapping("/sample/cassettes/reset")
  Map<String, Object> reset() {
    atm.reset();
    return atm.cassetteSnapshot();
  }

  /** Demo helper (non-contract): arm next dispense fault simulation mode. */
  @PostMapping("/sample/faults")
  SampleFaultSpec armFault(@RequestBody SampleFaultSpec spec) {
    return atm.armFault(spec);
  }
}
