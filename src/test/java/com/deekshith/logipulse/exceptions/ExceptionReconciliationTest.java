package com.deekshith.logipulse.exceptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.event.EventIngestionService;
import com.deekshith.logipulse.event.IngestRequest;
import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue;
import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue.Row;
import com.deekshith.logipulse.exceptions.rules.ExceptionRules;
import com.deekshith.logipulse.exceptions.rules.ExceptionThresholds;
import com.deekshith.logipulse.shipment.state.ShipmentState;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Step 11 (C4): the reconciliation sweep enqueues only missing or stale queue rows and leaves healthy ones
 * alone, with each write conditional on the generation it read. Tenant-scoped sweeps (test seam) keep other
 * test classes' shipments out; a test-only threshold argument simulates a configuration change.
 */
class ExceptionReconciliationTest extends PostgresIntegrationTest {

	static final AtomicInteger KEYS = new AtomicInteger();

	static final Instant T0 = Instant.parse("2026-11-20T08:00:00Z");

	@Autowired
	ExceptionWorker worker;

	@Autowired
	ExceptionReconciliation reconciliation;

	@Autowired
	ExceptionCheckQueue queue;

	@Autowired
	ExceptionThresholds thresholds;

	@Autowired
	EventIngestionService ingestion;

	@Autowired
	TenantService tenants;

	@Autowired
	JdbcClient jdbc;

	UUID tenant;

	@BeforeEach
	void isolate() {
		jdbc.sql("update exception_checks set due_at = null, generation = generation + 1 where due_at is not null").update();
		tenant = tenants.create("Reconciliation").getId();
		clock.set(T0);
	}

	@AfterEach
	void cleanUp() {
		reconciliation.setBeforeWrite(null);
	}

	// ---------------------------------------------------------------- helpers

	static String ev(String ref, String type, Instant at, String payload) {
		return "{\"shipmentRef\":\"" + ref + "\",\"eventType\":\"" + type + "\",\"occurredAt\":\"" + at + "\""
				+ (payload == null ? "" : ",\"payload\":" + payload) + "}";
	}

	void ingest(String... events) {
		String body = "{\"events\":[" + String.join(",", events) + "]}";
		ingestion.ingest(tenant, "recon-" + KEYS.incrementAndGet(), IngestRequest.parse(body.getBytes(StandardCharsets.UTF_8)));
	}

	UUID shipment(String ref) {
		return jdbc.sql("select id from shipments where tenant_id = :t and shipment_ref = :r").param("t", tenant).param("r", ref)
			.query(UUID.class).single();
	}

	Row row(String ref) {
		return queue.find(tenant, shipment(ref)).orElseThrow();
	}

	ShipmentState state(String ref) {
		return ShipmentState.valueOf(jdbc.sql("select state from shipments where id = :s").param("s", shipment(ref)).query(String.class).single());
	}

	int sweep() {
		return reconciliation.sweep(ExceptionRules.RULES_VERSION, tenant);
	}

	/** Healthy fixtures, all evaluated: non-terminal with a future STALLED deadline, with an ETA (LATE deadline
	 * first), overdue and parked by its schedule (STALLED recorded, no future deadline), and terminal. */
	void healthyFixtures() {
		ingest(ev("H-STALL", "PICKED_UP", T0, null));
		ingest(ev("H-ETA", "PICKED_UP", T0, "{\"estimatedDeliveryAt\":\"" + T0.plus(Duration.ofHours(5)) + "\"}"));
		ingest(ev("H-OVERDUE", "PICKED_UP", T0.minus(Duration.ofDays(10)), null));
		ingest(ev("H-DONE", "PICKED_UP", T0.minus(Duration.ofHours(2)), null), ev("H-DONE", "DELIVERED", T0, null));
		assertThat(worker.runOnce().evaluated()).isEqualTo(4);
		assertThat(row("H-STALL").dueAt()).isAfter(T0);
		assertThat(row("H-ETA").dueAt()).as("LATE deadline first").isEqualTo(T0.plus(Duration.ofHours(6)));
		assertThat(row("H-OVERDUE").dueAt()).as("parked by its schedule").isNull();
		assertThat(row("H-OVERDUE").attempts()).isZero();
		assertThat(row("H-DONE").dueAt()).as("terminal: parked").isNull();
	}

	static ExceptionThresholds withStalled(ExceptionThresholds base, ShipmentState state, Duration threshold) {
		Map<ShipmentState, Duration> stalled = new EnumMap<>(base.stalled());
		stalled.put(state, threshold);
		return new ExceptionThresholds(stalled, base.lateGrace());
	}

	// ---------------------------------------------------------------- healthy rows

	@Test
	void healthyShipmentsAreNeverReEnqueued() {
		healthyFixtures();
		Map<String, Row> before = Map.of("H-STALL", row("H-STALL"), "H-ETA", row("H-ETA"), "H-OVERDUE", row("H-OVERDUE"), "H-DONE",
				row("H-DONE"));

		assertThat(sweep()).isZero();
		clock.advance(Duration.ofHours(1));
		assertThat(sweep()).as("startup and daily runs alike").isZero();
		assertThat(reconciliation.sweep(ExceptionRules.RULES_VERSION, tenant, thresholds)).as("same thresholds").isZero();

		before.forEach((ref, row) -> assertThat(row(ref)).as("%s: no write at all", ref).isEqualTo(row));
		assertThat(worker.runOnce().evaluated()).as("no extra worker load").isZero();
	}

	@Test
	void aRowThatIsAlreadyDueIsNotTouched() {
		ingest(ev("H-FRESH", "PICKED_UP", T0, null)); // ingested, not evaluated yet: stale watermark, but due now
		Row before = row("H-FRESH");

		assertThat(sweep()).isZero();
		assertThat(row("H-FRESH")).as("no generation bump that could supersede a worker's bookkeeping").isEqualTo(before);
	}

	// ---------------------------------------------------------------- stale rows

	@Test
	void aMissingQueueRowIsRecreated() {
		healthyFixtures();
		jdbc.sql("delete from exception_checks where tenant_id = :t and shipment_id = :s").param("t", tenant).param("s", shipment("H-STALL"))
			.update();

		assertThat(sweep()).isEqualTo(1);

		assertThat(row("H-STALL").dueAt()).isEqualTo(T0);
		assertThat(row("H-STALL").generation()).isEqualTo(1);
	}

	@Test
	void aStaleEventWatermarkIsReconciled() {
		healthyFixtures();
		Row before = row("H-DONE");
		// a writer that bypassed ingestion's enqueue: the projection counts an event the queue never evaluated
		jdbc.sql("update shipments set event_count = event_count + 1 where id = :s").param("s", shipment("H-DONE")).update();

		assertThat(sweep()).as("terminal shipments too: anomalies must still be found").isEqualTo(1);

		assertThat(row("H-DONE").dueAt()).isEqualTo(T0);
		assertThat(row("H-DONE").generation()).isEqualTo(before.generation() + 1);
	}

	@Test
	void aRulesVersionChangeReconcilesEveryEvaluatedShipment() {
		healthyFixtures();

		assertThat(reconciliation.sweep(ExceptionRules.RULES_VERSION + 1, tenant)).isEqualTo(4);

		for (String ref : new String[] { "H-STALL", "H-ETA", "H-OVERDUE", "H-DONE" }) {
			assertThat(row(ref).dueAt()).as(ref).isEqualTo(T0);
		}
	}

	@Test
	void aShortenedStalledThresholdReconcilesRowsScheduledWithTheOldOne() {
		healthyFixtures();
		ExceptionThresholds shorter = withStalled(thresholds, state("H-STALL"), Duration.ofHours(1));

		// H-STALL and H-ETA (same state) now have a STALLED deadline at T0 + 1h, before their stored due_at.
		assertThat(reconciliation.sweep(ExceptionRules.RULES_VERSION, tenant, shorter)).isEqualTo(2);

		assertThat(row("H-STALL").dueAt()).isEqualTo(T0);
		assertThat(row("H-ETA").dueAt()).isEqualTo(T0);
		assertThat(row("H-OVERDUE").dueAt()).as("already overdue: nothing new to schedule").isNull();
		assertThat(row("H-DONE").dueAt()).as("terminal").isNull();
	}

	@Test
	void aShortenedLateGraceReconcilesRowsScheduledWithTheOldOne() {
		healthyFixtures();
		ExceptionThresholds shorterGrace = new ExceptionThresholds(thresholds.stalled(), Duration.ofMinutes(10));

		assertThat(reconciliation.sweep(ExceptionRules.RULES_VERSION, tenant, shorterGrace)).as("H-ETA only").isEqualTo(1);
		assertThat(row("H-ETA").dueAt()).isEqualTo(T0);
	}

	@Test
	void aLengthenedThresholdReconcilesARowParkedByItsSchedule() {
		healthyFixtures();
		ExceptionThresholds longer = withStalled(thresholds, state("H-OVERDUE"), Duration.ofDays(30));

		int enqueued = reconciliation.sweep(ExceptionRules.RULES_VERSION, tenant, longer);

		assertThat(row("H-OVERDUE").dueAt()).as("a deadline now lies ahead").isEqualTo(T0);
		assertThat(row("H-STALL").dueAt()).as("fires earlier than needed: harmless, not re-enqueued").isAfter(T0);
		assertThat(enqueued).isEqualTo(1);
	}

	// ---------------------------------------------------------------- concurrency

	@Test
	void ingestionBetweenTheSweepsReadAndWriteWins() {
		healthyFixtures();
		Row before = row("H-STALL");
		Row otherBefore = row("H-DONE");
		reconciliation.setBeforeWrite(() -> ingest(ev("H-STALL", "IN_TRANSIT", T0, null)));

		int enqueued = reconciliation.sweep(ExceptionRules.RULES_VERSION + 1, tenant);

		assertThat(enqueued).as("H-STALL's write skipped").isEqualTo(3);
		Row after = row("H-STALL");
		assertThat(after.generation()).as("only ingestion's increment").isEqualTo(before.generation() + 1);
		assertThat(after.dueAt()).isEqualTo(T0);
		assertThat(row("H-DONE").generation()).isEqualTo(otherBefore.generation() + 1);
	}

}
