package com.deekshith.logipulse.exceptions.rules;

import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.shipment.state.EventType;
import com.deekshith.logipulse.shipment.state.RecordedEvent;
import com.deekshith.logipulse.shipment.state.ShipmentProjection;
import com.deekshith.logipulse.shipment.state.ShipmentState;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Seeded randomized tests of the rule engine (fixed seeds; failures name the seed). */
class ExceptionRulesPropertyTest {

	static final int SEEDS = 1_000;

	static final Instant BASE = Instant.parse("2026-09-01T00:00:00Z");

	static final String[] LOCATIONS = { null, "BLR", "HYD|X" };

	static final String[] PAYLOADS = { "{}", "{\"n\":1}", "{\"estimatedDeliveryAt\":\"2026-09-02T10:00:00Z\"}",
			"{\"estimatedDeliveryAt\":\"2026-09-04T10:00:00Z\"}", "{\"estimatedDeliveryAt\":null}",
			"{\"estimatedDeliveryAt\":\"2026-09-03\"}" };

	static IdentifiedEvent randomEvent(Random r) {
		String type = r.nextInt(30) == 0 ? "LEGACY_SCAN" : EventType.values()[r.nextInt(EventType.values().length)].name();
		Instant at = BASE.plus(Duration.ofHours(r.nextInt(8) * 6L));
		RecordedEvent e = new RecordedEvent(type, at, LOCATIONS[r.nextInt(LOCATIONS.length)], PAYLOADS[r.nextInt(PAYLOADS.length)]);
		return new IdentifiedEvent(UUID.nameUUIDFromBytes((e.toString()).getBytes(StandardCharsets.UTF_8)), e);
	}

	static List<IdentifiedEvent> randomSet(Random r) {
		List<IdentifiedEvent> events = new ArrayList<>();
		int n = 1 + r.nextInt(10);
		for (int i = 0; i < n; i++) {
			events.add(randomEvent(r));
		}
		return events;
	}

	static Instant randomNow(Random r) {
		return BASE.plus(Duration.ofHours(r.nextInt(24 * 10)));
	}

	@Test
	void evaluationIsInvariantToArrivalOrderAndDuplicates() {
		for (long seed = 0; seed < SEEDS; seed++) {
			Random r = new Random(seed);
			List<IdentifiedEvent> events = randomSet(r);
			Instant now = randomNow(r);
			Evaluation expected = ExceptionRules.evaluate(events, List.of(), now, ExceptionThresholds.defaults());
			List<IdentifiedEvent> shuffled = new ArrayList<>(events);
			shuffled.addAll(events.subList(0, r.nextInt(events.size() + 1))); // exact duplicates (same id)
			Collections.shuffle(shuffled, r);
			assertThat(ExceptionRules.evaluate(shuffled, List.of(), now, ExceptionThresholds.defaults()))
				.as("seed %d", seed).isEqualTo(expected);
		}
	}

	@Test
	void structuralInvariants() {
		int stalled = 0;
		int late = 0;
		int anomaly = 0;
		for (long seed = 0; seed < SEEDS; seed++) {
			final long sd = seed;
			Random r = new Random(seed);
			List<IdentifiedEvent> events = randomSet(r);
			Instant now = randomNow(r);
			Evaluation e = ExceptionRules.evaluate(events, List.of(), now, ExceptionThresholds.defaults());
			ShipmentState state = e.projection().state();

			Set<String> keys = new HashSet<>();
			e.candidates().forEach(c -> assertThat(keys.add(c.type() + c.detectionKey())).as("seed %d unique", sd).isTrue());
			e.nextDueAt().ifPresent(next -> assertThat(next).as("seed %d next is in the future", sd).isAfter(now));
			if (state.isTerminal()) {
				assertThat(e.candidates()).as("seed %d", seed).allMatch(c -> c.type() == ExceptionType.ANOMALY);
				assertThat(e.nextDueAt()).as("seed %d terminal parks", seed).isEmpty();
			}
			if (state == ShipmentState.RETURNING) {
				assertThat(e.candidates()).noneMatch(c -> c.type() == ExceptionType.LATE);
			}
			// One ANOMALY candidate per anomalous event, keyed by a real input event id.
			Set<String> inputIds = new HashSet<>();
			events.forEach(ie -> inputIds.add("EVENT=" + ie.id()));
			long anomalyCandidates = e.candidates().stream().filter(c -> c.type() == ExceptionType.ANOMALY).count();
			assertThat(anomalyCandidates).as("seed %d", seed).isEqualTo(e.projection().anomalies().size());
			e.candidates().stream()
				.filter(c -> c.type() == ExceptionType.ANOMALY)
				.forEach(c -> assertThat(inputIds).as("seed %d", sd).contains(c.detectionKey()));
			assertThat(e.candidates()).as("seed %d no active records given", seed)
				.allMatch(c -> c.disposition() == Candidate.Disposition.INSERT);

			stalled += (int) e.candidates().stream().filter(c -> c.type() == ExceptionType.STALLED).count();
			late += (int) e.candidates().stream().filter(c -> c.type() == ExceptionType.LATE).count();
			anomaly += anomalyCandidates;
		}
		assertThat(stalled).as("STALLED exercised").isGreaterThan(50);
		assertThat(late).as("LATE exercised").isGreaterThan(20);
		assertThat(anomaly).as("ANOMALY exercised").isGreaterThan(100);
	}

	@Test
	void conditionEndedNeverReportsAlreadyClearedRecordsAndIsSorted() {
		for (long seed = 0; seed < SEEDS; seed++) {
			Random r = new Random(seed);
			List<IdentifiedEvent> events = randomSet(r);
			Instant now = randomNow(r);
			List<ActiveRecord> active = new ArrayList<>();
			for (int i = 0; i < 4; i++) {
				ExceptionType type = ExceptionType.values()[r.nextInt(3)];
				String key = switch (type) {
					case STALLED -> DetectionKeys.stalled(BASE.plus(Duration.ofHours(r.nextInt(48))));
					case LATE -> DetectionKeys.late(BASE.plus(Duration.ofHours(r.nextInt(96))));
					case ANOMALY -> DetectionKeys.anomaly(events.get(r.nextInt(events.size())).id());
				};
				active.add(new ActiveRecord(UUID.nameUUIDFromBytes((seed + ":" + i).getBytes(StandardCharsets.UTF_8)), type, key,
						r.nextBoolean()));
			}
			Evaluation e = ExceptionRules.evaluate(events, active, now, ExceptionThresholds.defaults());
			Set<UUID> clearedAlready = new HashSet<>();
			active.stream().filter(ActiveRecord::conditionCleared).forEach(a -> clearedAlready.add(a.id()));
			assertThat(e.conditionEnded()).as("seed %d", seed).noneMatch(clearedAlready::contains);
			assertThat(e.conditionEnded()).as("seed %d only given active records", seed)
				.allMatch(id -> active.stream().anyMatch(a -> a.id().equals(id)));
			assertThat(e.conditionEnded()).as("seed %d", seed).isSorted();
		}
	}

	/** Independent restatement of the scheduling rule (design.md section 10, "Scheduling"). */
	static Optional<Instant> referenceNextDueAt(ShipmentState state, Instant frontier, Instant eta, Instant asOf,
			ExceptionThresholds t) {
		List<Instant> deadlines = new ArrayList<>();
		if (frontier != null && !state.isTerminal()) {
			deadlines.add(frontier.plus(t.stalled().get(state)));
		}
		if (eta != null && !state.isTerminal() && state != ShipmentState.RETURNING) {
			deadlines.add(eta.plus(t.lateGrace()));
		}
		return deadlines.stream().filter(d -> d.isAfter(asOf)).min(Comparator.naturalOrder());
	}

	static ExceptionThresholds randomThresholds(Random r) {
		Map<ShipmentState, Duration> stalled = new EnumMap<>(ExceptionThresholds.defaults().stalled());
		stalled.replaceAll((state, d) -> Duration.ofHours(1 + r.nextInt(120)));
		return new ExceptionThresholds(stalled, Duration.ofMinutes(r.nextInt(181)));
	}

	/**
	 * Step 11: the reconciliation sweep recomputes a row's schedule with {@link ExceptionRules#nextDueAt} from the
	 * persisted projection. It must equal what evaluate() scheduled, for any thresholds, and match an independent
	 * statement of the rule.
	 */
	@Test
	void nextDueAtMatchesEvaluationAndAnIndependentReference() {
		int scheduled = 0;
		for (long seed = 0; seed < SEEDS; seed++) {
			Random r = new Random(seed);
			List<IdentifiedEvent> events = randomSet(r);
			Instant now = randomNow(r);
			ExceptionThresholds t = randomThresholds(r);
			Evaluation e = ExceptionRules.evaluate(events, List.of(), now, t);
			ShipmentProjection p = e.projection();
			Optional<Instant> recomputed = ExceptionRules.nextDueAt(p.state(), p.lastOccurredAt(), p.expectedDeliveryAt(), now, t);
			assertThat(recomputed).as("seed %d: sweep recomputation", seed).isEqualTo(e.nextDueAt());
			assertThat(recomputed).as("seed %d: reference", seed)
				.isEqualTo(referenceNextDueAt(p.state(), p.lastOccurredAt(), p.expectedDeliveryAt(), now, t));
			scheduled += recomputed.isPresent() ? 1 : 0;
		}
		assertThat(scheduled).as("the generator exercises scheduled rows").isGreaterThan(SEEDS / 10);
	}

}
