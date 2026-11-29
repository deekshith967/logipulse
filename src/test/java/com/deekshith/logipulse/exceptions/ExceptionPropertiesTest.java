package com.deekshith.logipulse.exceptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.deekshith.logipulse.exceptions.rules.ExceptionThresholds;
import com.deekshith.logipulse.shipment.state.ShipmentState;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** Real Spring Boot property binding of logipulse.exceptions.* (no application context). */
class ExceptionPropertiesTest {

	static ExceptionProperties bind(Map<String, String> values) {
		return new Binder(new MapConfigurationPropertySource(values)).bind("logipulse.exceptions", ExceptionProperties.class)
			.orElseGet(ExceptionProperties::new);
	}

	@Test
	void defaultsWhenNothingIsConfigured() {
		ExceptionProperties p = bind(Map.of());
		assertThat(p.thresholds()).isEqualTo(ExceptionThresholds.defaults());
		assertThat(p.getWorker().isEnabled()).isTrue();
		assertThat(p.getWorker().getFixedDelay()).isEqualTo(Duration.ofSeconds(10));
		assertThat(p.getWorker().getMaxRunDuration()).isEqualTo(Duration.ofSeconds(50));
		assertThat(p.getWorker().getBatchSize()).isEqualTo(100);
		assertThat(p.getReconciliation().getCron()).isEqualTo("0 0 3 * * *");
		assertThat(p.getReconciliation().isOnStartup()).isTrue();
		assertThat(p.getReconciliation().getBatchSize()).isEqualTo(1000);
	}

	@Test
	void overridesMergeOnTopOfTheApprovedDefaults() {
		ExceptionProperties p = bind(Map.of("logipulse.exceptions.stalled.in-transit", "36h", "logipulse.exceptions.stalled.EXCEPTION",
				"6h", "logipulse.exceptions.late-grace", "30m", "logipulse.exceptions.worker.batch-size", "10"));
		ExceptionThresholds t = p.thresholds();
		assertThat(t.stalledThreshold(ShipmentState.IN_TRANSIT)).isEqualTo(Duration.ofHours(36));
		assertThat(t.stalledThreshold(ShipmentState.EXCEPTION)).isEqualTo(Duration.ofHours(6));
		assertThat(t.stalledThreshold(ShipmentState.RETURNING)).as("untouched default").isEqualTo(Duration.ofHours(120));
		assertThat(t.lateGrace()).isEqualTo(Duration.ofMinutes(30));
		assertThat(p.getWorker().getBatchSize()).isEqualTo(10);
	}

	@Test
	void invalidThresholdsFailFast() {
		assertThatThrownBy(() -> bind(Map.of("logipulse.exceptions.stalled.in-transit", "0s")).thresholds())
			.hasMessageContaining("must be positive");
		assertThatThrownBy(() -> bind(Map.of("logipulse.exceptions.stalled.delivered", "1h")).thresholds())
			.hasMessageContaining("non-terminal");
		assertThatThrownBy(() -> bind(Map.of("logipulse.exceptions.late-grace", "-1m")).thresholds()).hasMessageContaining("grace");
	}

	@Test
	void maxAttemptsDefaultsToFiveAndMustBePositive() {
		assertThat(bind(Map.of()).getWorker().getMaxAttempts()).isEqualTo(5);
		assertThat(bind(Map.of("logipulse.exceptions.worker.max-attempts", "8")).getWorker().getMaxAttempts()).isEqualTo(8);
		assertThatThrownBy(() -> bind(Map.of("logipulse.exceptions.worker.max-attempts", "0"))).rootCause()
			.hasMessageContaining("worker.max-attempts must be >= 1");
	}

	@Test
	void maxRunDurationBindsAndMustBePositive() {
		assertThat(bind(Map.of("logipulse.exceptions.worker.max-run-duration", "20s")).getWorker().getMaxRunDuration())
			.isEqualTo(Duration.ofSeconds(20));
		assertThatThrownBy(() -> bind(Map.of("logipulse.exceptions.worker.max-run-duration", "0s"))).rootCause()
			.hasMessageContaining("worker.max-run-duration must be positive");
	}

	@Test
	void backoffIsExponentialAndCapped() {
		assertThat(ExceptionWorker.backoff(1)).isEqualTo(Duration.ofMinutes(2));
		assertThat(ExceptionWorker.backoff(2)).isEqualTo(Duration.ofMinutes(4));
		assertThat(ExceptionWorker.backoff(5)).isEqualTo(Duration.ofMinutes(32));
		assertThat(ExceptionWorker.backoff(6)).isEqualTo(Duration.ofMinutes(60));
		assertThat(ExceptionWorker.backoff(40)).isEqualTo(Duration.ofMinutes(60));
		assertThat(ExceptionWorker.describe(new IllegalStateException("x".repeat(600)))).hasSize(500);
	}

}
