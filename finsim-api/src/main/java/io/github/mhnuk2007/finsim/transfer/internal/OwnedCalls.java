package io.github.mhnuk2007.finsim.transfer.internal;

import io.github.mhnuk2007.finsim.core.Transfer;
import java.time.Clock;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Component;

/**
 * Sends the calls that move money or cash at a participant, each only while its request owns the
 * transfer, and keeps the transfer from being taken over until the call has returned.
 *
 * <p>The mark is set before the renewal. A request that saw no mark has read a version that the
 * renewal raises, so either its takeover or this call fails.
 *
 * <p>The marks are those of this process. Another instance on the same database sees only the
 * version and the age of the transfer.
 */
@Component
public class OwnedCalls {

  private final Set<String> underWay = ConcurrentHashMap.newKeySet();
  private final TransferPersistenceHelper persistenceHelper;
  private final Clock clock;

  public OwnedCalls(TransferPersistenceHelper persistenceHelper, Clock clock) {
    this.persistenceHelper = persistenceHelper;
    this.clock = clock;
  }

  public <T> T send(Transfer transfer, Supplier<T> call) {
    String id = transfer.getId();
    if (!underWay.add(id)) {
      throw new ObjectOptimisticLockingFailureException(TransferEntity.class, id);
    }
    try {
      persistenceHelper.renewOwnership(transfer, clock.instant());
      return call.get();
    } finally {
      underWay.remove(id);
    }
  }

  /** Ask it after loading the transfer, and claim or save only the version loaded before. */
  public boolean isUnderWay(String transferId) {
    return underWay.contains(transferId);
  }
}
