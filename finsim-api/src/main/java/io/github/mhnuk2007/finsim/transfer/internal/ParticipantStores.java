package io.github.mhnuk2007.finsim.transfer.internal;

import io.github.mhnuk2007.finsim.core.Transfer;
import io.github.mhnuk2007.finsim.registry.Institution;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmDispenseResponsePayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.LegResponsePayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.ReplacedStoreException;
import java.time.Instant;
import java.util.Optional;

/**
 * Status queries in which a missing leg or dispense counts as never received only in the store from
 * before the debit. Another store makes them fail with {@link ReplacedStoreException}, and so does
 * a participant without store IDs once the run of the payment has ended.
 */
final class ParticipantStores {

  private final ParticipantClient participantClient;
  private final TransferPersistenceHelper persistenceHelper;

  ParticipantStores(
      ParticipantClient participantClient, TransferPersistenceHelper persistenceHelper) {
    this.participantClient = participantClient;
    this.persistenceHelper = persistenceHelper;
  }

  String storeId(Institution institution) {
    return participantClient.storeId(
        institution.baseUrl(), () -> persistenceHelper.lastStoreId(institution.id()));
  }

  Optional<LegResponsePayload> queryLeg(
      Institution institution, String transactionId, String direction, String storeId) {
    String url = institution.baseUrl();
    return storeId != null
        ? participantClient.queryLegStatus(url, transactionId, direction, storeId)
        : withoutStoreId(
            institution, participantClient.queryLegStatus(url, transactionId, direction));
  }

  Optional<AtmDispenseResponsePayload> queryDispense(
      Institution atm, String transactionId, String storeId) {
    String url = atm.baseUrl();
    return storeId != null
        ? participantClient.queryAtmDispenseStatus(url, transactionId, storeId)
        : withoutStoreId(atm, participantClient.queryAtmDispenseStatus(url, transactionId));
  }

  /**
   * Fails if it is already known that no answer can show the store from before the debit. Together
   * with {@link #requireStoreOfDebit} these are the rules for a missing leg, for a credit that is
   * sent without a status query. This one asks nobody, so that the trace has every request.
   */
  void requireProvableStore(Institution institution, String storeId) {
    if (storeId == null) {
      requireNoStoreId(
          participantClient.knownStoreId(
              institution.baseUrl(), () -> persistenceHelper.lastStoreId(institution.id())));
    }
  }

  /**
   * Asks the institution for its store ID now, and fails unless it is the one from before the
   * debit. An ID that was heard earlier, or none, can be that of a store that has been replaced
   * since.
   */
  void requireStoreOfDebit(Institution institution, String storeId) {
    participantClient.requireStoreNow(institution.baseUrl(), storeId);
  }

  private <T> Optional<T> withoutStoreId(Institution institution, Optional<T> reply) {
    if (reply.isEmpty()) {
      requireNoStoreId(storeId(institution));
    }
    return reply;
  }

  private void requireNoStoreId(String lastHeard) {
    // Nobody knows whether the store that has an ID now is the one from before the debit.
    if (lastHeard != null) {
      throw new ReplacedStoreException(null, lastHeard);
    }
    // The participant may have been replaced with the API, and has no ID that would show it.
    if (persistenceHelper.inEndedRun()) {
      throw new ReplacedStoreException();
    }
  }

  /** Only a person can tell what a store that is gone had applied. */
  static void flagReplacedStore(Transfer transfer, Exception failure, Instant now) {
    if (failure instanceof ReplacedStoreException) {
      transfer.updateResolutionStatus(transfer.getPendingAction(), true, now);
    }
  }
}
