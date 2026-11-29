package com.deekshith.logipulse.exceptions.rules;

import com.deekshith.logipulse.shipment.state.ShipmentState;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Configurable rule thresholds (approved defaults; tune with real data). STALLED needs a positive
 * duration for every non-terminal state and none for terminal states; LATE grace must be >= 0.
 * Wall-clock UTC: no business-day calendar (known limitation).
 */
public record ExceptionThresholds(Map<ShipmentState, Duration> stalled, Duration lateGrace) {

	public static final Set<ShipmentState> NON_TERMINAL = Arrays.stream(ShipmentState.values())
		.filter(s -> !s.isTerminal())
		.collect(Collectors.toUnmodifiableSet());

	public ExceptionThresholds {
		Objects.requireNonNull(stalled, "stalled");
		Objects.requireNonNull(lateGrace, "lateGrace");
		if (!stalled.keySet().equals(NON_TERMINAL)) {
			throw new IllegalArgumentException("STALLED thresholds must be defined for exactly the non-terminal states "
					+ NON_TERMINAL.stream().map(Enum::name).sorted().toList() + " but were " + stalled.keySet());
		}
		stalled.forEach((state, d) -> {
			if (d == null || d.isNegative() || d.isZero()) {
				throw new IllegalArgumentException("STALLED threshold for " + state + " must be positive");
			}
		});
		if (lateGrace.isNegative()) {
			throw new IllegalArgumentException("LATE grace must not be negative");
		}
		stalled = Collections.unmodifiableMap(new EnumMap<>(stalled));
	}

	/** Approved defaults (see docs/design.md). */
	public static ExceptionThresholds defaults() {
		Map<ShipmentState, Duration> stalled = new EnumMap<>(ShipmentState.class);
		stalled.put(ShipmentState.PENDING, Duration.ofHours(72));
		stalled.put(ShipmentState.LABEL_CREATED, Duration.ofHours(72));
		stalled.put(ShipmentState.IN_TRANSIT, Duration.ofHours(48));
		stalled.put(ShipmentState.OUT_FOR_DELIVERY, Duration.ofHours(12));
		stalled.put(ShipmentState.DELIVERY_FAILED, Duration.ofHours(48));
		stalled.put(ShipmentState.EXCEPTION, Duration.ofHours(24));
		stalled.put(ShipmentState.RETURNING, Duration.ofHours(120));
		return new ExceptionThresholds(stalled, Duration.ofMinutes(60));
	}

	public Duration stalledThreshold(ShipmentState state) {
		Duration d = stalled.get(state);
		if (d == null) {
			throw new IllegalArgumentException("No STALLED threshold for terminal state " + state);
		}
		return d;
	}

}
