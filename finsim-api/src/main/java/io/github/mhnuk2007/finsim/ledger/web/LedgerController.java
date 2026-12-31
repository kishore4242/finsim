package io.github.mhnuk2007.finsim.ledger.web;

import io.github.mhnuk2007.finsim.core.AccountRef;
import io.github.mhnuk2007.finsim.core.LedgerInvariants;
import io.github.mhnuk2007.finsim.ledger.LedgerDtos.*;
import io.github.mhnuk2007.finsim.ledger.LedgerService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;

@RestController
@RequestMapping("/api/v1/ledger")
@Tag(
  name="Ledger",
  description = "Read the double entries")
public class LedgerController {
  private final LedgerService ledgerService;

  public LedgerController(LedgerService ledgerService){
    this.ledgerService = ledgerService;
  }

  @GetMapping("/balances")
  @Operation(summary = "List materialized account balances for a simulation run")
  public ResponseEntity<BalancePage> balances(
    @Parameter(description = "Input institution id") @RequestParam(required = false) String institutionId,
    @Parameter(description = "Input Account Reference") @RequestParam(required = false) String accountReference,
    @Parameter(description = "Currency used for that Transaction") @RequestParam(required = false) String currency,
    @Parameter(description = "Particular simulation id") @RequestParam(required = false) String simulationRunId,
    @Parameter(description = "Limit for particular request") @RequestParam(required = false, defaultValue = "25") int limit,
    @Parameter(description = "Offset for particular request") @RequestParam(required = false, defaultValue = "0") int offset) {
    PageResult<BalanceItem> result =
      ledgerService.queryBalances(
        new BalanceQuery(
          simulationRunId, institutionId, accountReference, currency, limit, offset));

    return ResponseEntity.ok(
      new BalancePage(result.items(),limit,offset, result.total()));
  }


  @GetMapping("/accounts/{institutionId}/{accountReference}/entries")
  @Operation(summary = "Paginated posting statement for a composite account")
  public ResponseEntity<AccountEntriesResponse> getAccountEntries(
    @Parameter(description = "Institution id") @PathVariable String institutionId,
    @Parameter(description = "Account reference") @PathVariable String accountReference,
    @Parameter(description = "ISO-4217 currency, e.g. USD")
    @RequestParam(required = false)
    String currency,
    @Parameter(description = "Inclusive lower bound on postedAt (ISO-8601 date-time)")
    @RequestParam(required = false)
    Instant from,
    @Parameter(description = "Inclusive upper bound on postedAt (ISO-8601 date-time)")
    @RequestParam(required = false)
    Instant to,
    @Parameter(description = "Simulation run id; defaults to the active run")
    @RequestParam(required = false)
    String simulationRunId,
    @Parameter(description = "Page size") @RequestParam(required = false, defaultValue = "25")
    int limit,
    @Parameter(description = "Rows to skip") @RequestParam(required = false, defaultValue = "0")
    int offset) {

    AccountEntries result =
      ledgerService.queryAccountEntries(
        new AccountEntryQuery(
          simulationRunId, institutionId, accountReference, currency, from, to, limit, offset));

    return ResponseEntity.ok(
      new AccountEntriesResponse(
        result.simulationRunId(),
        new AccountRef(result.institutionId(), result.accountReference()),
        result.page().items().stream().map(LedgerController::toAccountEntryItem).toList(),
        limit,
        offset,
        result.page().total()));
  }

  private static AccountEntryViewResponse toAccountEntryItem(AccountEntryViewResponse v) {
    return new AccountEntryViewResponse(
      v.postingId(), v.direction(), v.amount(), v.currency(), v.sequenceNum(),
      v.entryId(), v.transactionId(), v.entryType(), v.reversesEntryId(),
      v.virtualTimestamp(), v.postedAt(), v.description(), v.provenance());
  }

  private static String amount(BigDecimal value) {
    return value.setScale(8, RoundingMode.UNNECESSARY).toPlainString();
  }

  @GetMapping("/transactions/{transactionId}")
  @Operation(summary = "Get the List of transaction associated to that ID")
  public ResponseEntity<TransactionResponse> getTransaction(
    @Parameter(description = "Transaction Id") @PathVariable String transactionId,
    @Parameter(description = "simulation id") @RequestParam(required = false) String simulationRunId){
    TransactionView view = ledgerService.getTransaction(simulationRunId, transactionId);

    return ResponseEntity.ok(
      new TransactionResponse(
        view.simulationRunId(),
        view.transactionId(),
        view.entries().stream().map(LedgerController::toEntryItem).toList()));
  }

  private  static EntryItem toEntryItem(JournalEntryView e) {
    return new EntryItem(
      e.id(),
      e.entryType().name(),
      e.reversesEntryId(),
      e.virtualTimestamp(),
      e.createdAt(),
      e.description(),
      e.provenance(),
      e.postings().stream().map(LedgerController::toPostingItem).toList());
  }

  private static JournalPostingViewResponse toPostingItem(JournalPostingView p) {
    return new JournalPostingViewResponse(
      p.id(),
      p.accountId(),
      p.account(),
      p.direction(),
      amount(p.amount()),
      p.currency(),
      p.sequenceNum());
  }

}
