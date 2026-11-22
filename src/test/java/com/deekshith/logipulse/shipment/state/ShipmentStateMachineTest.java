package com.deekshith.logipulse.shipment.state;

import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.shipment.state.ShipmentProjection.Anomaly;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Plain unit tests of derivation scenarios (no Spring). */
class ShipmentStateMachineTest {

	static Instant t(String hhmm) {
		return Instant.parse("2026-05-01T" + hhmm + ":00Z");
	}

	static RecordedEvent ev(EventType type, String hhmm) {
		return new RecordedEvent(type.name(), t(hhmm), null, "{}");
	}

	static RecordedEvent ev(EventType type, String hhmm, String location, String payload) {
		return new RecordedEvent(type.name(), t(hhmm), location, payload);
	}

	static RecordedEvent eta(EventType type, String hhmm, String etaIso) {
		return new RecordedEvent(type.name(), t(hhmm), null, "{\"estimatedDeliveryAt\":\"" + etaIso + "\"}");
	}

	static ShipmentProjection derive(RecordedEvent... events) {
		return ShipmentStateMachine.derive(List.of(events));
	}

	static List<AnomalyKind> kinds(ShipmentProjection p) {
		return p.anomalies().stream().map(Anomaly::kind).toList();
	}

	@Test
	void emptySetIsPending() {
		ShipmentProjection p = ShipmentStateMachine.derive(List.of());
		assertThat(p.state()).isEqualTo(ShipmentState.PENDING);
		assertThat(p.stateSince()).isNull();
		assertThat(p.eventCount()).isZero();
		assertThat(p.firstOccurredAt()).isNull();
	}

	@Test
	void happyPathToDelivered() {
		ShipmentProjection p = derive(ev(EventType.LABEL_CREATED, "08:00"), ev(EventType.PICKED_UP, "09:00"),
				ev(EventType.ARRIVED_AT_FACILITY, "10:00"), ev(EventType.DEPARTED_FACILITY, "11:00"),
				ev(EventType.OUT_FOR_DELIVERY, "12:00"), ev(EventType.DELIVERED, "13:00"));

		assertThat(p.state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(p.stateSince()).isEqualTo(t("13:00"));
		assertThat(p.eventCount()).isEqualTo(6);
		assertThat(p.ignoredEventCount()).isZero();
		assertThat(p.anomalies()).isEmpty();
	}

	@Test
	void outOfOrderArrivalGivesTheSameResult() {
		List<RecordedEvent> inOrder = List.of(ev(EventType.PICKED_UP, "09:00"), ev(EventType.OUT_FOR_DELIVERY, "12:00"),
				ev(EventType.DELIVERED, "13:00"));
		List<RecordedEvent> reversed = new ArrayList<>(inOrder);
		Collections.reverse(reversed);
		assertThat(ShipmentStateMachine.derive(reversed)).isEqualTo(ShipmentStateMachine.derive(inOrder));
	}

	@Test
	void lateArrivingEarlierEventDoesNotRegressDelivered() {
		// DELIVERED was received first; an earlier OUT_FOR_DELIVERY scan arrives later. Fold order puts it first.
		ShipmentProjection p = derive(ev(EventType.DELIVERED, "14:00"), ev(EventType.OUT_FOR_DELIVERY, "09:00"));
		assertThat(p.state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(p.stateSince()).isEqualTo(t("14:00"));
		assertThat(p.anomalies()).isEmpty();
	}

	@Test
	void eventOccurringAfterDeliveryIsIgnored() {
		ShipmentProjection p = derive(ev(EventType.DELIVERED, "14:00"), ev(EventType.IN_TRANSIT, "16:00"),
				ev(EventType.RETURNED, "18:00"));
		assertThat(p.state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(p.stateSince()).isEqualTo(t("14:00"));
		assertThat(kinds(p)).containsExactly(AnomalyKind.AFTER_TERMINAL, AnomalyKind.AFTER_TERMINAL);
		assertThat(p.ignoredEventCount()).isEqualTo(2);
		assertThat(p.lastOccurredAt()).isEqualTo(t("18:00")); // log covers ignored events too
	}

	@Test
	void repeatedSameTerminalEventStaysWithoutAnomalyAndKeepsStateSince() {
		ShipmentProjection p = derive(ev(EventType.DELIVERED, "14:00", null, "{\"sig\":\"a\"}"),
				ev(EventType.DELIVERED, "15:00", null, "{\"sig\":\"b\"}"));
		assertThat(p.state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(p.stateSince()).isEqualTo(t("14:00"));
		assertThat(p.anomalies()).isEmpty();
		assertThat(p.eventCount()).isEqualTo(2);
	}

	@Test
	void returnInitiatedBeforeDeliveredMakesDeliveryInvalid() {
		ShipmentProjection p = derive(ev(EventType.PICKED_UP, "09:00"), ev(EventType.RETURN_INITIATED, "10:00"),
				ev(EventType.DELIVERED, "12:00"));
		assertThat(p.state()).isEqualTo(ShipmentState.RETURNING);
		assertThat(p.returnInitiated()).isTrue();
		assertThat(kinds(p)).containsExactly(AnomalyKind.DELIVERED_DURING_RETURN);
	}

	@Test
	void sameInstantDeliveredWinsOverReturnInitiated() {
		ShipmentProjection p = derive(ev(EventType.RETURN_INITIATED, "12:00"), ev(EventType.DELIVERED, "12:00"));
		assertThat(p.state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(p.returnInitiated()).isFalse(); // RETURN_INITIATED was rejected, not applied
		assertThat(kinds(p)).containsExactly(AnomalyKind.AFTER_TERMINAL);
	}

	@Test
	void sameInstantTiesFollowRank() {
		assertThat(derive(ev(EventType.DELIVERED, "12:00"), ev(EventType.OUT_FOR_DELIVERY, "12:00")).state())
			.isEqualTo(ShipmentState.DELIVERED);
		assertThat(derive(ev(EventType.EXCEPTION, "12:00"), ev(EventType.ARRIVED_AT_FACILITY, "12:00")).state())
			.isEqualTo(ShipmentState.EXCEPTION);
		assertThat(derive(ev(EventType.DELIVERED, "12:00"), ev(EventType.EXCEPTION, "12:00")).state())
			.isEqualTo(ShipmentState.DELIVERED);
		ShipmentProjection p = derive(ev(EventType.RETURNED, "12:00"), ev(EventType.DELIVERED, "12:00"));
		assertThat(p.state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(kinds(p)).containsExactly(AnomalyKind.AFTER_TERMINAL);
	}

	@Test
	void exceptionResumesToInTransitOrReturning() {
		assertThat(derive(ev(EventType.PICKED_UP, "09:00"), ev(EventType.EXCEPTION, "10:00"), ev(EventType.IN_TRANSIT, "11:00")).state())
			.isEqualTo(ShipmentState.IN_TRANSIT);
		ShipmentProjection returning = derive(ev(EventType.RETURN_INITIATED, "09:00"), ev(EventType.EXCEPTION, "10:00"),
				ev(EventType.DEPARTED_FACILITY, "11:00"));
		assertThat(returning.state()).isEqualTo(ShipmentState.RETURNING);
		assertThat(returning.stateSince()).isEqualTo(t("11:00"));
		ShipmentProjection deliveredInException = derive(ev(EventType.RETURN_INITIATED, "09:00"), ev(EventType.EXCEPTION, "10:00"),
				ev(EventType.DELIVERED, "11:00"));
		assertThat(deliveredInException.state()).isEqualTo(ShipmentState.EXCEPTION);
		assertThat(kinds(deliveredInException)).containsExactly(AnomalyKind.DELIVERED_DURING_RETURN);
		assertThat(derive(ev(EventType.RETURN_INITIATED, "09:00"), ev(EventType.EXCEPTION, "10:00"), ev(EventType.RETURNED, "11:00")).state())
			.isEqualTo(ShipmentState.RETURNED);
	}

	@Test
	void stateSinceMovesOnlyOnStateChange() {
		ShipmentProjection p = derive(ev(EventType.PICKED_UP, "09:00"), ev(EventType.ARRIVED_AT_FACILITY, "10:00"),
				ev(EventType.DEPARTED_FACILITY, "11:00"), ev(EventType.ETA_UPDATED, "12:00"), ev(EventType.LABEL_CREATED, "13:00"));
		assertThat(p.state()).isEqualTo(ShipmentState.IN_TRANSIT);
		assertThat(p.stateSince()).isEqualTo(t("09:00")); // stays (10:00, 11:00, 12:00) and X (13:00) do not move it
		assertThat(kinds(p)).containsExactly(AnomalyKind.INVALID_TRANSITION);

		ShipmentProjection back = derive(ev(EventType.OUT_FOR_DELIVERY, "09:00"), ev(EventType.ARRIVED_AT_FACILITY, "10:00"));
		assertThat(back.state()).isEqualTo(ShipmentState.IN_TRANSIT);
		assertThat(back.stateSince()).isEqualTo(t("10:00"));

		ShipmentProjection onlyEta = derive(ev(EventType.ETA_UPDATED, "09:00"));
		assertThat(onlyEta.state()).isEqualTo(ShipmentState.PENDING);
		assertThat(onlyEta.stateSince()).isNull();
	}

	@Test
	void firstAndLastCoverIgnoredAndUnknownEvents() {
		ShipmentProjection p = derive(new RecordedEvent("LEGACY_SCAN", t("06:00"), null, "{}"), ev(EventType.PICKED_UP, "09:00"),
				ev(EventType.DELIVERED, "12:00"), ev(EventType.LABEL_CREATED, "20:00"));
		assertThat(p.firstOccurredAt()).isEqualTo(t("06:00"));
		assertThat(p.lastOccurredAt()).isEqualTo(t("20:00"));
		assertThat(p.eventCount()).isEqualTo(4);
		assertThat(p.ignoredEventCount()).isEqualTo(2);
		assertThat(kinds(p)).containsExactly(AnomalyKind.UNKNOWN_EVENT_TYPE, AnomalyKind.AFTER_TERMINAL);
		assertThat(p.state()).isEqualTo(ShipmentState.DELIVERED);
	}

	@Test
	void distinctUnknownTypesWithOtherwiseEqualKeysAreBothKept() {
		ShipmentProjection p = derive(new RecordedEvent("LEGACY_B", t("06:00"), "X", "{}"),
				new RecordedEvent("LEGACY_A", t("06:00"), "X", "{}"));
		assertThat(p.eventCount()).isEqualTo(2);
		assertThat(p.anomalies()).extracting(Anomaly::eventType).containsExactly("LEGACY_A", "LEGACY_B");
	}

	@Test
	void identicalEventsCountOnceButDifferentPayloadsAreDistinct() {
		RecordedEvent a = ev(EventType.ARRIVED_AT_FACILITY, "10:00", "BLR", "{\"scanner\":\"A\"}");
		RecordedEvent aCopy = ev(EventType.ARRIVED_AT_FACILITY, "10:00", "BLR", "{\"scanner\":\"A\"}");
		RecordedEvent b = ev(EventType.ARRIVED_AT_FACILITY, "10:00", "BLR", "{\"scanner\":\"B\"}");
		assertThat(derive(a, aCopy).eventCount()).isEqualTo(1);
		assertThat(derive(a, aCopy, b).eventCount()).isEqualTo(2);
		assertThat(derive(a, b)).isEqualTo(derive(b, a, aCopy));
	}

	@Test
	void tiedTimestampsWithDifferentLocationsAreDeterministic() {
		RecordedEvent hyd = new RecordedEvent("ARRIVED_AT_FACILITY", t("10:00"), "HYD", "{\"estimatedDeliveryAt\":\"2026-05-09T10:00:00Z\"}");
		RecordedEvent blr = new RecordedEvent("ARRIVED_AT_FACILITY", t("10:00"), "BLR", "{\"estimatedDeliveryAt\":\"2026-05-08T10:00:00Z\"}");
		RecordedEvent none = new RecordedEvent("ARRIVED_AT_FACILITY", t("10:00"), null, "{\"estimatedDeliveryAt\":\"2026-05-07T10:00:00Z\"}");
		// Order: null location first, then BLR, then HYD (String.compareTo) -> HYD's estimate is applied last.
		assertThat(derive(hyd, blr, none).expectedDeliveryAt()).isEqualTo(Instant.parse("2026-05-09T10:00:00Z"));
		assertThat(derive(none, hyd, blr)).isEqualTo(derive(hyd, blr, none));
	}

	// ---------------------------------------------------------------- ETA rules

	@Test
	void etaFollowsTheLastEligibleEventAndNullClearsIt() {
		ShipmentProjection p = derive(eta(EventType.LABEL_CREATED, "08:00", "2026-05-10T18:00:00Z"),
				eta(EventType.ETA_UPDATED, "09:00", "2026-05-12T18:00:00+05:30"),
				ev(EventType.EXCEPTION, "10:00", null, "{\"estimatedDeliveryAt\":null,\"reason\":\"customs\"}"),
				ev(EventType.IN_TRANSIT, "11:00"));
		assertThat(p.expectedDeliveryAt()).isNull();

		ShipmentProjection q = derive(eta(EventType.LABEL_CREATED, "08:00", "2026-05-10T18:00:00Z"),
				eta(EventType.ETA_UPDATED, "09:00", "2026-05-12T18:00:00+05:30"), ev(EventType.IN_TRANSIT, "11:00"));
		assertThat(q.expectedDeliveryAt()).isEqualTo(Instant.parse("2026-05-12T12:30:00Z"));
	}

	@Test
	void etaIsFrozenImmediatelyBeforeTheFirstTerminalTransition() {
		ShipmentProjection p = derive(eta(EventType.OUT_FOR_DELIVERY, "09:00", "2026-05-14T12:00:00Z"),
				eta(EventType.DELIVERED, "10:00", "2026-05-20T00:00:00Z"), // entering terminal: not eligible
				eta(EventType.DELIVERED, "11:00", "2026-05-21T00:00:00Z"), // same-terminal stays: not eligible
				eta(EventType.ETA_UPDATED, "12:00", "2026-05-22T00:00:00Z")); // X after terminal
		assertThat(p.state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(p.expectedDeliveryAt()).isEqualTo(Instant.parse("2026-05-14T12:00:00Z"));
		assertThat(kinds(p)).containsExactly(AnomalyKind.AFTER_TERMINAL);
	}

	@Test
	void terminalEventCarryingNullDoesNotClearTheFrozenEta() {
		ShipmentProjection p = derive(eta(EventType.OUT_FOR_DELIVERY, "09:00", "2026-05-14T12:00:00Z"),
				ev(EventType.RETURNED, "10:00", null, "{\"estimatedDeliveryAt\":null}"));
		assertThat(p.expectedDeliveryAt()).isEqualTo(Instant.parse("2026-05-14T12:00:00Z"));
	}

	@Test
	void rejectedEventsNeverChangeTheEta() {
		ShipmentProjection p = derive(eta(EventType.PICKED_UP, "09:00", "2026-05-14T12:00:00Z"),
				eta(EventType.LABEL_CREATED, "10:00", "2026-05-30T00:00:00Z"), // X in IN_TRANSIT
				new RecordedEvent("LEGACY_SCAN", t("11:00"), null, "{\"estimatedDeliveryAt\":\"2026-05-31T00:00:00Z\"}"));
		assertThat(p.expectedDeliveryAt()).isEqualTo(Instant.parse("2026-05-14T12:00:00Z"));
	}

	@Test
	void staysEventsInNonTerminalStatesUpdateTheEta() {
		ShipmentProjection returning = derive(ev(EventType.RETURN_INITIATED, "09:00"),
				eta(EventType.ETA_UPDATED, "10:00", "2026-05-09T00:00:00Z"));
		assertThat(returning.state()).isEqualTo(ShipmentState.RETURNING);
		assertThat(returning.expectedDeliveryAt()).isEqualTo(Instant.parse("2026-05-09T00:00:00Z"));
	}

	@Test
	void absentEtaLeavesItUnchanged() {
		ShipmentProjection p = derive(eta(EventType.PICKED_UP, "09:00", "2026-05-14T12:00:00Z"),
				ev(EventType.ARRIVED_AT_FACILITY, "10:00", null, "{\"hub\":\"X\"}"));
		assertThat(p.expectedDeliveryAt()).isEqualTo(Instant.parse("2026-05-14T12:00:00Z"));
	}

	@Test
	void invalidStoredEtaIsReportedButTheEventStillApplies() {
		ShipmentProjection p = derive(eta(EventType.PICKED_UP, "09:00", "2026-05-14T12:00:00Z"),
				ev(EventType.OUT_FOR_DELIVERY, "10:00", null, "{\"estimatedDeliveryAt\":\"2026-05-15\"}"),
				ev(EventType.DELIVERY_ATTEMPTED, "11:00", null, "{\"estimatedDeliveryAt\":42}"));
		assertThat(p.state()).isEqualTo(ShipmentState.DELIVERY_FAILED);
		assertThat(p.expectedDeliveryAt()).isEqualTo(Instant.parse("2026-05-14T12:00:00Z"));
		assertThat(kinds(p)).containsExactly(AnomalyKind.INVALID_ESTIMATED_DELIVERY, AnomalyKind.INVALID_ESTIMATED_DELIVERY);
		assertThat(p.ignoredEventCount()).isZero(); // R4: not counted as ignored events
	}

	@Test
	void estimatedDeliveryParsingRules() {
		assertThat(EstimatedDelivery.read("{}").kind()).isEqualTo(EstimatedDelivery.Kind.ABSENT);
		assertThat(EstimatedDelivery.read("{\"estimatedDeliveryAt\":null}").kind()).isEqualTo(EstimatedDelivery.Kind.CLEAR);
		assertThat(EstimatedDelivery.read("{\"estimatedDeliveryAt\":\"2026-05-10T10:00:00.123456+02:00\"}").value())
			.isEqualTo(Instant.parse("2026-05-10T08:00:00.123456Z"));
		for (String bad : List.of("\"2026-05-10\"", "\"2026-05-10T10:00:00\"", "\"2026-05-10T10:00:00.1234567Z\"",
				"\"1969-12-31T23:59:59Z\"", "1715335200", "true", "{}", "[]", "\"\"")) {
			assertThat(EstimatedDelivery.read("{\"estimatedDeliveryAt\":" + bad + "}").kind()).as(bad)
				.isEqualTo(EstimatedDelivery.Kind.INVALID);
		}
		assertThat(EstimatedDelivery.read("{\"nested\":{\"estimatedDeliveryAt\":\"2026-05-10T10:00:00Z\"}}").kind())
			.as("only the top-level field counts").isEqualTo(EstimatedDelivery.Kind.ABSENT);
	}

	@Test
	void cancelledIsNeverDerived() {
		for (EventType type : EventType.values()) {
			assertThat(derive(ev(type, "09:00")).state()).isNotEqualTo(ShipmentState.CANCELLED);
		}
	}

}
