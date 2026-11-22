package com.deekshith.logipulse.exceptions.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.deekshith.logipulse.shipment.state.ShipmentState;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ExceptionThresholdsTest {

	@Test
	void approvedDefaults() {
		ExceptionThresholds d = ExceptionThresholds.defaults();
		assertThat(d.stalledThreshold(ShipmentState.PENDING)).isEqualTo(Duration.ofHours(72));
		assertThat(d.stalledThreshold(ShipmentState.LABEL_CREATED)).isEqualTo(Duration.ofHours(72));
		assertThat(d.stalledThreshold(ShipmentState.IN_TRANSIT)).isEqualTo(Duration.ofHours(48));
		assertThat(d.stalledThreshold(ShipmentState.OUT_FOR_DELIVERY)).isEqualTo(Duration.ofHours(12));
		assertThat(d.stalledThreshold(ShipmentState.DELIVERY_FAILED)).isEqualTo(Duration.ofHours(48));
		assertThat(d.stalledThreshold(ShipmentState.EXCEPTION)).isEqualTo(Duration.ofHours(24));
		assertThat(d.stalledThreshold(ShipmentState.RETURNING)).isEqualTo(Duration.ofHours(120));
		assertThat(d.lateGrace()).isEqualTo(Duration.ofMinutes(60));
		assertThatThrownBy(() -> d.stalledThreshold(ShipmentState.DELIVERED)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void thresholdsAreConfigurableAndValidated() {
		Map<ShipmentState, Duration> custom = new EnumMap<>(ExceptionThresholds.defaults().stalled());
		custom.put(ShipmentState.IN_TRANSIT, Duration.ofHours(24));
		ExceptionThresholds t = new ExceptionThresholds(custom, Duration.ZERO);
		assertThat(t.stalledThreshold(ShipmentState.IN_TRANSIT)).isEqualTo(Duration.ofHours(24));
		assertThat(t.lateGrace()).isZero();

		Map<ShipmentState, Duration> missing = new EnumMap<>(custom);
		missing.remove(ShipmentState.RETURNING);
		assertThatThrownBy(() -> new ExceptionThresholds(missing, Duration.ZERO)).hasMessageContaining("non-terminal");

		Map<ShipmentState, Duration> terminal = new EnumMap<>(custom);
		terminal.put(ShipmentState.DELIVERED, Duration.ofHours(1));
		assertThatThrownBy(() -> new ExceptionThresholds(terminal, Duration.ZERO)).hasMessageContaining("non-terminal");

		Map<ShipmentState, Duration> zero = new EnumMap<>(custom);
		zero.put(ShipmentState.EXCEPTION, Duration.ZERO);
		assertThatThrownBy(() -> new ExceptionThresholds(zero, Duration.ZERO)).hasMessageContaining("must be positive");

		assertThatThrownBy(() -> new ExceptionThresholds(custom, Duration.ofMinutes(-1))).hasMessageContaining("grace");
	}

}
