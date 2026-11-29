package com.deekshith.logipulse.exceptions.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.deekshith.logipulse.exceptions.rules.Candidate.Disposition;
import com.deekshith.logipulse.shipment.state.AnomalyKind;
import com.deekshith.logipulse.shipment.state.RecordedEvent;
import com.deekshith.logipulse.shipment.state.ShipmentState;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Scenario tests of the pure exception rule engine. No Spring, no database, explicit "now". */
class ExceptionRulesTest {

	static final ExceptionThresholds DEFAULTS = ExceptionThresholds.defaults();

	static final Duration MICRO = Duration.ofNanos(1_000);

	static Instant t(String iso) {
		return Instant.parse(iso);
	}

	/** Deterministic id derived from the event's fields, so tests can predict ANOMALY keys. */
	static IdentifiedEvent ev(String type, String at, String location, String payload) {
		RecordedEvent e = new RecordedEvent(type, t(at), location, payload);
		return new IdentifiedEvent(idOf(e), e);
	}

	static IdentifiedEvent ev(String type, String at) {
		return ev(type, at, null, "{}");
	}

	static IdentifiedEvent eta(String type, String at, String etaIso) {
		return ev(type, at, null, "{\"estimatedDeliveryAt\":\"" + etaIso + "\"}");
	}

	static UUID idOf(RecordedEvent e) {
		return UUID.nameUUIDFromBytes((e.eventType() + "|" + e.occurredAt() + "|" + e.location() + "|" + e.canonicalPayload())
			.getBytes(StandardCharsets.UTF_8));
	}

	static Evaluation eval(Instant now, List<ActiveRecord> active, IdentifiedEvent... events) {
		return ExceptionRules.evaluate(List.of(events), active, now, DEFAULTS);
	}

	static Evaluation eval(Instant now, IdentifiedEvent... events) {
		return eval(now, List.of(), events);
	}

	static Optional<Candidate> of(Evaluation e, ExceptionType type) {
		return e.candidates().stream().filter(c -> c.type() == type).findFirst();
	}

	static ActiveRecord active(ExceptionType type, String key) {
		return new ActiveRecord(UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)), type, key, false);
	}

	static ActiveRecord cleared(ExceptionType type, String key) {
		return new ActiveRecord(UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)), type, key, true);
	}

	// ---------------------------------------------------------------- STALLED

	@Test
	void stalledThresholdBoundaryForEveryNonTerminalState() {
		Map<ShipmentState, String> eventFor = Map.of(ShipmentState.PENDING, "ETA_UPDATED", ShipmentState.LABEL_CREATED,
				"LABEL_CREATED", ShipmentState.IN_TRANSIT, "PICKED_UP", ShipmentState.OUT_FOR_DELIVERY, "OUT_FOR_DELIVERY",
				ShipmentState.DELIVERY_FAILED, "DELIVERY_ATTEMPTED", ShipmentState.EXCEPTION, "EXCEPTION",
				ShipmentState.RETURNING, "RETURN_INITIATED");
		Instant frontier = t("2026-09-01T10:00:00Z");
		for (ShipmentState state : ExceptionThresholds.NON_TERMINAL) {
			IdentifiedEvent e = ev(eventFor.get(state), "2026-09-01T10:00:00Z");
			Instant deadline = frontier.plus(DEFAULTS.stalledThreshold(state));

			Evaluation before = eval(deadline.minus(MICRO), e);
			assertThat(before.projection().state()).isEqualTo(state);
			assertThat(of(before, ExceptionType.STALLED)).as(state + " before").isEmpty();
			assertThat(before.nextDueAt()).as(state + " next").contains(deadline);

			Evaluation at = eval(deadline, e);
			assertThat(of(at, ExceptionType.STALLED)).as(state + " at").hasValueSatisfying(c -> {
				assertThat(c.detectionKey()).isEqualTo("T=2026-09-01T10:00:00.000000Z");
				assertThat(c.disposition()).isEqualTo(Disposition.INSERT);
				assertThat(c.details()).containsEntry("state", state.name())
					.containsEntry("frontier", "2026-09-01T10:00:00.000000Z")
					.containsEntry("threshold", DEFAULTS.stalledThreshold(state).toString())
					.containsEntry("progressPointEventId", e.id().toString())
					.containsEntry("progressPointFingerprint", EventFingerprint.of(e.event()));
			});
			assertThat(at.nextDueAt()).as(state + " overdue contributes nothing").isEmpty();
			assertThat(of(eval(deadline.plus(Duration.ofDays(30)), e), ExceptionType.STALLED)).isPresent();
		}
	}

	@Test
	void futureFrontierNeverStalls() {
		Evaluation e = eval(t("2026-09-01T00:00:00Z"), ev("PICKED_UP", "2026-09-05T00:00:00Z"));
		assertThat(e.candidates()).isEmpty();
		assertThat(e.nextDueAt()).contains(t("2026-09-07T00:00:00Z"));
	}

	@Test
	void terminalShipmentsAreNeverStalledOrLateAndPark() {
		Evaluation e = eval(t("2027-01-01T00:00:00Z"), eta("OUT_FOR_DELIVERY", "2026-09-01T08:00:00Z", "2026-09-01T12:00:00Z"),
				ev("DELIVERED", "2026-09-01T18:00:00Z"));
		assertThat(e.projection().state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(e.candidates()).isEmpty();
		assertThat(e.nextDueAt()).isEmpty();
		for (String terminal : List.of("DELIVERED", "RETURNED")) {
			assertThat(eval(t("2027-01-01T00:00:00Z"), ev(terminal, "2026-09-01T10:00:00Z")).candidates()).isEmpty();
		}
	}

	@Test
	void stalledEpisodeIsTheFrontierInstant() {
		Instant now = t("2026-12-01T00:00:00Z");
		IdentifiedEvent picked = ev("PICKED_UP", "2026-09-01T08:00:00Z");
		IdentifiedEvent frontier = ev("IN_TRANSIT", "2026-09-01T10:00:00Z", "BLR", "{}");
		String key = of(eval(now, picked, frontier), ExceptionType.STALLED).orElseThrow().detectionKey();
		assertThat(key).isEqualTo("T=2026-09-01T10:00:00.000000Z");

		// Equal-timestamp event: not progress, same episode (progress point may change; identity does not).
		IdentifiedEvent sameInstant = ev("ARRIVED_AT_FACILITY", "2026-09-01T10:00:00Z", "HYD", "{}");
		Candidate withTie = of(eval(now, picked, frontier, sameInstant), ExceptionType.STALLED).orElseThrow();
		assertThat(withTie.detectionKey()).isEqualTo(key);

		// Late-arriving older event, even one that changes the derived state: same episode.
		Evaluation relabelled = eval(now, picked, frontier, ev("RETURN_INITIATED", "2026-09-01T09:00:00Z"));
		assertThat(relabelled.projection().state()).isEqualTo(ShipmentState.RETURNING);
		assertThat(of(relabelled, ExceptionType.STALLED).orElseThrow().detectionKey()).isEqualTo(key);

		// Strictly newer events start a new episode: a "stays" scan, an ignored event, an unknown type.
		assertThat(of(eval(now, picked, frontier, ev("DEPARTED_FACILITY", "2026-09-01T11:00:00Z")), ExceptionType.STALLED)
			.orElseThrow().detectionKey()).isEqualTo("T=2026-09-01T11:00:00.000000Z");
		assertThat(of(eval(now, picked, frontier, ev("LABEL_CREATED", "2026-09-01T12:00:00Z")), ExceptionType.STALLED)
			.orElseThrow().detectionKey()).isEqualTo("T=2026-09-01T12:00:00.000000Z");
		assertThat(of(eval(now, picked, frontier, ev("LEGACY_SCAN", "2026-09-01T13:00:00Z")), ExceptionType.STALLED)
			.orElseThrow().detectionKey()).isEqualTo("T=2026-09-01T13:00:00.000000Z");
	}

	@Test
	void progressPointIsTheLastEventInFoldOrderAtTheFrontier() {
		IdentifiedEvent a = ev("ARRIVED_AT_FACILITY", "2026-09-01T10:00:00Z", "BLR", "{}");
		IdentifiedEvent b = ev("ARRIVED_AT_FACILITY", "2026-09-01T10:00:00Z", "HYD", "{}");
		IdentifiedEvent earlier = ev("PICKED_UP", "2026-09-01T09:00:00Z");
		Candidate c = of(eval(t("2026-12-01T00:00:00Z"), b, earlier, a), ExceptionType.STALLED).orElseThrow();
		assertThat(c.details()).containsEntry("progressPointEventId", b.id().toString());
	}

	// ---------------------------------------------------------------- LATE

	@Test
	void lateBoundaryWithGrace() {
		IdentifiedEvent ofd = eta("OUT_FOR_DELIVERY", "2026-09-01T08:00:00Z", "2026-09-01T12:00:00Z");
		Instant lateAt = t("2026-09-01T13:00:00Z"); // ETA + 60 min grace

		Evaluation before = eval(lateAt.minus(MICRO), ofd);
		assertThat(of(before, ExceptionType.LATE)).isEmpty();
		assertThat(before.nextDueAt()).contains(lateAt); // earlier than the 12 h STALLED deadline (20:00)

		Evaluation at = eval(lateAt, ofd);
		assertThat(of(at, ExceptionType.LATE)).hasValueSatisfying(c -> {
			assertThat(c.detectionKey()).isEqualTo("ETA=2026-09-01T12:00:00.000000Z");
			assertThat(c.details()).containsEntry("state", "OUT_FOR_DELIVERY")
				.containsEntry("expectedDeliveryAt", "2026-09-01T12:00:00.000000Z")
				.containsEntry("grace", "PT1H");
		});
		assertThat(at.nextDueAt()).contains(t("2026-09-01T20:00:00Z")); // STALLED deadline still in the future
	}

	@Test
	void lateDoesNotApplyWhenReturningTerminalOrWithoutEta() {
		Instant later = t("2026-12-01T00:00:00Z");
		assertThat(of(eval(later, eta("OUT_FOR_DELIVERY", "2026-09-01T08:00:00Z", "2026-09-01T12:00:00Z"),
				ev("RETURN_INITIATED", "2026-09-01T09:00:00Z")), ExceptionType.LATE)).isEmpty();
		assertThat(of(eval(later, eta("OUT_FOR_DELIVERY", "2026-09-01T08:00:00Z", "2026-09-01T12:00:00Z"),
				ev("DELIVERED", "2026-09-01T18:00:00Z")), ExceptionType.LATE)).isEmpty();
		assertThat(of(eval(later, ev("OUT_FOR_DELIVERY", "2026-09-01T08:00:00Z")), ExceptionType.LATE)).isEmpty();
	}

	@Test
	void newEtaIsANewLateEpisode() {
		Instant later = t("2026-12-01T00:00:00Z");
		String first = of(eval(later, eta("OUT_FOR_DELIVERY", "2026-09-01T08:00:00Z", "2026-09-01T12:00:00Z")), ExceptionType.LATE)
			.orElseThrow().detectionKey();
		String second = of(eval(later, eta("OUT_FOR_DELIVERY", "2026-09-01T08:00:00Z", "2026-09-01T12:00:00Z"),
				eta("ETA_UPDATED", "2026-09-01T09:00:00Z", "2026-09-02T12:00:00Z")), ExceptionType.LATE).orElseThrow().detectionKey();
		assertThat(second).isEqualTo("ETA=2026-09-02T12:00:00.000000Z").isNotEqualTo(first);
	}

	// ---------------------------------------------------------------- ANOMALY

	@Test
	void oneAnomalyCandidatePerAnomalousEvent() {
		IdentifiedEvent picked = ev("PICKED_UP", "2026-09-01T08:00:00Z");
		IdentifiedEvent label = ev("LABEL_CREATED", "2026-09-01T09:00:00Z"); // X in IN_TRANSIT
		IdentifiedEvent legacy = ev("LEGACY_SCAN", "2026-09-01T10:00:00Z");
		Evaluation e = eval(t("2026-09-01T11:00:00Z"), picked, label, legacy);

		List<Candidate> anomalies = e.candidates().stream().filter(c -> c.type() == ExceptionType.ANOMALY).toList();
		assertThat(anomalies).extracting(Candidate::detectionKey)
			.containsExactly("EVENT=" + label.id(), "EVENT=" + legacy.id());
		assertThat(anomalies.get(0).details()).containsEntry("kind", "INVALID_TRANSITION")
			.containsEntry("stateBefore", "IN_TRANSIT")
			.containsEntry("eventId", label.id().toString())
			.containsEntry("eventType", "LABEL_CREATED")
			.containsEntry("occurredAt", "2026-09-01T09:00:00.000000Z")
			.containsEntry("eventFingerprint", EventFingerprint.of(label.event()));
		assertThat(anomalies.get(1).details()).containsEntry("kind", "UNKNOWN_EVENT_TYPE");
	}

	@Test
	void terminalShipmentWithInvalidStoredEtaStillYieldsAnAnomaly() {
		IdentifiedEvent badEta = ev("OUT_FOR_DELIVERY", "2026-09-01T08:00:00Z", null, "{\"estimatedDeliveryAt\":\"2026-09-02\"}");
		Evaluation e = eval(t("2026-12-01T00:00:00Z"), badEta, ev("DELIVERED", "2026-09-01T12:00:00Z"));
		assertThat(e.projection().state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(e.projection().ignoredEventCount()).isZero();
		assertThat(e.candidates()).singleElement().satisfies(c -> {
			assertThat(c.type()).isEqualTo(ExceptionType.ANOMALY);
			assertThat(c.detectionKey()).isEqualTo("EVENT=" + badEta.id());
			assertThat(c.details()).containsEntry("kind", AnomalyKind.INVALID_ESTIMATED_DELIVERY.name());
		});
		assertThat(e.nextDueAt()).isEmpty();
	}

	@Test
	void classificationChangeKeepsTheSameRecordActive() {
		IdentifiedEvent picked = ev("PICKED_UP", "2026-09-01T08:00:00Z");
		IdentifiedEvent label = ev("LABEL_CREATED", "2026-09-01T10:00:00Z");
		Instant now = t("2026-09-01T11:00:00Z");
		Candidate first = of(eval(now, picked, label), ExceptionType.ANOMALY).orElseThrow();
		assertThat(first.details()).containsEntry("kind", "INVALID_TRANSITION");

		// A late, earlier DELIVERED makes the label event AFTER_TERMINAL instead.
		ActiveRecord record = active(ExceptionType.ANOMALY, first.detectionKey());
		Evaluation after = eval(now, List.of(record), picked, label, ev("DELIVERED", "2026-09-01T09:30:00Z"));
		Candidate again = of(after, ExceptionType.ANOMALY).orElseThrow();
		assertThat(again.detectionKey()).isEqualTo(first.detectionKey());
		assertThat(again.details()).containsEntry("kind", "AFTER_TERMINAL");
		assertThat(again.disposition()).isEqualTo(Disposition.ALREADY_ACTIVE); // insert is a no-op: original details kept
		assertThat(after.conditionEnded()).doesNotContain(record.id()); // still anomalous: not cleared
	}

	@Test
	void eventBecomingFullyValidEndsTheCondition() {
		IdentifiedEvent picked = ev("PICKED_UP", "2026-09-01T09:00:00Z");
		IdentifiedEvent ofd = ev("OUT_FOR_DELIVERY", "2026-09-01T10:00:00Z");
		IdentifiedEvent pickedAgain = ev("PICKED_UP", "2026-09-01T11:00:00Z"); // X in OUT_FOR_DELIVERY
		Instant now = t("2026-09-01T12:00:00Z");
		Candidate c = of(eval(now, picked, ofd, pickedAgain), ExceptionType.ANOMALY).orElseThrow();
		assertThat(c.detectionKey()).isEqualTo("EVENT=" + pickedAgain.id());

		// A late EXCEPTION at 10:30: PICKED_UP at 11:00 now resumes from EXCEPTION and is valid.
		ActiveRecord record = active(ExceptionType.ANOMALY, c.detectionKey());
		Evaluation after = eval(now, List.of(record), picked, ofd, pickedAgain, ev("EXCEPTION", "2026-09-01T10:30:00Z"));
		assertThat(of(after, ExceptionType.ANOMALY)).isEmpty();
		assertThat(after.conditionEnded()).containsExactly(record.id());
		// Already marked cleared: never reported again (set once).
		assertThat(eval(now, List.of(cleared(ExceptionType.ANOMALY, c.detectionKey())), picked, ofd, pickedAgain,
				ev("EXCEPTION", "2026-09-01T10:30:00Z")).conditionEnded()).isEmpty();
	}

	// ---------------------------------------------------------------- condition ended

	@Test
	void stalledConditionEndsOnProgressOrTerminalButNotOnRelabelling() {
		Instant now = t("2026-12-01T00:00:00Z");
		IdentifiedEvent picked = ev("PICKED_UP", "2026-09-01T10:00:00Z");
		ActiveRecord r = active(ExceptionType.STALLED, "T=2026-09-01T10:00:00.000000Z");

		assertThat(eval(now, List.of(r), picked).conditionEnded()).isEmpty();
		assertThat(eval(now, List.of(r), picked, ev("IN_TRANSIT", "2026-09-02T10:00:00Z")).conditionEnded()).containsExactly(r.id());
		assertThat(eval(now, List.of(r), picked, ev("DELIVERED", "2026-09-01T09:00:00Z")).conditionEnded())
			.as("terminal via an older event").containsExactly(r.id());
		assertThat(eval(now, List.of(r), picked, ev("RETURN_INITIATED", "2026-09-01T09:00:00Z")).conditionEnded())
			.as("relabelled to RETURNING, frontier unchanged").isEmpty();
	}

	@Test
	void lateConditionEndsOnTerminalReturningOrChangedEta() {
		Instant now = t("2026-12-01T00:00:00Z");
		IdentifiedEvent ofd = eta("OUT_FOR_DELIVERY", "2026-09-01T08:00:00Z", "2026-09-01T12:00:00Z");
		ActiveRecord r = active(ExceptionType.LATE, "ETA=2026-09-01T12:00:00.000000Z");

		assertThat(eval(now, List.of(r), ofd).conditionEnded()).isEmpty();
		assertThat(eval(now, List.of(r), ofd, ev("DELIVERED", "2026-09-02T10:00:00Z")).conditionEnded()).containsExactly(r.id());
		assertThat(eval(now, List.of(r), ofd, ev("RETURN_INITIATED", "2026-09-02T10:00:00Z")).conditionEnded()).containsExactly(r.id());
		assertThat(eval(now, List.of(r), ofd, eta("ETA_UPDATED", "2026-09-01T09:00:00Z", "2026-09-03T12:00:00Z")).conditionEnded())
			.containsExactly(r.id());
		assertThat(eval(now, List.of(r), ofd, ev("EXCEPTION", "2026-09-01T09:00:00Z", null, "{\"estimatedDeliveryAt\":null}"))
			.conditionEnded()).as("ETA cleared").containsExactly(r.id());
	}

	@Test
	void stalledClearingIsHistoricalWhenAnOlderEventMakesTheShipmentNonTerminalAgain() {
		Instant now = t("2026-12-01T00:00:00Z");
		IdentifiedEvent picked = ev("PICKED_UP", "2026-09-01T08:00:00Z");
		IdentifiedEvent delivered = ev("DELIVERED", "2026-09-01T10:00:00Z");
		ActiveRecord r = active(ExceptionType.STALLED, "T=2026-09-01T10:00:00.000000Z");
		assertThat(eval(now, List.of(r), picked, delivered).conditionEnded()).containsExactly(r.id());

		// condition_cleared_at was set; a late older RETURN_INITIATED makes the state RETURNING again.
		ActiveRecord marked = cleared(ExceptionType.STALLED, r.detectionKey());
		Evaluation after = eval(now, List.of(marked), picked, delivered, ev("RETURN_INITIATED", "2026-09-01T09:00:00Z"));
		assertThat(after.projection().state()).isEqualTo(ShipmentState.RETURNING);
		assertThat(after.conditionEnded()).isEmpty(); // never reported again
		Candidate stalled = of(after, ExceptionType.STALLED).orElseThrow();
		assertThat(stalled.detectionKey()).isEqualTo(r.detectionKey()); // same episode: the DB never reopens it
		assertThat(stalled.disposition()).isEqualTo(Disposition.ALREADY_ACTIVE);
	}

	@Test
	void lateClearingIsHistoricalWhenAnOlderEventMakesTheShipmentNonTerminalAgain() {
		Instant now = t("2026-12-01T00:00:00Z");
		IdentifiedEvent ofd = eta("OUT_FOR_DELIVERY", "2026-09-01T08:00:00Z", "2026-09-01T12:00:00Z");
		IdentifiedEvent delivered = ev("DELIVERED", "2026-09-01T18:00:00Z");
		ActiveRecord r = active(ExceptionType.LATE, "ETA=2026-09-01T12:00:00.000000Z");
		assertThat(eval(now, List.of(r), ofd, delivered).conditionEnded()).containsExactly(r.id());

		ActiveRecord marked = cleared(ExceptionType.LATE, r.detectionKey());
		// Older events re-derive the state as non-terminal: RETURN_INITIATED then EXCEPTION make DELIVERED
		// invalid (DELIVERED_DURING_RETURN). State EXCEPTION is in LATE scope and the ETA is unchanged.
		Evaluation after = eval(now, List.of(marked), ofd, delivered, ev("RETURN_INITIATED", "2026-09-01T09:00:00Z"),
				ev("EXCEPTION", "2026-09-01T10:00:00Z"));
		assertThat(after.projection().state()).isEqualTo(ShipmentState.EXCEPTION);
		assertThat(after.projection().expectedDeliveryAt()).isEqualTo(t("2026-09-01T12:00:00Z"));
		assertThat(after.conditionEnded()).as("cleared stays set; never reported again").isEmpty();
		Candidate late = of(after, ExceptionType.LATE).orElseThrow();
		assertThat(late.detectionKey()).as("same ETA identity: the original episode, never reopened").isEqualTo(r.detectionKey());
		assertThat(late.disposition()).isEqualTo(Disposition.ALREADY_ACTIVE);

		// Variant ending in RETURNING: outside LATE scope, no candidate at all, and still nothing reported.
		Evaluation returning = eval(now, List.of(marked), ofd, delivered, ev("RETURN_INITIATED", "2026-09-01T09:00:00Z"));
		assertThat(returning.projection().state()).isEqualTo(ShipmentState.RETURNING);
		assertThat(of(returning, ExceptionType.LATE)).isEmpty();
		assertThat(returning.conditionEnded()).isEmpty();
		// A new LATE episode needs a new ETA identity.
		Evaluation newEta = eval(now, List.of(marked), ofd, eta("ETA_UPDATED", "2026-09-01T09:00:00Z", "2026-09-01T15:00:00Z"));
		assertThat(of(newEta, ExceptionType.LATE).orElseThrow().detectionKey()).isEqualTo("ETA=2026-09-01T15:00:00.000000Z");
	}

	// ---------------------------------------------------------------- dispositions and scheduling

	@Test
	void anotherActiveEpisodeBlocksStalledAndLate() {
		Instant now = t("2026-12-01T00:00:00Z");
		ActiveRecord oldStall = active(ExceptionType.STALLED, "T=2026-08-01T00:00:00.000000Z");
		ActiveRecord oldLate = active(ExceptionType.LATE, "ETA=2026-08-01T00:00:00.000000Z");
		Evaluation e = eval(now, List.of(oldStall, oldLate), eta("OUT_FOR_DELIVERY", "2026-09-01T08:00:00Z", "2026-09-01T12:00:00Z"));
		assertThat(of(e, ExceptionType.STALLED).orElseThrow().disposition()).isEqualTo(Disposition.BLOCKED);
		assertThat(of(e, ExceptionType.LATE).orElseThrow().disposition()).isEqualTo(Disposition.BLOCKED);
		assertThat(e.conditionEnded()).containsExactlyInAnyOrder(oldStall.id(), oldLate.id());
		assertThat(e.nextDueAt()).as("blocked and overdue: park; resolution re-enqueues").isEmpty();
	}

	@Test
	void nextDueAtIsTheEarliestFutureDeadline() {
		IdentifiedEvent ofd = eta("OUT_FOR_DELIVERY", "2026-09-01T08:00:00Z", "2026-09-01T12:00:00Z");
		assertThat(eval(t("2026-09-01T09:00:00Z"), ofd).nextDueAt()).contains(t("2026-09-01T13:00:00Z"));
		assertThat(eval(t("2026-09-01T14:00:00Z"), ofd).nextDueAt()).contains(t("2026-09-01T20:00:00Z"));
		assertThat(eval(t("2026-09-01T21:00:00Z"), ofd).nextDueAt()).isEmpty();
		assertThat(ExceptionRules.evaluate(List.of(), List.of(), t("2026-09-01T00:00:00Z"), DEFAULTS).nextDueAt()).isEmpty();
	}

	@Test
	void watermarkAndDeterminism() {
		List<IdentifiedEvent> events = new ArrayList<>(List.of(ev("PICKED_UP", "2026-09-01T08:00:00Z"),
				ev("LABEL_CREATED", "2026-09-01T09:00:00Z"), eta("OUT_FOR_DELIVERY", "2026-09-01T10:00:00Z", "2026-09-01T12:00:00Z"),
				ev("LEGACY_SCAN", "2026-09-01T10:00:00Z")));
		Instant now = t("2026-12-01T00:00:00Z");
		Evaluation expected = ExceptionRules.evaluate(events, List.of(), now, DEFAULTS);
		assertThat(expected.evaluatedEventCount()).isEqualTo(4);
		assertThat(expected.rulesVersion()).isEqualTo(ExceptionRules.RULES_VERSION);
		for (int i = 0; i < 20; i++) {
			Collections.shuffle(events, new java.util.Random(i));
			assertThat(ExceptionRules.evaluate(events, List.of(), now, DEFAULTS)).isEqualTo(expected);
		}
	}

	@Test
	void conflictingIdsForTheSameNaturalKeyAreRejected() {
		RecordedEvent e = new RecordedEvent("PICKED_UP", t("2026-09-01T08:00:00Z"), null, "{}");
		List<IdentifiedEvent> dup = List.of(new IdentifiedEvent(UUID.randomUUID(), e), new IdentifiedEvent(UUID.randomUUID(), e));
		assertThatThrownBy(() -> ExceptionRules.evaluate(dup, List.of(), t("2026-09-02T00:00:00Z"), DEFAULTS))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("uq_events_natural");
		UUID same = UUID.randomUUID();
		assertThat(ExceptionRules.evaluate(List.of(new IdentifiedEvent(same, e), new IdentifiedEvent(same, e)), List.of(),
				t("2026-09-02T00:00:00Z"), DEFAULTS).evaluatedEventCount()).isEqualTo(1);
	}

}
