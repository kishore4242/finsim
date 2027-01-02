package io.github.mhnuk2007.finsim.simulation;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Settings under {@code finsim.simulation} controlling virtual clock and mutating controls. */
@ConfigurationProperties(prefix = "finsim.simulation")
public record SimulationProperties(
    @DefaultValue("true") boolean controlEnabled,
    Instant baseline,
    @DefaultValue("PT5S") Duration quiesceTimeout,
    List<BaselineBalanceProperty> baselineBalances,
    @DefaultValue("100") int maxSnapshots) {

  public record BaselineBalanceProperty(
      String institutionId, String accountReference, String amount, String currency) {}

  @ConstructorBinding
  public SimulationProperties {
    if (maxSnapshots < 1) {
      throw new IllegalArgumentException(
          "finsim.simulation.max-snapshots must be at least 1, but is " + maxSnapshots);
    }
  }

  public SimulationProperties(boolean controlEnabled, Instant baseline) {
    this(controlEnabled, baseline, Duration.ofSeconds(5), List.of(), 100);
  }

  public Instant effectiveBaseline() {
    return baseline != null ? baseline : Instant.EPOCH;
  }

  public Duration effectiveQuiesceTimeout() {
    return quiesceTimeout != null && !quiesceTimeout.isNegative()
        ? quiesceTimeout
        : Duration.ofSeconds(5);
  }

  public List<BaselineBalanceProperty> effectiveBaselineBalances() {
    return baselineBalances != null ? List.copyOf(baselineBalances) : List.of();
  }
}
