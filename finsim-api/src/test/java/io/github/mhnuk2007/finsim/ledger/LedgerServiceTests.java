package io.github.mhnuk2007.finsim.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.github.mhnuk2007.finsim.core.AccountRef;
import io.github.mhnuk2007.finsim.core.JournalEntryType;
import io.github.mhnuk2007.finsim.core.PostingDirection;
import io.github.mhnuk2007.finsim.ledger.LedgerDtos.AccountBalanceView;
import io.github.mhnuk2007.finsim.ledger.LedgerDtos.JournalEntryView;
import io.github.mhnuk2007.finsim.ledger.internal.AccountEntity;
import io.github.mhnuk2007.finsim.ledger.internal.AccountRepository;
import io.github.mhnuk2007.finsim.ledger.internal.JournalEntryEntity;
import io.github.mhnuk2007.finsim.ledger.internal.JournalEntryRepository;
import io.github.mhnuk2007.finsim.ledger.internal.JournalPostingEntity;
import io.github.mhnuk2007.finsim.ledger.internal.JournalPostingRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("LedgerService unit tests")
class LedgerServiceTests {

  private static final String RUN_ID = "test-run";
  private static final String INSTITUTION = "BANK_A";
  private static final String ACCOUNT = "ACC_001";
  private static final String CURRENCY = "USD";
  private static final String TRANSACTION_ID = "TXN_001";

  private static final Instant NOW =
    Instant.parse("2026-12-01T10:00:00Z");

  @Mock
  private AccountRepository accountRepository;

  @Mock
  private JournalEntryRepository journalEntryRepository;

  @Mock
  private JournalPostingRepository journalPostingRepository;

  private LedgerService ledgerService;

  @BeforeEach
  void setUp() {
    ledgerService = new LedgerService(
      accountRepository,
      journalEntryRepository,
      journalPostingRepository,
      null,
      null,
      null
    );
  }

  private AccountEntity mockAccount(
    String id,
    String runId,
    String institution,
    String reference,
    String currency,
    String settled,
    String reserved) {

    AccountEntity account = mock(AccountEntity.class);

    when(account.getId()).thenReturn(id);
    when(account.getSimulationRunId()).thenReturn(runId);
    when(account.getInstitutionId()).thenReturn(institution);
    when(account.getAccountReference()).thenReturn(reference);
    when(account.getCurrency()).thenReturn(currency);
    when(account.getSettledBalance())
      .thenReturn(new BigDecimal(settled));
    when(account.getReservedBalance())
      .thenReturn(new BigDecimal(reserved));
    when(account.getProvenance()).thenReturn("SYNTHETIC");

    when(account.availableBalance())
      .thenReturn(
        new BigDecimal(settled)
          .subtract(new BigDecimal(reserved)));

    return account;
  }

  private JournalEntryEntity mockEntry(String id) {
    JournalEntryEntity entry = mock(JournalEntryEntity.class);

    when(entry.getId()).thenReturn(id);
    when(entry.getSimulationRunId()).thenReturn(RUN_ID);
    when(entry.getTransactionId()).thenReturn(TRANSACTION_ID);
    when(entry.getIdempotencyKey()).thenReturn("IDEM_" + id);
    when(entry.getEntryType()).thenReturn(JournalEntryType.STANDARD);
    when(entry.getReversesEntryId()).thenReturn(null);
    when(entry.getScenarioSeed()).thenReturn(123L);
    when(entry.getVirtualTimestamp()).thenReturn(NOW);
    when(entry.getCreatedAt()).thenReturn(NOW);
    when(entry.getDescription()).thenReturn("Test transaction");
    when(entry.getProvenance()).thenReturn("SYNTHETIC");

    return entry;
  }

  private JournalPostingEntity mockPosting(
    String id,
    String entryId,
    String accountId,
    PostingDirection direction,
    String amount,
    String currency,
    int sequence) {

    JournalPostingEntity posting = mock(JournalPostingEntity.class);

    when(posting.getId()).thenReturn(id);
    when(posting.getJournalEntryId()).thenReturn(entryId);
    when(posting.getAccountId()).thenReturn(accountId);
    when(posting.getDirection()).thenReturn(direction);
    when(posting.getAmount()).thenReturn(new BigDecimal(amount));
    when(posting.getCurrency()).thenReturn(currency);
    when(posting.getSequenceNum()).thenReturn(sequence);

    return posting;
  }

  // ---------------------------------------------------------
  // BALANCE TESTS
  // ---------------------------------------------------------

  @Nested
  @DisplayName("Account balance tests")
  class AccountBalanceTests {

    @Test
    @DisplayName("Should return account balances for a simulation run")
    void shouldReturnAccountBalancesForSimulationRun() {

      AccountEntity account = mockAccount(
        "ACC_ID_1",
        RUN_ID,
        INSTITUTION,
        ACCOUNT,
        CURRENCY,
        "1000.00000000",
        "200.00000000"
      );

      when(accountRepository
        .findBySimulationRunIdOrderByInstitutionIdAscAccountReferenceAscCurrencyAsc(
          RUN_ID))
        .thenReturn(List.of(account));

      List<AccountBalanceView> result =
        ledgerService.listAccountBalances(RUN_ID);

      assertThat(result).hasSize(1);

      AccountBalanceView balance = result.getFirst();

      assertThat(balance.accountId()).isEqualTo("ACC_ID_1");
      assertThat(balance.simulationRunId()).isEqualTo(RUN_ID);
      assertThat(balance.account())
        .isEqualTo(AccountRef.of(INSTITUTION, ACCOUNT));
      assertThat(balance.currency()).isEqualTo(CURRENCY);
      assertThat(balance.settledBalance())
        .isEqualByComparingTo("1000.00000000");
      assertThat(balance.reservedBalance())
        .isEqualByComparingTo("200.00000000");
      assertThat(balance.availableBalance())
        .isEqualByComparingTo("800.00000000");
      assertThat(balance.provenance()).isEqualTo("SYNTHETIC");
    }

    @Test
    @DisplayName("Should return empty list when no accounts exist")
    void shouldReturnEmptyListWhenNoAccountsExist() {

      when(accountRepository
        .findBySimulationRunIdOrderByInstitutionIdAscAccountReferenceAscCurrencyAsc(
          RUN_ID))
        .thenReturn(List.of());

      List<AccountBalanceView> result =
        ledgerService.listAccountBalances(RUN_ID);

      assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("Should use default simulation run when run ID is null")
    void shouldUseDefaultRunWhenSimulationRunIdIsNull() {

      String defaultRun = "default-run";

      when(accountRepository
        .findBySimulationRunIdOrderByInstitutionIdAscAccountReferenceAscCurrencyAsc(
          defaultRun))
        .thenReturn(List.of());

      ledgerService.listAccountBalances(null);

      verify(accountRepository)
        .findBySimulationRunIdOrderByInstitutionIdAscAccountReferenceAscCurrencyAsc(
          defaultRun);
    }

    @Test
    @DisplayName("Should use default simulation run when run ID is blank")
    void shouldUseDefaultRunWhenSimulationRunIdIsBlank() {

      String defaultRun = "default-run";

      when(accountRepository
        .findBySimulationRunIdOrderByInstitutionIdAscAccountReferenceAscCurrencyAsc(
          defaultRun))
        .thenReturn(List.of());

      ledgerService.listAccountBalances(" ");

      verify(accountRepository)
        .findBySimulationRunIdOrderByInstitutionIdAscAccountReferenceAscCurrencyAsc(
          defaultRun);
    }

    @Test
    @DisplayName("Should preserve negative settled balance")
    void shouldPreserveNegativeSettledBalance() {

      AccountEntity account = mockAccount(
        "ACC_NEG",
        RUN_ID,
        "FIXTURE_EQUITY",
        "OPENING_BALANCE",
        CURRENCY,
        "-100.50000000",
        "0.00000000"
      );

      when(accountRepository
        .findBySimulationRunIdOrderByInstitutionIdAscAccountReferenceAscCurrencyAsc(
          RUN_ID))
        .thenReturn(List.of(account));

      AccountBalanceView result =
        ledgerService.listAccountBalances(RUN_ID).getFirst();

      assertThat(result.settledBalance())
        .isEqualByComparingTo("-100.50000000");

      assertThat(result.availableBalance())
        .isEqualByComparingTo("-100.50000000");
    }

    @Test
    @DisplayName("Should calculate available balance correctly")
    void shouldCalculateAvailableBalanceCorrectly() {

      AccountEntity account = mockAccount(
        "ACC_ID_2",
        RUN_ID,
        INSTITUTION,
        ACCOUNT,
        CURRENCY,
        "500.00000000",
        "125.00000000"
      );

      when(accountRepository
        .findBySimulationRunIdOrderByInstitutionIdAscAccountReferenceAscCurrencyAsc(
          RUN_ID))
        .thenReturn(List.of(account));

      AccountBalanceView result =
        ledgerService.listAccountBalances(RUN_ID).getFirst();

      assertThat(result.availableBalance())
        .isEqualByComparingTo("375.00000000");
    }

    @Test
    @DisplayName("Should preserve negative fractional available balance")
    void shouldPreserveNegativeFractionalAvailableBalance() {

      AccountEntity account = mockAccount(
        "ACC_NEG",
        RUN_ID,
        INSTITUTION,
        ACCOUNT,
        CURRENCY,
        "-0.00000001",
        "0.00000000"
      );

      when(accountRepository
        .findBySimulationRunIdOrderByInstitutionIdAscAccountReferenceAscCurrencyAsc(
          RUN_ID))
        .thenReturn(List.of(account));

      AccountBalanceView result =
        ledgerService.listAccountBalances(RUN_ID).getFirst();

      assertThat(result.availableBalance())
        .isEqualByComparingTo("-0.00000001");
    }

    @Test
    @DisplayName("Should preserve eight decimal precision")
    void shouldPreserveEightDecimalPrecision() {

      AccountEntity account = mockAccount(
        "ACC_PRECISION",
        RUN_ID,
        INSTITUTION,
        ACCOUNT,
        CURRENCY,
        "123.12345678",
        "0.00000001"
      );

      when(accountRepository
        .findBySimulationRunIdOrderByInstitutionIdAscAccountReferenceAscCurrencyAsc(
          RUN_ID))
        .thenReturn(List.of(account));

      AccountBalanceView result =
        ledgerService.listAccountBalances(RUN_ID).getFirst();

      assertThat(result.settledBalance())
        .isEqualByComparingTo("123.12345678");

      assertThat(result.availableBalance())
        .isEqualByComparingTo("123.12345677");
    }

    @Test
    @DisplayName("Should return multiple currency balances independently")
    void shouldReturnMultipleCurrencyBalances() {

      AccountEntity usd = mockAccount(
        "ACC_USD", RUN_ID, INSTITUTION, ACCOUNT,
        "USD", "100.00000000", "0.00000000");

      AccountEntity eur = mockAccount(
        "ACC_EUR", RUN_ID, INSTITUTION, ACCOUNT,
        "EUR", "200.00000000", "0.00000000");

      when(accountRepository
        .findBySimulationRunIdOrderByInstitutionIdAscAccountReferenceAscCurrencyAsc(
          RUN_ID))
        .thenReturn(List.of(usd, eur));

      List<AccountBalanceView> result =
        ledgerService.listAccountBalances(RUN_ID);

      assertThat(result).hasSize(2);
      assertThat(result)
        .extracting(AccountBalanceView::currency)
        .containsExactly("USD", "EUR");
    }
  }

  // ---------------------------------------------------------
  // COMPOSITE ACCOUNT LOOKUP TESTS
  // ---------------------------------------------------------

  @Nested
  @DisplayName("Composite account lookup tests")
  class CompositeAccountTests {

    @Test
    @DisplayName("Should find balance using composite account identity")
    void shouldFindBalanceUsingCompositeAccountIdentity() {

      AccountRef accountRef =
        AccountRef.of(INSTITUTION, ACCOUNT);

      AccountEntity account = mockAccount(
        "ACC_ID_3",
        RUN_ID,
        INSTITUTION,
        ACCOUNT,
        CURRENCY,
        "100.00000000",
        "20.00000000"
      );

      when(accountRepository
        .findBySimulationRunIdAndInstitutionIdAndAccountReferenceAndCurrency(
          RUN_ID, INSTITUTION, ACCOUNT, CURRENCY))
        .thenReturn(Optional.of(account));

      Optional<AccountBalanceView> result =
        ledgerService.findAccountBalance(
          RUN_ID, accountRef, CURRENCY);

      assertThat(result).isPresent();
      assertThat(result.get().account())
        .isEqualTo(accountRef);
    }

    @Test
    @DisplayName("Should return empty when account does not exist")
    void shouldReturnEmptyWhenAccountDoesNotExist() {

      AccountRef accountRef =
        AccountRef.of(INSTITUTION, ACCOUNT);

      when(accountRepository
        .findBySimulationRunIdAndInstitutionIdAndAccountReferenceAndCurrency(
          RUN_ID, INSTITUTION, ACCOUNT, CURRENCY))
        .thenReturn(Optional.empty());

      Optional<AccountBalanceView> result =
        ledgerService.findAccountBalance(
          RUN_ID, accountRef, CURRENCY);

      assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("Should scope lookup to the requested simulation run")
    void shouldScopeAccountLookupToSimulationRun() {

      AccountRef accountRef =
        AccountRef.of(INSTITUTION, ACCOUNT);

      when(accountRepository
        .findBySimulationRunIdAndInstitutionIdAndAccountReferenceAndCurrency(
          "historical-run", INSTITUTION, ACCOUNT, CURRENCY))
        .thenReturn(Optional.empty());

      ledgerService.findAccountBalance(
        "historical-run", accountRef, CURRENCY);

      verify(accountRepository)
        .findBySimulationRunIdAndInstitutionIdAndAccountReferenceAndCurrency(
          "historical-run", INSTITUTION, ACCOUNT, CURRENCY);
    }

    @Test
    @DisplayName("Should resolve null run ID for account lookup")
    void shouldResolveDefaultRunForAccountLookup() {

      AccountRef accountRef =
        AccountRef.of(INSTITUTION, ACCOUNT);

      when(accountRepository
        .findBySimulationRunIdAndInstitutionIdAndAccountReferenceAndCurrency(
          "default-run", INSTITUTION, ACCOUNT, CURRENCY))
        .thenReturn(Optional.empty());

      ledgerService.findAccountBalance(
        null, accountRef, CURRENCY);

      verify(accountRepository)
        .findBySimulationRunIdAndInstitutionIdAndAccountReferenceAndCurrency(
          "default-run", INSTITUTION, ACCOUNT, CURRENCY);
    }

    @Test
    @DisplayName("Should distinguish identical account references across institutions")
    void shouldDistinguishIdenticalAccountReferencesAcrossInstitutions() {

      AccountRef first =
        AccountRef.of("BANK_A", "SAME_ACCOUNT");

      AccountRef second =
        AccountRef.of("BANK_B", "SAME_ACCOUNT");

      when(accountRepository
        .findBySimulationRunIdAndInstitutionIdAndAccountReferenceAndCurrency(
          RUN_ID, "BANK_A", "SAME_ACCOUNT", CURRENCY))
        .thenReturn(Optional.empty());

      when(accountRepository
        .findBySimulationRunIdAndInstitutionIdAndAccountReferenceAndCurrency(
          RUN_ID, "BANK_B", "SAME_ACCOUNT", CURRENCY))
        .thenReturn(Optional.empty());

      ledgerService.findAccountBalance(RUN_ID, first, CURRENCY);
      ledgerService.findAccountBalance(RUN_ID, second, CURRENCY);

      verify(accountRepository).findBySimulationRunIdAndInstitutionIdAndAccountReferenceAndCurrency(
        RUN_ID, "BANK_A", "SAME_ACCOUNT", CURRENCY);

      verify(accountRepository).findBySimulationRunIdAndInstitutionIdAndAccountReferenceAndCurrency(
        RUN_ID, "BANK_B", "SAME_ACCOUNT", CURRENCY);
    }
  }

  // ---------------------------------------------------------
  // TRANSACTION LOOKUP TESTS
  // ---------------------------------------------------------

  @Nested
  @DisplayName("Transaction lookup tests")
  class TransactionTests {

    @Test
    @DisplayName("Should return empty when transaction has no entries")
    void shouldReturnEmptyWhenTransactionHasNoEntries() {

      when(journalEntryRepository
        .findBySimulationRunIdAndTransactionIdOrderByCreatedAtAscIdAsc(
          RUN_ID, TRANSACTION_ID))
        .thenReturn(List.of());

      List<JournalEntryView> result =
        ledgerService.listEntriesForTransaction(
          RUN_ID, TRANSACTION_ID);

      assertThat(result).isEmpty();

      verifyNoInteractions(journalPostingRepository);
      verifyNoInteractions(accountRepository);
    }

    @Test
    @DisplayName("Should return entries for transaction")
    void shouldReturnEntriesForTransaction() {

      JournalEntryEntity entry =
        mockEntry("ENTRY_001");

      when(journalEntryRepository
        .findBySimulationRunIdAndTransactionIdOrderByCreatedAtAscIdAsc(
          RUN_ID, TRANSACTION_ID))
        .thenReturn(List.of(entry));

      when(journalPostingRepository
        .findByJournalEntryIdInOrderByJournalEntryIdAscSequenceNumAsc(
          List.of("ENTRY_001")))
        .thenReturn(List.of());

      List<JournalEntryView> result =
        ledgerService.listEntriesForTransaction(
          RUN_ID, TRANSACTION_ID);

      assertThat(result).hasSize(1);
      assertThat(result.getFirst().id()).isEqualTo("ENTRY_001");
      assertThat(result.getFirst().transactionId())
        .isEqualTo(TRANSACTION_ID);
    }

    @Test
    @DisplayName("Should fetch postings in one batch")
    void shouldFetchPostingsInOneBatch() {

      List<JournalEntryEntity> entries =
        List.of(
          mockEntry("ENTRY_001"),
          mockEntry("ENTRY_002"),
          mockEntry("ENTRY_003")
        );

      when(journalEntryRepository
        .findBySimulationRunIdAndTransactionIdOrderByCreatedAtAscIdAsc(
          RUN_ID, TRANSACTION_ID))
        .thenReturn(entries);

      when(journalPostingRepository
        .findByJournalEntryIdInOrderByJournalEntryIdAscSequenceNumAsc(
          List.of("ENTRY_001", "ENTRY_002", "ENTRY_003")))
        .thenReturn(List.of());

      ledgerService.listEntriesForTransaction(
        RUN_ID, TRANSACTION_ID);

      verify(journalPostingRepository, times(1))
        .findByJournalEntryIdInOrderByJournalEntryIdAscSequenceNumAsc(
          List.of("ENTRY_001", "ENTRY_002", "ENTRY_003"));
    }

    @Test
    @DisplayName("Should preserve transaction entry order")
    void shouldPreserveTransactionEntryOrder() {

      JournalEntryEntity first =
        mockEntry("ENTRY_001");

      JournalEntryEntity second =
        mockEntry("ENTRY_002");

      when(journalEntryRepository
        .findBySimulationRunIdAndTransactionIdOrderByCreatedAtAscIdAsc(
          RUN_ID, TRANSACTION_ID))
        .thenReturn(List.of(first, second));

      when(journalPostingRepository
        .findByJournalEntryIdInOrderByJournalEntryIdAscSequenceNumAsc(
          List.of("ENTRY_001", "ENTRY_002")))
        .thenReturn(List.of());

      List<JournalEntryView> result =
        ledgerService.listEntriesForTransaction(
          RUN_ID, TRANSACTION_ID);

      assertThat(result)
        .extracting(JournalEntryView::id)
        .containsExactly("ENTRY_001", "ENTRY_002");
    }

    @Test
    @DisplayName("Should preserve journal entry metadata")
    void shouldPreserveJournalEntryMetadata() {

      JournalEntryEntity entry =
        mockEntry("ENTRY_001");

      when(journalEntryRepository
        .findBySimulationRunIdAndTransactionIdOrderByCreatedAtAscIdAsc(
          RUN_ID, TRANSACTION_ID))
        .thenReturn(List.of(entry));

      when(journalPostingRepository
        .findByJournalEntryIdInOrderByJournalEntryIdAscSequenceNumAsc(
          List.of("ENTRY_001")))
        .thenReturn(List.of());

      JournalEntryView result =
        ledgerService.listEntriesForTransaction(
          RUN_ID, TRANSACTION_ID).getFirst();

      assertThat(result.simulationRunId()).isEqualTo(RUN_ID);
      assertThat(result.transactionId()).isEqualTo(TRANSACTION_ID);
      assertThat(result.entryType()).isEqualTo(JournalEntryType.STANDARD);
      assertThat(result.description()).isEqualTo("Test transaction");
      assertThat(result.provenance()).isEqualTo("SYNTHETIC");
      assertThat(result.virtualTimestamp()).isEqualTo(NOW);
      assertThat(result.createdAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("Should use default simulation run for transaction lookup")
    void shouldUseDefaultRunForTransactionLookup() {

      when(journalEntryRepository
        .findBySimulationRunIdAndTransactionIdOrderByCreatedAtAscIdAsc(
          "default-run", TRANSACTION_ID))
        .thenReturn(List.of());

      ledgerService.listEntriesForTransaction(
        null, TRANSACTION_ID);

      verify(journalEntryRepository)
        .findBySimulationRunIdAndTransactionIdOrderByCreatedAtAscIdAsc(
          "default-run", TRANSACTION_ID);
    }

    @Test
    @DisplayName("Should scope transaction lookup to requested run")
    void shouldScopeTransactionLookupToRequestedRun() {

      when(journalEntryRepository
        .findBySimulationRunIdAndTransactionIdOrderByCreatedAtAscIdAsc(
          "historical-run", TRANSACTION_ID))
        .thenReturn(List.of());

      ledgerService.listEntriesForTransaction(
        "historical-run", TRANSACTION_ID);

      verify(journalEntryRepository)
        .findBySimulationRunIdAndTransactionIdOrderByCreatedAtAscIdAsc(
          "historical-run", TRANSACTION_ID);
    }

    @Test
    @DisplayName("Should return an empty posting list for an entry without postings")
    void shouldReturnEntryWithoutPostings() {

      JournalEntryEntity entry =
        mockEntry("ENTRY_001");

      when(journalEntryRepository
        .findBySimulationRunIdAndTransactionIdOrderByCreatedAtAscIdAsc(
          RUN_ID, TRANSACTION_ID))
        .thenReturn(List.of(entry));

      when(journalPostingRepository
        .findByJournalEntryIdInOrderByJournalEntryIdAscSequenceNumAsc(
          List.of("ENTRY_001")))
        .thenReturn(List.of());

      List<JournalEntryView> result =
        ledgerService.listEntriesForTransaction(
          RUN_ID, TRANSACTION_ID);

      assertThat(result).hasSize(1);
      assertThat(result.getFirst().postings()).isEmpty();

      verifyNoInteractions(accountRepository);
    }

    @Test
    @DisplayName("Should use UNKNOWN account reference when account is missing")
    void shouldUseUnknownAccountReferenceWhenAccountIsMissing() {

      JournalEntryEntity entry =
        mockEntry("ENTRY_001");

      JournalPostingEntity posting =
        mockPosting(
          "POST_001", "ENTRY_001", "MISSING_ACC",
          PostingDirection.DEBIT, "10.00000000",
          CURRENCY, 1);

      when(journalEntryRepository
        .findBySimulationRunIdAndTransactionIdOrderByCreatedAtAscIdAsc(
          RUN_ID, TRANSACTION_ID))
        .thenReturn(List.of(entry));

      when(journalPostingRepository
        .findByJournalEntryIdInOrderByJournalEntryIdAscSequenceNumAsc(
          List.of("ENTRY_001")))
        .thenReturn(List.of(posting));

      when(accountRepository.findAllById(anySet()))
        .thenReturn(List.of());

      JournalEntryView result =
        ledgerService.listEntriesForTransaction(
          RUN_ID, TRANSACTION_ID).getFirst();

      assertThat(result.postings().getFirst().account())
        .isEqualTo(AccountRef.of("UNKNOWN", "MISSING_ACC"));
    }
  }
}
