package io.github.mhnuk2007.finsim.ledger.internal;

import io.github.mhnuk2007.finsim.ledger.LedgerDtos.AccountEntryView;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;

@Repository
public interface JournalPostingRepository extends JpaRepository<JournalPostingEntity, String> {

  List<JournalPostingEntity> findByJournalEntryIdOrderBySequenceNumAsc(String journalEntryId);

  List<JournalPostingEntity> findByJournalEntryIdInOrderByJournalEntryIdAscSequenceNumAsc(
      Collection<String> journalEntryIds);

  @Query(
      value =
          "SELECT p.account_id AS accountId, "
              + "COALESCE(SUM(CASE WHEN p.direction = 'CREDIT' THEN p.amount ELSE -p.amount END), 0) "
              + "AS computedBalance "
              + "FROM journal_postings p "
              + "WHERE p.simulation_run_id = :runId "
              + "GROUP BY p.account_id",
      nativeQuery = true)
  List<AccountPostingAggregate> aggregateBalancesByRunId(@Param("runId") String runId);

  interface AccountPostingAggregate {
    String getAccountId();

    BigDecimal getComputedBalance();
  }

  @Query(
    value = """
        SELECT p.id               AS "postingId",
               p.direction        AS "direction",
               p.amount           AS "amount",
               p.currency         AS "currency",
               p.sequence_num     AS "sequenceNum",
               e.id               AS "entryId",
               e.transaction_id   AS "transactionId",
               e.entry_type       AS "entryType",
               e.reverses_entry_id AS "reversesEntryId",
               e.virtual_timestamp AS "virtualTimestamp",
               e.created_at       AS "postedAt",
               e.description      AS "description",
               e.provenance       AS "provenance"
        FROM journal_postings p
        JOIN accounts a        ON a.id = p.account_id
        JOIN journal_entries e ON e.id = p.journal_entry_id
        WHERE a.simulation_run_id = :simulationRunId
          AND a.institution_id = :institutionId
          AND a.account_reference = :accountReference
          AND (CAST(:currency AS varchar) IS NULL OR a.currency = :currency)
          AND (CAST(:fromTs AS timestamptz) IS NULL OR e.created_at >= :fromTs)
          AND (CAST(:toTs AS timestamptz) IS NULL OR e.created_at <= :toTs)
        ORDER BY e.created_at DESC, p.id DESC
        LIMIT :limit OFFSET :offset
        """,
    nativeQuery = true)
  List<AccountEntryView> findAccountEntries(
    @Param("simulationRunId") String simulationRunId,
    @Param("institutionId") String institutionId,
    @Param("accountReference") String accountReference,
    @Param("currency") String currency,
    @Param("fromTs") Instant fromTs,
    @Param("toTs") Instant toTs,
    @Param("limit") int limit,
    @Param("offset") int offset);

  @Query(
    value = """
        SELECT COUNT(*)
        FROM journal_postings p
        JOIN accounts a        ON a.id = p.account_id
        JOIN journal_entries e ON e.id = p.journal_entry_id
        WHERE a.simulation_run_id = :simulationRunId
          AND a.institution_id = :institutionId
          AND a.account_reference = :accountReference
          AND (CAST(:currency AS varchar) IS NULL OR a.currency = :currency)
          AND (CAST(:fromTs AS timestamptz) IS NULL OR e.created_at >= :fromTs)
          AND (CAST(:toTs AS timestamptz) IS NULL OR e.created_at <= :toTs)
        """,
    nativeQuery = true)
  long countAccountEntries(
    @Param("simulationRunId") String simulationRunId,
    @Param("institutionId") String institutionId,
    @Param("accountReference") String accountReference,
    @Param("currency") String currency,
    @Param("fromTs") Instant fromTs,
    @Param("toTs") Instant toTs);
}
