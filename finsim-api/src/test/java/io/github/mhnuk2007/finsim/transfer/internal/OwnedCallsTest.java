package io.github.mhnuk2007.finsim.transfer.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.mhnuk2007.finsim.core.Transfer;
import java.time.Clock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

/** Issue #585: one call at a time for a transfer, and only by the request that owns it. */
class OwnedCallsTest {

  private final TransferPersistenceHelper helper = mock(TransferPersistenceHelper.class);
  private final OwnedCalls calls = new OwnedCalls(helper, Clock.systemUTC());
  private final Transfer transfer = mock(Transfer.class);

  OwnedCallsTest() {
    when(transfer.getId()).thenReturn("tx-1");
  }

  @Test
  @DisplayName("A transfer is under way from before its renewal until its call has returned")
  void underWayUntilTheCallReturns() {
    String answer =
        calls.send(
            transfer,
            () -> {
              assertThat(calls.isUnderWay("tx-1")).isTrue();
              assertThat(calls.isUnderWay("tx-2")).isFalse();
              // A second request is refused, and doesn't end the mark of the first.
              assertThatThrownBy(() -> calls.send(transfer, () -> "second"))
                  .isInstanceOf(ObjectOptimisticLockingFailureException.class);
              assertThat(calls.isUnderWay("tx-1")).isTrue();
              return "first";
            });

    assertThat(answer).isEqualTo("first");
    assertThat(calls.isUnderWay("tx-1")).isFalse();
    verify(helper, times(1)).renewOwnership(eq(transfer), any());
  }

  @Test
  @DisplayName("A call that fails, or is never sent, leaves no mark")
  void failureLeavesNoMark() {
    assertThatThrownBy(
            () ->
                calls.send(
                    transfer,
                    () -> {
                      throw new IllegalStateException("bank");
                    }))
        .hasMessage("bank");
    assertThat(calls.isUnderWay("tx-1")).isFalse();

    doThrow(new ObjectOptimisticLockingFailureException(TransferEntity.class, "tx-1"))
        .when(helper)
        .renewOwnership(any(), any());
    assertThatThrownBy(
            () ->
                calls.send(
                    transfer,
                    () -> {
                      throw new AssertionError("sent");
                    }))
        .isInstanceOf(ObjectOptimisticLockingFailureException.class);
    assertThat(calls.isUnderWay("tx-1")).isFalse();
  }
}
