package com.deekshith.logipulse.shipment.state;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** Pure unit and seeded property tests of {@link ShipmentStateMachine#deriveAsOf} (no Spring). */
class ShipmentReplayTest {

	static Instant t(String hhmm) {
		return Instant.parse("2026-05-01T" + hhmm + ":00Z");
	}

	static RecordedEvent ev(EventType type, String hhmm) {
		return new RecordedEvent(type.name(), t(hhmm), null, "{}");
	}

	static RecordedEvent ev(EventType type, Instant at, String location, String payload) {
		return new RecordedEvent(type.name(), at, location, payload);
	}

	static ShipmentProjection asOf(List<RecordedEvent> events, String hhmm) {
		return ShipmentStateMachine.deriveAsOf(events, t(hhmm));
	}

	static final List<RecordedEvent> LIFECYCLE = List.of(ev(EventType.LABEL_CREATED, "08:00"), ev(EventType.PICKED_UP, "09:00"),
			ev(EventType.OUT_FOR_DELIVERY, "12:00"), ev(EventType.DELIVERED, "14:00"), ev(EventType.IN_TRANSIT, "16:00"));

	@Test
	void reconstructsEachPointInTime() {
		assertThat(asOf(LIFECYCLE, "07:59").state()).isEqualTo(ShipmentState.PENDING);
		assertThat(asOf(LIFECYCLE, "08:30").state()).isEqualTo(ShipmentState.LABEL_CREATED);
		assertThat(asOf(LIFECYCLE, "10:00").state()).isEqualTo(ShipmentState.IN_TRANSIT);
		assertThat(asOf(LIFECYCLE, "13:00").state()).isEqualTo(ShipmentState.OUT_FOR_DELIVERY);
		ShipmentProjection delivered = asOf(LIFECYCLE, "15:00");
		assertThat(delivered.state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(delivered.stateSince()).isEqualTo(t("14:00"));
		assertThat(delivered.eventCount()).isEqualTo(4);
		assertThat(delivered.ignoredEventCount()).isZero();
		ShipmentProjection afterAll = asOf(LIFECYCLE, "23:00");
		assertThat(afterAll.state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(afterAll.ignoredEventCount()).as("IN_TRANSIT after delivery").isEqualTo(1);
		assertThat(afterAll).isEqualTo(ShipmentStateMachine.derive(LIFECYCLE));
	}

	@Test
	void boundaryIsInclusiveToTheMicrosecond() {
		Instant at = Instant.parse("2026-05-01T10:00:00.123456Z");
		List<RecordedEvent> events = List.of(ev(EventType.PICKED_UP, t("09:00"), null, "{}"), ev(EventType.DELIVERED, at, null, "{}"));
		assertThat(ShipmentStateMachine.deriveAsOf(events, at).state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(ShipmentStateMachine.deriveAsOf(events, at.minusNanos(1_000)).state()).isEqualTo(ShipmentState.IN_TRANSIT);
	}

	@Test
	void eventsWithEqualOccurredAtAreIncludedTogetherAndFoldInTheAgreedOrder() {
		// Same instant: OUT_FOR_DELIVERY (rank 40) before DELIVERED (rank 70), whatever the input order.
		List<RecordedEvent> events = List.of(ev(EventType.DELIVERED, "12:00"), ev(EventType.PICKED_UP, "09:00"),
				ev(EventType.OUT_FOR_DELIVERY, "12:00"), ev(EventType.ARRIVED_AT_FACILITY, t("12:00"), "HYD", "{}"),
				ev(EventType.ARRIVED_AT_FACILITY, t("12:00"), "BLR", "{}"));
		ShipmentProjection at = asOf(events, "12:00");
		assertThat(at.eventCount()).isEqualTo(5);
		assertThat(at.state()).isEqualTo(ShipmentState.DELIVERED);
		ShipmentProjection before = ShipmentStateMachine.deriveAsOf(events, t("12:00").minusNanos(1_000));
		assertThat(before.eventCount()).isEqualTo(1);
		assertThat(before.state()).isEqualTo(ShipmentState.IN_TRANSIT);
	}

	@Test
	void beforeTheFirstEventTheShipmentIsPendingWithNoEvents() {
		ShipmentProjection p = asOf(LIFECYCLE, "00:00");
		assertThat(p.state()).isEqualTo(ShipmentState.PENDING);
		assertThat(p.eventCount()).isZero();
		assertThat(p.stateSince()).isNull();
		assertThat(p.firstOccurredAt()).isNull();
		assertThat(p.lastOccurredAt()).isNull();
	}

	@Test
	void returnHandlingAndTerminalRulesAreRespected() {
		List<RecordedEvent> events = List.of(ev(EventType.PICKED_UP, "09:00"), ev(EventType.RETURN_INITIATED, "10:00"),
				ev(EventType.EXCEPTION, "11:00"), ev(EventType.DELIVERED, "12:00"), ev(EventType.RETURNED, "15:00"));
		assertThat(asOf(events, "10:30").state()).isEqualTo(ShipmentState.RETURNING);
		assertThat(asOf(events, "11:30").state()).isEqualTo(ShipmentState.EXCEPTION);
		ShipmentProjection deliveredDuringReturn = asOf(events, "13:00");
		assertThat(deliveredDuringReturn.state()).isEqualTo(ShipmentState.EXCEPTION);
		assertThat(deliveredDuringReturn.anomalies()).extracting(ShipmentProjection.Anomaly::kind)
			.containsExactly(AnomalyKind.DELIVERED_DURING_RETURN);
		assertThat(asOf(events, "16:00").state()).isEqualTo(ShipmentState.RETURNED);
	}

	@Test
	void etaSemanticsOverTime() {
		List<RecordedEvent> events = List.of(
				ev(EventType.OUT_FOR_DELIVERY, t("08:00"), null, "{\"estimatedDeliveryAt\":\"2026-05-01T12:00:00Z\"}"),
				ev(EventType.ETA_UPDATED, t("09:00"), null, "{\"estimatedDeliveryAt\":\"2026-05-01T13:00:00Z\"}"),
				ev(EventType.DELIVERED, t("10:00"), null, "{\"estimatedDeliveryAt\":\"2026-05-02T00:00:00Z\"}"),
				ev(EventType.ETA_UPDATED, t("11:00"), null, "{\"estimatedDeliveryAt\":null}"));
		assertThat(asOf(events, "08:30").expectedDeliveryAt()).isEqualTo(t("12:00"));
		assertThat(asOf(events, "09:30").expectedDeliveryAt()).isEqualTo(t("13:00"));
		assertThat(asOf(events, "10:30").expectedDeliveryAt()).as("frozen before the terminal transition").isEqualTo(t("13:00"));
		assertThat(asOf(events, "11:30").expectedDeliveryAt()).as("stays frozen").isEqualTo(t("13:00"));
	}

	@Test
	void asOfIsRequired() {
		assertThatThrownBy(() -> ShipmentStateMachine.deriveAsOf(LIFECYCLE, null)).isInstanceOf(NullPointerException.class);
	}

	// ---------------------------------------------------------------- seeded properties

	static List<RecordedEvent> randomSet(Random r) {
		return ShipmentStateMachinePropertyTest.randomSet(r);
	}

	static Instant randomAsOf(Random r) {
		Instant[] pool = ShipmentStateMachinePropertyTest.TIMES;
		Instant base = pool[r.nextInt(pool.length)];
		return switch (r.nextInt(3)) {
			case 0 -> base; // exactly on an event time (inclusive boundary)
			case 1 -> base.minusNanos(1_000);
			default -> base.plus(Duration.ofMinutes(r.nextInt(120)));
		};
	}

	@Test
	void matchesTheIndependentReferenceFoldOnTheFilteredSet() {
		for (long seed = 0; seed < 1_000; seed++) {
			Random r = new Random(seed);
			List<RecordedEvent> s = randomSet(r);
			Instant asOf = randomAsOf(r);
			List<RecordedEvent> filtered = s.stream().filter(e -> !e.occurredAt().isAfter(asOf)).toList();
			List<RecordedEvent> shuffled = new ArrayList<>(s);
			Collections.shuffle(shuffled, r);
			assertThat(ShipmentStateMachine.deriveAsOf(shuffled, asOf)).as("seed %d", seed)
				.isEqualTo(ShipmentStateMachinePropertyTest.oracle(filtered));
		}
	}

	@Test
	void replayIsMonotoneInTimeAndConvergesToTheCurrentProjection() {
		for (long seed = 0; seed < 1_000; seed++) {
			Random r = new Random(seed);
			List<RecordedEvent> s = randomSet(r);
			Instant a = randomAsOf(r);
			Instant b = a.plus(Duration.ofMinutes(r.nextInt(300)));
			ShipmentProjection at = ShipmentStateMachine.deriveAsOf(s, a);
			ShipmentProjection later = ShipmentStateMachine.deriveAsOf(s, b);

			assertThat(later.eventCount()).as("seed %d", seed).isGreaterThanOrEqualTo(at.eventCount());
			if (at.lastOccurredAt() != null) {
				assertThat(at.lastOccurredAt()).isBeforeOrEqualTo(a);
			}
			if (at.stateSince() != null) {
				assertThat(at.stateSince()).isBeforeOrEqualTo(a);
			}
			// Events after a sort after every included event, so a terminal state reached by a persists (I4).
			if (at.state().isTerminal()) {
				assertThat(later.state()).as("seed %d", seed).isEqualTo(at.state());
				assertThat(later.stateSince()).isEqualTo(at.stateSince());
				assertThat(later.expectedDeliveryAt()).isEqualTo(at.expectedDeliveryAt());
			}
			assertThat(ShipmentStateMachine.deriveAsOf(s, ShipmentStateMachinePropertyTest.AFTER_ALL))
				.isEqualTo(ShipmentStateMachine.derive(s));
		}
	}

}
