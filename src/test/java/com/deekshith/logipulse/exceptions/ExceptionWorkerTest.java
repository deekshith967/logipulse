package com.deekshith.logipulse.exceptions;

import static com.deekshith.logipulse.common.SqlTime.utc;
import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.apikey.ApiKeyService;
import com.deekshith.logipulse.event.CanonicalJson;
import com.deekshith.logipulse.event.EventIngestionService;
import com.deekshith.logipulse.event.IngestRequest;
import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue;
import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue.Row;
import com.deekshith.logipulse.exceptions.rules.ExceptionRules;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Phase 3: ingestion enqueue, the worker (Tx A / Tx B), scheduling decisions and the reconciliation
 * sweep, against PostgreSQL 17 with the deterministic MutableClock. Every test first parks all queue
 * rows (other test classes enqueue too), so worker counts only reflect this test's shipments.
 */
class ExceptionWorkerTest extends PostgresIntegrationTest {

	static final AtomicInteger KEYS = new AtomicInteger();

	static final Instant T0 = Instant.parse("2026-10-01T08:00:00Z");

	@Autowired
	ExceptionWorker worker;

	@Autowired
	ExceptionReconciliation reconciliation;

	@Autowired
	ExceptionCheckQueue queue;

	@Autowired
	ExceptionProperties properties;

	@Autowired
	EventIngestionService ingestion;

	@Autowired
	TenantService tenants;

	@Autowired
	ApiKeyService apiKeys;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	PlatformTransactionManager transactionManager;

	UUID tenant;

	UUID actorKey;

	@BeforeEach
	void isolate() {
		jdbc.sql("update exception_checks set due_at = null, generation = generation + 1 where due_at is not null").update();
		tenant = tenants.create("Worker").getId();
		actorKey = apiKeys.issue(tenant, "operator").key().getId();
		clock.set(T0);
	}

	@AfterEach
	void resetHook() {
		worker.setBeforeRetryBookkeeping(null);
	}

	// ---------------------------------------------------------------- helpers

	static String ev(String ref, String type, Instant at, String payload) {
		return "{\"shipmentRef\":\"" + ref + "\",\"eventType\":\"" + type + "\",\"occurredAt\":\"" + at + "\""
				+ (payload == null ? "" : ",\"payload\":" + payload) + "}";
	}

	static String ev(String ref, String type, Instant at) {
		return ev(ref, type, at, null);
	}

	void ingest(UUID t, String... events) {
		String body = "{\"events\":[" + String.join(",", events) + "]}";
		ingestion.ingest(t, "worker-" + KEYS.incrementAndGet(), IngestRequest.parse(body.getBytes(StandardCharsets.UTF_8)));
	}

	void ingest(String... events) {
		ingest(tenant, events);
	}

	UUID shipment(UUID t, String ref) {
		return jdbc.sql("select id from shipments where tenant_id = :t and shipment_ref = :r").param("t", t).param("r", ref)
			.query(UUID.class).single();
	}

	Row row(String ref) {
		return queue.find(tenant, shipment(tenant, ref)).orElseThrow();
	}

	record Rec(UUID id, String type, String key, String status, String details, Instant openedAt, Instant clearedAt) {
	}

	List<Rec> records(UUID t, String ref) {
		return jdbc.sql("""
				select id, exception_type, detection_key, status, details::text as details, opened_at, condition_cleared_at
				  from exception_records where tenant_id = :t and shipment_ref = :r order by opened_at, detection_key
				""").param("t", t).param("r", ref).query((rs, n) -> new Rec(rs.getObject("id", UUID.class), rs.getString("exception_type"),
				rs.getString("detection_key"), rs.getString("status"), rs.getString("details"),
				rs.getObject("opened_at", OffsetDateTime.class).toInstant(),
				rs.getObject("condition_cleared_at", OffsetDateTime.class) == null ? null
						: rs.getObject("condition_cleared_at", OffsetDateTime.class).toInstant()))
			.list();
	}

	List<Rec> records(String ref) {
		return records(tenant, ref);
	}

	/** What the Phase 4 resolve endpoint will do: resolve, and enqueue in the same transaction. */
	void resolveAndEnqueue(Rec record, String ref) {
		new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
			queue.enqueue(tenant, new ExceptionCheckQueue.ShipmentKey(shipment(tenant, ref), ref), clock.instant());
			jdbc.sql("""
					update exception_records set status = 'RESOLVED', resolved_at = :at, resolved_by_key_id = :by, resolution_note = 'handled'
					 where tenant_id = :t and id = :id
					""").param("at", utc(clock.instant())).param("by", actorKey).param("t", tenant).param("id", record.id()).update();
		});
	}

	// ---------------------------------------------------------------- ingestion enqueue

	@Test
	void ingestionEnqueuesWithGenerationAndResetsAttempts() {
		ingest(ev("Q-1", "PICKED_UP", T0));
		Row first = row("Q-1");
		assertThat(first.dueAt()).isEqualTo(T0);
		assertThat(first.generation()).isEqualTo(1);
		assertThat(first.attempts()).isZero();
		assertThat(first.evaluatedEventCount()).isNull();

		clock.advance(Duration.ofMinutes(5));
		jdbc.sql("update exception_checks set attempts = 3 where tenant_id = :t and shipment_id = :s")
			.param("t", tenant).param("s", shipment(tenant, "Q-1")).update();
		ingest(ev("Q-1", "IN_TRANSIT", T0.plusSeconds(60)));
		Row second = row("Q-1");
		assertThat(second.dueAt()).as("least(): an overdue row keeps its earlier due_at").isEqualTo(T0);
		assertThat(second.generation()).isEqualTo(2);
		assertThat(second.attempts()).isZero();

		ingest(ev("Q-1", "IN_TRANSIT", T0.plusSeconds(60))); // duplicate only: no new events
		assertThat(row("Q-1").generation()).isEqualTo(2);
	}

	// ---------------------------------------------------------------- rules end to end

	@Test
	void stalledOpensAtTheThresholdExactlyOnceThenParks() {
		ingest(ev("S-1", "PICKED_UP", T0));
		ExceptionWorker.RunResult first = worker.runOnce();
		assertThat(first.evaluated()).isEqualTo(1);
		assertThat(records("S-1")).isEmpty();
		Row scheduled = row("S-1");
		assertThat(scheduled.dueAt()).isEqualTo(T0.plus(Duration.ofHours(48)));
		assertThat(scheduled.generation()).isEqualTo(2);
		assertThat(scheduled.evaluatedEventCount()).isEqualTo(1);
		assertThat(scheduled.evaluatedRulesVersion()).isEqualTo(ExceptionRules.RULES_VERSION);
		assertThat(scheduled.evaluatedAt()).isEqualTo(T0);

		clock.set(T0.plus(Duration.ofHours(48)).minusSeconds(1));
		assertThat(worker.runOnce().evaluated()).as("not due yet").isZero();

		clock.set(T0.plus(Duration.ofHours(48)));
		assertThat(worker.runOnce().opened()).isEqualTo(1);
		List<Rec> recs = records("S-1");
		assertThat(recs).singleElement().satisfies(r -> {
			assertThat(r.type()).isEqualTo("STALLED");
			assertThat(r.key()).isEqualTo("T=2026-10-01T08:00:00.000000Z");
			assertThat(r.status()).isEqualTo("OPEN");
			assertThat(r.openedAt()).isEqualTo(T0.plus(Duration.ofHours(48)));
			assertThat((String) JsonPath.read(r.details(), "$.state")).isEqualTo("IN_TRANSIT");
			assertThat((String) JsonPath.read(r.details(), "$.threshold")).isEqualTo("PT48H");
		});
		assertThat(row("S-1").dueAt()).as("overdue and recorded: parked").isNull();

		clock.advance(Duration.ofDays(30));
		assertThat(worker.runOnce().evaluated()).isZero();
		assertThat(records("S-1")).hasSize(1);
	}

	@Test
	void lateOpensAfterGraceAndTheRowMovesToTheNextDeadline() {
		ingest(ev("L-1", "OUT_FOR_DELIVERY", T0, "{\"estimatedDeliveryAt\":\"2026-10-01T12:00:00Z\"}"));
		worker.runOnce();
		assertThat(row("L-1").dueAt()).isEqualTo(Instant.parse("2026-10-01T13:00:00Z"));

		clock.set(Instant.parse("2026-10-01T13:00:00Z"));
		worker.runOnce();
		assertThat(records("L-1")).extracting(Rec::type, Rec::key).containsExactly(org.assertj.core.groups.Tuple
			.tuple("LATE", "ETA=2026-10-01T12:00:00.000000Z"));
		assertThat(row("L-1").dueAt()).as("next: OUT_FOR_DELIVERY stalls 12h after 08:00").isEqualTo(Instant.parse("2026-10-01T20:00:00Z"));
	}

	@Test
	void anomalyClassificationChangeKeepsOneRecordWithOriginalDetails() {
		ingest(ev("A-1", "PICKED_UP", T0), ev("A-1", "LABEL_CREATED", T0.plus(Duration.ofHours(2))));
		worker.runOnce();
		List<Rec> before = records("A-1");
		assertThat(before).singleElement().satisfies(r -> {
			assertThat(r.type()).isEqualTo("ANOMALY");
			assertThat((String) JsonPath.read(r.details(), "$.kind")).isEqualTo("INVALID_TRANSITION");
		});

		// A late, earlier DELIVERED: the label event is now AFTER_TERMINAL.
		ingest(ev("A-1", "DELIVERED", T0.plus(Duration.ofMinutes(90))));
		worker.runOnce();
		List<Rec> after = records("A-1");
		assertThat(after).as("still exactly one record for that event").hasSize(1);
		assertThat(after.get(0).id()).isEqualTo(before.get(0).id());
		assertThat(after.get(0).details()).as("original detection details preserved").isEqualTo(before.get(0).details());
		assertThat(after.get(0).status()).isEqualTo("OPEN");
		assertThat(after.get(0).clearedAt()).as("still anomalous: not cleared").isNull();
	}

	@Test
	void anomalyConditionClearsOnceWhenTheEventBecomesValid() {
		ingest(ev("A-2", "PICKED_UP", T0), ev("A-2", "OUT_FOR_DELIVERY", T0.plus(Duration.ofHours(1))),
				ev("A-2", "PICKED_UP", T0.plus(Duration.ofHours(3))));
		worker.runOnce();
		assertThat(records("A-2")).singleElement().satisfies(r -> assertThat(r.clearedAt()).isNull());

		clock.advance(Duration.ofMinutes(10));
		ingest(ev("A-2", "EXCEPTION", T0.plus(Duration.ofHours(2)))); // PICKED_UP@+3h now resumes from EXCEPTION
		worker.runOnce();
		Rec cleared = records("A-2").get(0);
		assertThat(cleared.clearedAt()).isEqualTo(T0.plus(Duration.ofMinutes(10)));
		assertThat(cleared.status()).isEqualTo("OPEN");

		clock.advance(Duration.ofMinutes(10));
		ingest(ev("A-2", "IN_TRANSIT", T0.plus(Duration.ofHours(4))));
		worker.runOnce();
		assertThat(records("A-2")).singleElement().satisfies(r -> assertThat(r.clearedAt()).as("set once").isEqualTo(cleared.clearedAt()));
	}

	@Test
	void lateClearingIsHistoricalAndANewEtaIsANewEpisode() {
		ingest(ev("LH", "OUT_FOR_DELIVERY", T0, "{\"estimatedDeliveryAt\":\"2026-10-01T12:00:00Z\"}"));
		clock.set(Instant.parse("2026-10-01T13:00:00Z"));
		worker.runOnce();
		Rec late = records("LH").get(0);
		assertThat(late.key()).isEqualTo("ETA=2026-10-01T12:00:00.000000Z");

		clock.set(Instant.parse("2026-10-01T19:00:00Z"));
		ingest(ev("LH", "DELIVERED", Instant.parse("2026-10-01T18:00:00Z")));
		worker.runOnce();
		Instant clearedAt = records("LH").get(0).clearedAt();
		assertThat(clearedAt).isEqualTo(Instant.parse("2026-10-01T19:00:00Z"));

		// Older events make the state non-terminal again (EXCEPTION after a return): ETA unchanged.
		clock.set(Instant.parse("2026-10-02T09:00:00Z"));
		ingest(ev("LH", "RETURN_INITIATED", Instant.parse("2026-10-01T09:00:00Z")),
				ev("LH", "EXCEPTION", Instant.parse("2026-10-01T10:00:00Z")));
		worker.runOnce();
		List<Rec> recs = records("LH").stream().filter(r -> r.type().equals("LATE")).toList();
		assertThat(recs).as("original episode not reopened, no duplicate").singleElement().satisfies(r -> {
			assertThat(r.clearedAt()).isEqualTo(clearedAt);
			assertThat(r.status()).isEqualTo("OPEN");
		});

		resolveAndEnqueue(recs.get(0), "LH");
		worker.runOnce();
		assertThat(records("LH").stream().filter(r -> r.type().equals("LATE"))).as("same ETA after resolution: nothing new").hasSize(1);

		ingest(ev("LH", "ETA_UPDATED", Instant.parse("2026-10-01T11:00:00Z"), "{\"estimatedDeliveryAt\":\"2026-10-01T16:00:00Z\"}"));
		worker.runOnce();
		assertThat(records("LH").stream().filter(r -> r.type().equals("LATE")).map(Rec::key))
			.containsExactlyInAnyOrder("ETA=2026-10-01T12:00:00.000000Z", "ETA=2026-10-01T16:00:00.000000Z");
		worker.runOnce();
		assertThat(records("LH").stream().filter(r -> r.type().equals("LATE"))).hasSize(2);
	}

	@Test
	void stalledClearingIsHistoricalWhenAnOlderEventMakesTheShipmentNonTerminalAgain() {
		ingest(ev("SH", "PICKED_UP", T0));
		clock.set(T0.plus(Duration.ofHours(48)));
		worker.runOnce();
		assertThat(records("SH")).singleElement().satisfies(r -> assertThat(r.type()).isEqualTo("STALLED"));

		clock.advance(Duration.ofHours(1));
		ingest(ev("SH", "DELIVERED", T0.minus(Duration.ofHours(1)))); // older: terminal, frontier unchanged
		worker.runOnce();
		Instant clearedAt = stalled("SH").get(0).clearedAt();
		assertThat(clearedAt).isEqualTo(T0.plus(Duration.ofHours(49)));
		// PICKED_UP after DELIVERED is now AFTER_TERMINAL: its own ANOMALY record.
		assertThat(anomalies("SH")).singleElement().satisfies(r -> assertThat((String) JsonPath.read(r.details(), "$.kind"))
			.isEqualTo("AFTER_TERMINAL"));

		clock.set(T0.plus(Duration.ofDays(10)));
		ingest(ev("SH", "RETURN_INITIATED", T0.minus(Duration.ofHours(2)))); // older again: RETURNING
		worker.runOnce();
		assertThat(stalled("SH")).singleElement().satisfies(r -> {
			assertThat(r.key()).isEqualTo("T=2026-10-01T08:00:00.000000Z");
			assertThat(r.clearedAt()).as("historical, set once").isEqualTo(clearedAt);
			assertThat(r.status()).isEqualTo("OPEN");
		});
		// PICKED_UP is now INVALID_TRANSITION (same record, original details); DELIVERED is DELIVERED_DURING_RETURN.
		List<Rec> anomalies = anomalies("SH");
		assertThat(anomalies).hasSize(2);
		assertThat(anomalies).extracting(r -> (String) JsonPath.read(r.details(), "$.kind"))
			.containsExactlyInAnyOrder("AFTER_TERMINAL", "DELIVERED_DURING_RETURN");
	}

	List<Rec> stalled(String ref) {
		return records(ref).stream().filter(r -> r.type().equals("STALLED")).toList();
	}

	List<Rec> anomalies(String ref) {
		return records(ref).stream().filter(r -> r.type().equals("ANOMALY")).toList();
	}

	@Test
	void blockedEpisodeIsOpenedAfterTheActiveRecordIsResolved() {
		ingest(ev("B-1", "PICKED_UP", T0));
		clock.set(T0.plus(Duration.ofHours(48)));
		worker.runOnce();
		Rec e1 = records("B-1").get(0);

		// Fresh progress, then a second stall: E2 is eligible but blocked by the active E1.
		Instant progress = T0.plus(Duration.ofHours(49));
		clock.set(progress);
		ingest(ev("B-1", "IN_TRANSIT", progress));
		worker.runOnce();
		assertThat(records("B-1").get(0).clearedAt()).as("E1's silence ended, observed now").isEqualTo(progress);
		assertThat(row("B-1").dueAt()).as("next: E2's deadline").isEqualTo(progress.plus(Duration.ofHours(48)));

		clock.set(progress.plus(Duration.ofHours(48)));
		worker.runOnce();
		assertThat(records("B-1")).as("E2 eligible but blocked by the active E1").hasSize(1);
		assertThat(row("B-1").dueAt()).as("blocked and overdue: parked").isNull();

		resolveAndEnqueue(e1, "B-1");
		assertThat(row("B-1").dueAt()).isEqualTo(clock.instant());
		assertThat(worker.runOnce().opened()).isEqualTo(1);
		assertThat(records("B-1")).extracting(Rec::key)
			.containsExactly("T=2026-10-01T08:00:00.000000Z", "T=2026-10-03T09:00:00.000000Z");
		worker.runOnce();
		assertThat(records("B-1")).hasSize(2);
	}

	@Test
	void tenantsAreIsolated() {
		UUID other = tenants.create("Worker other").getId();
		ingest(tenant, ev("SAME", "PICKED_UP", T0));
		ingest(other, ev("SAME", "EXCEPTION", T0));
		clock.set(T0.plus(Duration.ofHours(48)));
		worker.runOnce();
		assertThat(records(tenant, "SAME")).singleElement().satisfies(r -> assertThat((String) JsonPath.read(r.details(), "$.state"))
			.isEqualTo("IN_TRANSIT"));
		assertThat(records(other, "SAME")).singleElement().satisfies(r -> assertThat((String) JsonPath.read(r.details(), "$.state"))
			.isEqualTo("EXCEPTION"));
		Integer mismatched = jdbc.sql("""
				select count(*) from exception_records r join shipments s on s.id = r.shipment_id
				 where r.tenant_id <> s.tenant_id
				""").query(Integer.class).single();
		assertThat(mismatched).isZero();
	}

	// ---------------------------------------------------------------- retry and generation

	@Test
	void failedEvaluationRollsBackAndRetryBookkeepingIsPersistedSeparately() {
		ingest(ev("FAIL-1", "PICKED_UP", T0), ev("FAIL-1", "LABEL_CREATED", T0.plusSeconds(60))); // anomaly -> insert fails
		long claimedGeneration = row("FAIL-1").generation();

		ExceptionWorker.RunResult result = worker.runOnce();
		assertThat(result.failed()).isEqualTo(1);
		assertThat(records("FAIL-1")).as("Tx A rolled back: no record").isEmpty();
		Row failed = row("FAIL-1");
		assertThat(failed.attempts()).isEqualTo(1);
		assertThat(failed.lastAttemptAt()).isEqualTo(T0);
		assertThat(failed.lastError()).contains("test-induced exception record insert failure");
		assertThat(failed.dueAt()).isEqualTo(T0.plus(Duration.ofMinutes(2)));
		assertThat(failed.generation()).isEqualTo(claimedGeneration + 1);
		assertThat(failed.evaluatedEventCount()).as("Tx A's watermark rolled back").isNull();

		assertThat(worker.runOnce().failed()).as("backing off").isZero();
		clock.set(T0.plus(Duration.ofMinutes(2)));
		worker.runOnce();
		assertThat(row("FAIL-1").attempts()).isEqualTo(2);
		assertThat(row("FAIL-1").dueAt()).isEqualTo(T0.plus(Duration.ofMinutes(2)).plus(Duration.ofMinutes(4)));
	}

	@Test
	void ingestionReEnqueuingAnOverdueRowWhileTxAFailsWins() {
		ingest(ev("FAIL-2", "PICKED_UP", T0), ev("FAIL-2", "LABEL_CREATED", T0.plusSeconds(60)));
		Row before = row("FAIL-2");
		jdbc.sql("update exception_checks set attempts = 2 where tenant_id = :t and shipment_id = :s")
			.param("t", tenant).param("s", shipment(tenant, "FAIL-2")).update();
		worker.setBeforeRetryBookkeeping(() -> ingest(ev("FAIL-2", "IN_TRANSIT", T0.plusSeconds(120))));

		assertThat(worker.runOnce().failed()).isEqualTo(1);

		Row after = row("FAIL-2");
		assertThat(after.dueAt()).as("unchanged: least() kept the overdue due_at").isEqualTo(before.dueAt());
		assertThat(after.generation()).as("ingestion incremented it; Tx B did not").isEqualTo(before.generation() + 1);
		assertThat(after.attempts()).as("ingestion's reset survived").isZero();
		assertThat(after.lastError()).as("Tx B skipped").isNull();
		assertThat(after.lastAttemptAt()).isNull();
	}

	@Test
	void resolutionReEnqueuingWhileTxAFailsWins() {
		ingest(ev("FAIL-3", "PICKED_UP", T0), ev("FAIL-3", "LABEL_CREATED", T0.plusSeconds(60)));
		Row before = row("FAIL-3");
		UUID id = shipment(tenant, "FAIL-3");
		worker.setBeforeRetryBookkeeping(() -> new TransactionTemplate(transactionManager)
			.executeWithoutResult(s -> queue.enqueue(tenant, new ExceptionCheckQueue.ShipmentKey(id, "FAIL-3"), clock.instant())));

		worker.runOnce();

		Row after = row("FAIL-3");
		assertThat(after.generation()).isEqualTo(before.generation() + 1);
		assertThat(after.attempts()).isZero();
		assertThat(after.lastError()).isNull();
		assertThat(after.dueAt()).isEqualTo(before.dueAt());
	}

	@Test
	void staleRetryBookkeepingIsRejected() {
		ingest(ev("Q-STALE", "PICKED_UP", T0));
		UUID id = shipment(tenant, "Q-STALE");
		ExceptionCheckQueue.Claim stale = new ExceptionCheckQueue.Claim(tenant, id, "Q-STALE", row("Q-STALE").generation(), 0);
		ingest(ev("Q-STALE", "IN_TRANSIT", T0.plusSeconds(60))); // generation moves on
		Boolean written = new TransactionTemplate(transactionManager)
			.execute(s -> queue.recordFailure(stale, T0, "x", T0.plusSeconds(60)));
		assertThat(written).isFalse();
		assertThat(row("Q-STALE").attempts()).isZero();
	}

	@Test
	void aFailingShipmentIsTriedOncePerCycleAndOthersAreStillProcessed() {
		ingest(ev("FAIL-4", "PICKED_UP", T0), ev("FAIL-4", "LABEL_CREATED", T0.plusSeconds(60)));
		ingest(ev("OK-4", "PICKED_UP", T0));
		ExceptionWorker.RunResult result = worker.runOnce();
		assertThat(result.failed()).isEqualTo(1);
		assertThat(result.evaluated()).isEqualTo(1);
		assertThat(row("FAIL-4").attempts()).isEqualTo(1);
		assertThat(row("OK-4").evaluatedEventCount()).isEqualTo(1);
	}

	/**
	 * Step 10 (C3): consecutive row-specific failures no longer abort the cycle (that let a block of broken
	 * shipments starve healthy ones). Infrastructure failures still abort: see ExceptionRetryPolicyTest.
	 */
	@Test
	void consecutiveRowSpecificFailuresDoNotAbortTheCycle() {
		for (int i = 0; i < 4; i++) {
			ingest(ev("FAIL-A" + i, "PICKED_UP", T0), ev("FAIL-A" + i, "LABEL_CREATED", T0.plusSeconds(60)));
		}
		ExceptionWorker.RunResult result = worker.runOnce();
		assertThat(result.failed()).isEqualTo(4);
		assertThat(result.aborted()).isFalse();
		List<Integer> attempts = jdbc.sql("""
				select c.attempts from exception_checks c join shipments s on s.tenant_id = c.tenant_id and s.id = c.shipment_id
				 where c.tenant_id = :t and s.shipment_ref like 'FAIL-A%' order by c.attempts
				""").param("t", tenant).query(Integer.class).list();
		assertThat(attempts).containsExactly(1, 1, 1, 1);
	}

	@Test
	void aShipmentLockedByIngestionIsSkippedAndStaysDue() throws Exception {
		ingest(ev("LOCK-1", "PICKED_UP", T0));
		UUID id = shipment(tenant, "LOCK-1");
		Row before = row("LOCK-1");
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ExecutorService holder = Executors.newSingleThreadExecutor();
		try {
			Future<?> lock = holder.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
				jdbc.sql("select id from shipments where tenant_id = :t and id = :id for update").param("t", tenant).param("id", id)
					.query(UUID.class).single();
				locked.countDown();
				try {
					release.await(30, TimeUnit.SECONDS);
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}));
			assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

			ExceptionWorker.RunResult result = worker.runOnce();
			assertThat(result.skipped()).isEqualTo(1);
			assertThat(row("LOCK-1")).as("untouched").isEqualTo(before);

			release.countDown();
			lock.get(10, TimeUnit.SECONDS);
		}
		finally {
			release.countDown();
			holder.shutdownNow();
		}
		assertThat(worker.runOnce().evaluated()).isEqualTo(1);
	}

	// ---------------------------------------------------------------- reconciliation

	@Test
	void sweepRecreatesMissingRowsButLeavesHealthyNonTerminalShipmentsAlone() {
		ingest(ev("R-1", "PICKED_UP", T0));
		worker.runOnce();
		jdbc.sql("delete from exception_checks where tenant_id = :t and shipment_id = :s") // simulate a pre-V4 shipment
			.param("t", tenant).param("s", shipment(tenant, "R-1")).update();
		ingest(ev("R-2", "PICKED_UP", T0));
		worker.runOnce(); // R-2 evaluated: non-terminal, scheduled in the future
		Row r2 = row("R-2");

		clock.advance(Duration.ofHours(1));
		reconciliation.sweep();
		assertThat(row("R-1").dueAt()).as("missing row recreated, due now").isEqualTo(clock.instant());
		assertThat(row("R-1").generation()).isEqualTo(1);
		// Step 11 (C4): a healthy non-terminal shipment is no longer re-enqueued by every sweep.
		assertThat(row("R-2")).as("healthy: untouched").isEqualTo(r2);
	}

	@Test
	void sweepRediscoversAnInvalidStoredEtaOnATerminalShipment() {
		ingest(ev("R-ETA", "PICKED_UP", T0), ev("R-ETA", "DELIVERED", T0.plus(Duration.ofHours(4))));
		worker.runOnce();
		assertThat(records("R-ETA")).isEmpty();
		UUID id = shipment(tenant, "R-ETA");

		// Legacy data: an applied event with an invalid stored ETA (ingestion would reject it today). The
		// legacy writer also updated the projection's event_count; ignored_event_count stays 0.
		String payload = "{\"estimatedDeliveryAt\":\"2026-10-03\"}";
		jdbc.sql("""
				insert into events (id, tenant_id, shipment_id, shipment_ref, event_type, occurred_at, received_at, location,
				                    payload, payload_sha256)
				values (:id, :t, :s, 'R-ETA', 'IN_TRANSIT', :at, :at, null, cast(:p as jsonb), :h)
				""").param("id", UUID.randomUUID()).param("t", tenant).param("s", id).param("at", utc(T0.plus(Duration.ofHours(1))))
			.param("p", payload).param("h", CanonicalJson.sha256(payload)).update();
		jdbc.sql("update shipments set event_count = event_count + 1 where tenant_id = :t and id = :s").param("t", tenant).param("s", id).update();
		assertThat(jdbc.sql("select ignored_event_count from shipments where id = :s").param("s", id).query(Integer.class).single()).isZero();

		long parkedGeneration = row("R-ETA").generation();
		reconciliation.sweep(); // the real, global sweep
		assertThat(row("R-ETA").generation()).as("watermark behind: enqueued").isEqualTo(parkedGeneration + 1);
		parkOtherTenants(); // the global sweep also enqueued other tests' (partly deliberately broken) shipments
		worker.runOnce();
		assertThat(records("R-ETA")).singleElement().satisfies(r -> {
			assertThat(r.type()).isEqualTo("ANOMALY");
			assertThat((String) JsonPath.read(r.details(), "$.kind")).isEqualTo("INVALID_ESTIMATED_DELIVERY");
		});

		long evaluatedGeneration = row("R-ETA").generation();
		reconciliation.sweep();
		assertThat(row("R-ETA").generation()).as("fully evaluated terminal shipment: not enqueued").isEqualTo(evaluatedGeneration);

		reconciliation.sweep(ExceptionRules.RULES_VERSION + 1);
		assertThat(row("R-ETA").generation()).as("rules version bump: enqueued").isEqualTo(evaluatedGeneration + 1);
		parkOtherTenants();
		worker.runOnce();
		assertThat(records("R-ETA")).as("no duplicate").hasSize(1);
	}

	/** Test isolation in the shared database: only this test's tenant stays due. */
	void parkOtherTenants() {
		jdbc.sql("update exception_checks set due_at = null, generation = generation + 1 where tenant_id <> :t and due_at is not null")
			.param("t", tenant).update();
	}

	@Test
	void sweepUsesKeysetBatches() {
		int original = properties.getReconciliation().getBatchSize();
		try {
			properties.getReconciliation().setBatchSize(2);
			for (int i = 0; i < 5; i++) {
				ingest(ev("K-" + i, "PICKED_UP", T0));
			}
			worker.runOnce();
			// Step 11: healthy rows are no longer sweep targets, so a rules-version bump makes all five stale.
			assertThat(reconciliation.sweep(ExceptionRules.RULES_VERSION + 1, tenant)).isEqualTo(5);
			for (int i = 0; i < 5; i++) {
				assertThat(row("K-" + i).dueAt()).as("K-%d", i).isEqualTo(clock.instant());
			}
		}
		finally {
			properties.getReconciliation().setBatchSize(original);
		}
	}

	// ---------------------------------------------------------------- configuration

	@Test
	void schedulerIsDisabledInTestsAndThresholdsComeFromConfiguration(@Autowired org.springframework.context.ApplicationContext ctx) {
		assertThat(ctx.getBeanNamesForType(ExceptionSchedulingConfiguration.ExceptionScheduler.class)).isEmpty();
		assertThat(ctx.getBean(com.deekshith.logipulse.exceptions.rules.ExceptionThresholds.class))
			.isEqualTo(com.deekshith.logipulse.exceptions.rules.ExceptionThresholds.defaults());
	}

}
