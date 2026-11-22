package com.deekshith.logipulse.shipment.state;

import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.shipment.state.ShipmentProjection.Anomaly;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Seeded randomized ("property-style") tests; no property-testing dependency (jqwik deferred).
 * Every seed is fixed, so any failure is reproducible from the seed in the message.
 * <p>
 * Small pools of timestamps and locations force ties; payloads include valid, null and invalid
 * estimatedDeliveryAt values; a few events have an unknown legacy type.
 */
class ShipmentStateMachinePropertyTest {

	static final int SEEDS = 1_000;

	static final Instant[] TIMES = { Instant.parse("2026-05-01T09:00:00Z"), Instant.parse("2026-05-01T10:00:00Z"),
			Instant.parse("2026-05-01T11:00:00Z"), Instant.parse("2026-05-01T12:00:00Z"), Instant.parse("2026-05-01T13:00:00Z") };

	static final Instant AFTER_ALL = Instant.parse("2026-05-02T00:00:00Z");

	static final String[] LOCATIONS = { null, "BLR", "HYD" };

	static final String[] PAYLOADS = { "{}", "{\"n\":1}", "{\"n\":2}",
			"{\"estimatedDeliveryAt\":\"2026-05-05T10:00:00Z\"}", "{\"estimatedDeliveryAt\":\"2026-05-06T10:00:00Z\"}",
			"{\"estimatedDeliveryAt\":\"2026-05-07T10:00:00Z\",\"n\":3}", "{\"estimatedDeliveryAt\":null}",
			"{\"estimatedDeliveryAt\":\"2026-05-08\"}" /* invalid legacy value */ };

	// ------------------------------------------------------------------ generator

	static RecordedEvent randomEvent(Random r, Instant time) {
		String type = r.nextInt(40) == 0 ? "LEGACY_SCAN" : EventType.values()[r.nextInt(EventType.values().length)].name();
		return new RecordedEvent(type, time, LOCATIONS[r.nextInt(LOCATIONS.length)], PAYLOADS[r.nextInt(PAYLOADS.length)]);
	}

	static List<RecordedEvent> randomSet(Random r) {
		int size = r.nextInt(13);
		List<RecordedEvent> events = new ArrayList<>();
		for (int i = 0; i < size; i++) {
			events.add(randomEvent(r, TIMES[r.nextInt(TIMES.length)]));
		}
		return events;
	}

	// ------------------------------------------------------------------ independent reference fold

	static final Comparator<RecordedEvent> ORACLE_ORDER = Comparator.comparing(RecordedEvent::occurredAt)
		.thenComparingInt(e -> pinned(e)[0])
		.thenComparingInt(e -> pinned(e)[1])
		.thenComparing(RecordedEvent::location, Comparator.nullsFirst(Comparator.naturalOrder()))
		.thenComparing(RecordedEvent::canonicalPayload)
		.thenComparing(RecordedEvent::eventType);

	static int[] pinned(RecordedEvent e) {
		return EventType.of(e.eventType())
			.map(StepZeroTable.PINNED_ORDER::get)
			.orElse(new int[] { 1000, Integer.MAX_VALUE });
	}

	/** Left fold over the literal Step 0 table; written independently of ShipmentStateMachine. */
	static ShipmentProjection oracle(List<RecordedEvent> input) {
		List<RecordedEvent> sorted = new ArrayList<>(input);
		sorted.sort(ORACLE_ORDER);
		List<RecordedEvent> seq = new ArrayList<>();
		for (RecordedEvent e : sorted) {
			if (seq.isEmpty() || !seq.get(seq.size() - 1).equals(e)) {
				seq.add(e);
			}
		}
		ShipmentState state = ShipmentState.PENDING;
		Instant since = null;
		Instant eta = null;
		boolean ri = false;
		int ignored = 0;
		List<Anomaly> anomalies = new ArrayList<>();
		for (RecordedEvent e : seq) {
			var type = EventType.of(e.eventType());
			if (type.isEmpty()) {
				anomalies.add(new Anomaly(AnomalyKind.UNKNOWN_EVENT_TYPE, e, state));
				ignored++;
				continue;
			}
			StepZeroTable.Expected x = StepZeroTable.expected(state, ri, type.get());
			if (x.rejection() != null) {
				anomalies.add(new Anomaly(x.rejection(), e, state));
				ignored++;
				continue;
			}
			if (!state.isTerminal() && !x.target().isTerminal()) {
				EstimatedDelivery d = EstimatedDelivery.read(e.canonicalPayload());
				if (d.kind() == EstimatedDelivery.Kind.SET) {
					eta = d.value();
				}
				else if (d.kind() == EstimatedDelivery.Kind.CLEAR) {
					eta = null;
				}
				else if (d.kind() == EstimatedDelivery.Kind.INVALID) {
					anomalies.add(new Anomaly(AnomalyKind.INVALID_ESTIMATED_DELIVERY, e, state));
				}
			}
			if (x.target() != state) {
				since = e.occurredAt();
			}
			if (type.get() == EventType.RETURN_INITIATED) {
				ri = true;
			}
			state = x.target();
		}
		return new ShipmentProjection(state, since, eta, seq.isEmpty() ? null : seq.get(0).occurredAt(),
				seq.isEmpty() ? null : seq.get(seq.size() - 1).occurredAt(), seq.size(), ignored, ri, anomalies);
	}

	/** Index in fold order of the first event that moves the shipment into a terminal state, or -1. */
	static int firstTerminalIndex(List<RecordedEvent> seq) {
		for (int i = 0; i < seq.size(); i++) {
			if (oracle(seq.subList(0, i + 1)).state().isTerminal()) {
				return i;
			}
		}
		return -1;
	}

	// ------------------------------------------------------------------ properties

	@Test
	void matchesTheIndependentReferenceFoldForEveryGeneratedSet() {
		for (long seed = 0; seed < SEEDS; seed++) {
			List<RecordedEvent> s = randomSet(new Random(seed));
			assertThat(ShipmentStateMachine.derive(s)).as("seed %d", seed).isEqualTo(oracle(s));
		}
	}

	@Test
	void i1PermutationInvariance() {
		for (long seed = 0; seed < SEEDS; seed++) {
			Random r = new Random(seed);
			List<RecordedEvent> s = randomSet(r);
			ShipmentProjection expected = ShipmentStateMachine.derive(s);
			for (int i = 0; i < 5; i++) {
				List<RecordedEvent> shuffled = new ArrayList<>(s);
				Collections.shuffle(shuffled, r);
				assertThat(ShipmentStateMachine.derive(shuffled)).as("seed %d shuffle %d", seed, i).isEqualTo(expected);
			}
		}
	}

	@Test
	void i2DuplicateInvariance() {
		for (long seed = 0; seed < SEEDS; seed++) {
			Random r = new Random(seed);
			List<RecordedEvent> s = randomSet(r);
			List<RecordedEvent> withDuplicates = new ArrayList<>(s);
			for (RecordedEvent e : s) {
				int copies = r.nextInt(3);
				for (int c = 0; c < copies; c++) {
					// a new but equal instance: duplicates are semantic, not identity-based
					withDuplicates.add(new RecordedEvent(e.eventType(), e.occurredAt(), e.location(), e.canonicalPayload()));
				}
			}
			Collections.shuffle(withDuplicates, r);
			assertThat(ShipmentStateMachine.derive(withDuplicates)).as("seed %d", seed).isEqualTo(ShipmentStateMachine.derive(s));
		}
	}

	@Test
	void i3AppendingAnEventAfterAllOthersIsOneMoreStep() {
		for (long seed = 0; seed < SEEDS; seed++) {
			Random r = new Random(seed);
			List<RecordedEvent> s = randomSet(r);
			RecordedEvent x = randomEvent(r, AFTER_ALL);
			List<RecordedEvent> seqPlusX = new ArrayList<>(ShipmentStateMachine.sortedDistinct(s));
			seqPlusX.add(x);
			List<RecordedEvent> union = new ArrayList<>(s);
			union.add(x);
			// derive(S ∪ {x}) equals folding exactly one more step after seq(S)
			assertThat(ShipmentStateMachine.derive(union)).as("seed %d", seed).isEqualTo(oracle(seqPlusX));
		}
	}

	@Test
	void i4EventsAfterTheFirstTerminalTransitionNeverChangeStateStateSinceOrEta() {
		int covered = 0;
		for (long seed = 0; seed < SEEDS; seed++) {
			Random r = new Random(seed);
			List<RecordedEvent> s = randomSet(r);
			List<RecordedEvent> seq = ShipmentStateMachine.sortedDistinct(s);
			int k = firstTerminalIndex(seq);
			if (k < 0) {
				continue;
			}
			covered++;
			ShipmentProjection before = ShipmentStateMachine.derive(s);
			Instant eStar = seq.get(k).occurredAt();
			List<RecordedEvent> extended = new ArrayList<>(s);
			int additions = 1 + r.nextInt(4);
			for (int i = 0; i < additions; i++) {
				// strictly later occurred_at than e*, hence strictly after e* in fold order
				List<Instant> later = java.util.Arrays.stream(TIMES).filter(t -> t.isAfter(eStar)).toList();
				Instant time = later.isEmpty() || r.nextBoolean() ? AFTER_ALL : later.get(r.nextInt(later.size()));
				extended.add(randomEvent(r, time));
			}
			ShipmentProjection after = ShipmentStateMachine.derive(extended);
			assertThat(after.state()).as("seed %d", seed).isEqualTo(before.state());
			assertThat(after.stateSince()).as("seed %d", seed).isEqualTo(before.stateSince());
			assertThat(after.expectedDeliveryAt()).as("seed %d", seed).isEqualTo(before.expectedDeliveryAt());
		}
		assertThat(covered).as("sets reaching a terminal state").isGreaterThan(100);
	}

	@Test
	void i5EventsBeforeTheFirstTerminalTransitionAreReDerivedAndMayChangeTheOutcome() {
		int changedOutcome = 0;
		int returnBeforeDelivery = 0;
		for (long seed = 0; seed < SEEDS; seed++) {
			Random r = new Random(seed);
			List<RecordedEvent> s = randomSet(r);
			List<RecordedEvent> seq = ShipmentStateMachine.sortedDistinct(s);
			int k = firstTerminalIndex(seq);
			if (k < 0) {
				continue;
			}
			Instant eStar = seq.get(k).occurredAt();
			Instant earlier = eStar.minusSeconds(60 + r.nextInt(3600));
			List<RecordedEvent> extended = new ArrayList<>(s);
			extended.add(randomEvent(r, earlier));
			ShipmentProjection before = ShipmentStateMachine.derive(s);
			ShipmentProjection after = ShipmentStateMachine.derive(extended);
			// No invariant beyond correct re-derivation: compare with the reference fold.
			assertThat(after).as("seed %d", seed).isEqualTo(oracle(extended));
			if (after.state() != before.state()) {
				changedOutcome++;
			}
		}
		// The documented counter-example must actually be exercised: RETURN_INITIATED before DELIVERED.
		for (long seed = 0; seed < SEEDS; seed++) {
			Random r = new Random(seed);
			Instant delivered = TIMES[1 + r.nextInt(TIMES.length - 1)];
			List<RecordedEvent> s = new ArrayList<>(List.of(new RecordedEvent("PICKED_UP", TIMES[0], null, "{}"),
					new RecordedEvent("DELIVERED", delivered, LOCATIONS[r.nextInt(3)], PAYLOADS[r.nextInt(PAYLOADS.length)])));
			assertThat(ShipmentStateMachine.derive(s).state()).isEqualTo(ShipmentState.DELIVERED);
			s.add(new RecordedEvent("RETURN_INITIATED", delivered.minusSeconds(1 + r.nextInt(1800)), null, "{}"));
			ShipmentProjection p = ShipmentStateMachine.derive(s);
			assertThat(p.state()).as("seed %d", seed).isEqualTo(ShipmentState.RETURNING);
			assertThat(p.anomalies()).extracting(Anomaly::kind).contains(AnomalyKind.DELIVERED_DURING_RETURN);
			returnBeforeDelivery++;
		}
		assertThat(changedOutcome).as("earlier additions that changed the final state").isGreaterThan(10);
		assertThat(returnBeforeDelivery).isEqualTo(SEEDS);
	}

	@Test
	void i7DifferentPayloadsAtTheSameTimeTypeAndLocationStayDistinct() {
		for (long seed = 0; seed < SEEDS; seed++) {
			Random r = new Random(seed);
			List<RecordedEvent> s = randomSet(r);
			RecordedEvent base = randomEvent(r, TIMES[r.nextInt(TIMES.length)]);
			RecordedEvent a = new RecordedEvent(base.eventType(), base.occurredAt(), base.location(), "{\"variant\":\"a\"}");
			RecordedEvent b = new RecordedEvent(base.eventType(), base.occurredAt(), base.location(), "{\"variant\":\"b\"}");
			List<RecordedEvent> withBoth = new ArrayList<>(s);
			withBoth.add(b);
			withBoth.add(a);
			int distinctBefore = ShipmentStateMachine.sortedDistinct(s).size();
			List<RecordedEvent> seq = ShipmentStateMachine.sortedDistinct(withBoth);
			assertThat(seq).as("seed %d", seed).hasSize(distinctBefore + 2);
			assertThat(seq.indexOf(a)).as("seed %d: stable relative order", seed).isLessThan(seq.indexOf(b));
		}
	}

	@Test
	void i8ToI10StructuralInvariantsAndStateCoverage() {
		Map<ShipmentState, Integer> reached = new EnumMap<>(ShipmentState.class);
		Map<AnomalyKind, Integer> anomalies = new EnumMap<>(AnomalyKind.class);
		for (long seed = 0; seed < SEEDS; seed++) {
			ShipmentProjection p = ShipmentStateMachine.derive(randomSet(new Random(seed)));
			assertThat(p.state()).as("seed %d: I8", seed).isNotEqualTo(ShipmentState.CANCELLED);
			if (p.state() == ShipmentState.RETURNING) {
				assertThat(p.returnInitiated()).as("seed %d: I9", seed).isTrue();
			}
			assertThat(p.ignoredEventCount()).as("seed %d: I10", seed).isBetween(0, p.eventCount());
			assertThat(p.stateSince() == null).as("seed %d: I10", seed).isEqualTo(p.state() == ShipmentState.PENDING);
			assertThat(p.ignoredEventCount())
				.isEqualTo((int) p.anomalies().stream().filter(a -> a.kind().eventIgnored()).count());
			reached.merge(p.state(), 1, Integer::sum);
			p.anomalies().forEach(a -> anomalies.merge(a.kind(), 1, Integer::sum));
		}
		for (ShipmentState s : ShipmentState.values()) {
			if (s != ShipmentState.CANCELLED) {
				assertThat(reached).as("generator reaches %s", s).containsKey(s);
			}
		}
		assertThat(anomalies).containsKeys(AnomalyKind.values());
	}

	/**
	 * I11 (relied on by Step 7: one ANOMALY record per stored event): within one derivation every event has
	 * at most one anomaly, and each anomaly refers to one of the input events. Non-applied events get exactly
	 * one transition/type anomaly and their ETA is never read; applied events can only get
	 * INVALID_ESTIMATED_DELIVERY.
	 */
	@Test
	void i11AtMostOneAnomalyPerEventInOneDerivation() {
		int withAnomalies = 0;
		for (long seed = 0; seed < SEEDS; seed++) {
			List<RecordedEvent> s = randomSet(new Random(seed));
			ShipmentProjection p = ShipmentStateMachine.derive(s);
			List<RecordedEvent> anomalous = p.anomalies().stream().map(Anomaly::event).toList();
			assertThat(anomalous).as("seed %d", seed).doesNotHaveDuplicates();
			assertThat(s).as("seed %d", seed).containsAll(anomalous);
			if (!anomalous.isEmpty()) {
				withAnomalies++;
			}
		}
		assertThat(withAnomalies).as("sets with anomalies").isGreaterThan(100);
	}

}
