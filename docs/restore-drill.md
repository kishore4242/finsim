# Restore drill

This page records the last time a backup of the production stack was restored on another host ([#380](https://github.com/mhnuk2007/finsim/issues/380)). The steps are in the [deployment guide](deployment-oracle-cloud.md#backing-up-postgresql-and-restoring-on-another-host).

## 2027-01-02

| | Result |
|---|---|
| Version | `main` at [`579c81e`](https://github.com/mhnuk2007/finsim/commit/579c81e94453c6bb37b691fea0ee82ac8ac62a57), schema `V24` |
| Logs | [Both hosts](https://github.com/Nitjsefnie-OSC/finsim/actions/runs/53257136322), with the script of every step |
| Old host and new host | Two GitHub-hosted runners (Ubuntu 26.04, x86-64, 4 processors, 16 GB), each with a fresh disk. Only the backup directory and the notes of the drill (IDs and saved answers) went from one to the other |
| Data | Synthetic: two runs, 54 transfers, 60 journal entries, 122 postings. Payments went on while the backup was made |
| Age of the backup when the restore began | 174 s |
| Database restored and compared | 14 s |
| All services healthy | 196 s, with every image built from source |
| Reconciliation | All 21 tables have the rows and the content of the backup, the journal totals of both runs match (USD 1,350.00 and USD 3,435.90), and every journal entry balances |
| History | The API gives 34 answers about transfers, traces, withdrawals and the authorization of the earlier runs as before, byte for byte |
| Snapshot of the old host | Refused with `422 SNAPSHOT_INCOMPATIBLE` |

The restore refused a backup with one changed byte, and a database that had tables already.

These times are no measurement of your deployment. An Ampere or Micro instance builds more slowly, a larger database takes longer to restore, and the age of the backup depends on how often you make one. Time to provision the host, install Docker and move the domain comes on top.

## What each open payment did

The API began a new run. `bank-a`, `bank-b` and `atm-01` were new and had none of their old records. `bank-r` stands for a bank whose store came back: a stub that sends the same [store ID](contract-v1.md#store-id) on both hosts, but starts without records. Every open payment of the old run was resolved twice.

| Left open on the old host | After the restore |
|---|---|
| A transfer whose credit was applied and the reply lost | `UNKNOWN`, `needsManualReview`: the new `bank-a` does not know the debit, and its store ID is another one |
| A transfer without a saved store ID, as from before `V22`, whose debit was applied and the reply lost | The same |
| A withdrawal of USD 200 that paid out USD 80, and the reply of the ATM was lost | `UNKNOWN` with `QUERY_DISPENSE`, `needsManualReview`. Once the USD 80 were [confirmed by hand](adr/0002-atm-participant-and-partial-dispense.md#7-replaced-stores), `COMPENSATE_UNFULFILLED`; the new bank was sent no credit |
| The same withdrawal, whose bank had applied the credit for the missing USD 120, and that reply was lost | `UNKNOWN` with `COMPENSATE_UNFULFILLED`, `needsManualReview`. The credit was not sent again |
| The same, with the credit rejected by `bank-r` | As before, still flagged. The credit was not sent again, although the bank would have taken it now |
| The same, with a credit that never reached `bank-r` | `COMPLETED`. The credit was sent once, since the store is the same |
| An authorization with USD 60 on hold | Readable. Capture and void answer `409 SIMULATION_RUN_ENDED` |

The withdrawals were tried both with a bank that declares `STATUS_QUERY` and with one that does not. None of these requests changed the balance of `bank-a`. When the same replies were lost in the new run, where the participants have their records, one `resolve` completed each withdrawal, and the account was down by exactly the cash paid out.

A payment and a withdrawal that named the old run in `FinSim-Simulation-Run` were refused with `409 SIMULATION_RUN_ENDED`, and no transfer was stored. **An old key sent without that header still makes a second payment** in the new run.

## What did not come back

- **The participants' records.** FinSim keeps what it knows about an open payment, but only the records of the original bank or ATM can settle it.
- **The hold.** It can be [read](architecture/authorizations.md#virtual-time-and-simulation-runs), and it stays as it is: moving the new clock past its expiry changed nothing.
- **Fault rules.** The list was empty, although the backup had one. The [deployment guide](deployment-oracle-cloud.md#state-after-a-restore) lists the other state that a restore clears.

## Sealed journal entries

A journal entry is sealed by the number of the transaction that wrote it, and a new cluster counts from the start again. At the end of this drill the new host had reached transaction 985, while the restored entries carry the numbers 762 to 1305. A transaction that had the number of a restored entry tried to append to it and was refused. Before `V19__seal_restored_journal_entries.sql`, a transaction that got the number of an old entry could append balanced postings to it. `RestoredJournalSealingTests` restores two dumps into a fresh cluster, one with `COPY` and one with `INSERT` statements, as a role without superuser rights. It freezes the entries, moves the counter to their numbers and tries to append: every append is refused, and new entries work as before, also across savepoints.

The migration compares the age of the row, which PostgreSQL counts in 32 bits. Freezing keeps the row's transaction number, so frozen entries stay sealed too. One case is left: the new cluster runs more than 2^31 (about 2.1 billion) transactions after the restore, and one of them gets exactly the number of a restored entry. Only a backup of a cluster that had run that many itself has such numbers.

A data-only restore into a migrated database needs the triggers off, as it did before: the trigger sees an entry of another transaction and refuses its postings.

## Before resuming payments

Check the active run, and compare outstanding payments and holds with the records of the original participants before you resolve or repeat anything. If those records are missing, keep the outcome unresolved: that a replacement does not know a payment says nothing about what the original participant did.

Three kinds of open payment need different handling. `stageHistory` tells them apart:

| | What is known | What `resolve` does | What to do |
|---|---|---|---|
| **Lost acknowledgement**: a timeout, or no answer | Nothing: the leg may have been applied | Asks the participant, and its record of the leg decides. What a missing leg leads to depends on the leg, as listed below. A bank without `STATUS_QUERY` is not asked about a compensation: it gets it again with the original key, if its store ID still fits | `resolve`, if the participant has its original records. If it was replaced, look the payment up in those records |
| **Definitive rejection**: the participant refused the leg | The leg was not applied | After a refused credit of a transfer, reverses the debit. A refused compensation of a withdrawal (`COMPENSATING_CREDIT_REJECTED`) is never sent again, and the withdrawal keeps `needsManualReview` | For a refused compensation, clear the missing cash with the bank. Only a completed credit in the bank's own record settles the withdrawal in FinSim |
| **Idempotency conflict**: `409 IDEMPOTENCY_CONFLICT` | The participant has seen the key with another request. Whether it applied that one is open | Reverses and compensates nothing because of it. Asks again, and the participant's record of the leg decides. Until then the payment keeps `needsManualReview`, also after a later timeout. A bank without `STATUS_QUERY` is not sent a compensation again | Look the key up in the participant's records. Do not send the payment again under a new key |

When the participant reports a leg as missing, `resolve` first checks the [store ID rules](adr/0001-resolving-unknown-transfers.md#replaced-stores). Where they do not establish that the participant still has its original records, the payment stays `UNKNOWN` with `needsManualReview`, and nothing is sent. Where they do, the leg counts as never received:

- **Source debit:** it is not sent again. The payment ends `REJECTED`, since no money moved.
- **ATM dispense:** it is never sent again, because cash could come out after the customer has left. FinSim initiates full compensation, subject to the issuing bank's recovery safeguards. If compensation cannot be confirmed, the withdrawal remains `UNKNOWN`.
- **Credit, reversal or compensation:** it may be sent again with its original key. A compensation that the bank has refused is not, nor one that ended in an idempotency conflict at a bank without `STATUS_QUERY`.

The rules are in ADR 0001 ([replaced stores](adr/0001-resolving-unknown-transfers.md#replaced-stores), [conflicts](adr/0001-resolving-unknown-transfers.md#idempotency-conflicts)) and [ADR 0002](adr/0002-atm-participant-and-partial-dispense.md#7-replaced-stores). A payment from before `V22` has no saved store ID, so a missing leg needs a manual review after every restore.

If a bank of your own keeps its store in a database, restoring that backup also restores the store ID in it, next to a payment history that can be older than the last payment. Before the restored bank answers its first request:

1. Keep the bank stopped while its database is restored.
2. Replace the stored ID with a new random one, also when you believe that no payment is missing.
3. Start the bank, and check that `GET /finsim/v1/institution/health` sends the new `FinSim-Store-Id`.

Skip the second step only for a plain restart on the same, complete data.

## Limits of this drill

- The data is synthetic, and both hosts ran the same version. A restore into a newer version was not tried.
- `bank-r` is a stub that keeps its store ID but starts without records. The restore of a real bank's database was not tried.
- No idempotency conflict was made on the hosts. The automated tests cover them, also when a timeout follows ([#597](https://github.com/mhnuk2007/finsim/pull/597)).
- Payments made after the backup are not in the restored database. Only the participants' records can show them.

The drill covers the six recovery points of [#563](https://github.com/mhnuk2007/finsim/issues/563).

## Repeat it

Use two disposable hosts and synthetic data, never the production host.

1. Start the stack on the first host with `FINSIM_SIMULATION_CONTROL_ENABLED=true` and `FINSIM_PLATFORM_FAULT_INJECTION_ENABLED=true`. Send a payment, reset the simulation, send another one, and take a snapshot. A snapshot is refused while a transfer is `UNKNOWN`.
2. Leave payments open: lose the reply to a credit with a `TIMEOUT` rule of the behavior `RESPONSE_LOST_AFTER_PROCESSING`. Let the ATM pay out a part of a withdrawal, and lose its reply (stage `ATM_DISPENSE`) or the one of the bank (stage `COMPENSATE_UNFULFILLED`). Authorize an amount and capture a part of it.
3. Save the answers of `GET /api/v1/transfers/{transactionId}` and `/trace`, and those about the withdrawals and the authorization. Run `scripts/restore-drill.sh backup ./backup` while more payments go on.
4. Copy `backup` into the checkout on the second host, and make a second copy there, `backup-damaged`, with one changed byte in its dump. Check that `scripts/restore-drill.sh restore ./backup-damaged` refuses it, then run `scripts/restore-drill.sh restore ./backup`.
5. Compare the same answers, and restore the snapshot (expect `422`). Resolve each open payment twice. Check its state, the balances of the banks and the journal totals of the old run. Capture and void the authorization, and send an old payment with its run in `FinSim-Simulation-Run` (expect `409`).
6. Replace the record on this page: date, version, hosts, times, age of the backup and what differed.
