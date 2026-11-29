package com.deekshith.logipulse.exceptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.apikey.ApiKeyService;
import com.deekshith.logipulse.event.EventIngestionService;
import com.deekshith.logipulse.event.EventLogReader;
import com.deekshith.logipulse.event.IngestRequest;
import com.deekshith.logipulse.exceptions.ExceptionLifecycleService.ExceptionStateConflictException;
import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue;
import com.deekshith.logipulse.exceptions.rules.Candidate;
import com.deekshith.logipulse.exceptions.rules.Evaluation;
import com.deekshith.logipulse.exceptions.rules.ExceptionRules;
import com.deekshith.logipulse.exceptions.rules.ExceptionThresholds;
import com.deekshith.logipulse.exceptions.rules.ExceptionType;
import com.deekshith.logipulse.exceptions.rules.IdentifiedEvent;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * Phase 5: real concurrent transactions against PostgreSQL 17 (workers, ingestion, lifecycle API service,
 * reconciliation sweep). Every thread's exception is collected; a deadlock or lock error fails the test.
 * Where an interleaving matters it is forced with a held lock rather than left to timing.
 */
class ExceptionConcurrencyTest extends PostgresIntegrationTest {

	static final AtomicInteger KEYS = new AtomicInteger();

	static final Instant T0 = Instant.parse("2026-12-01T08:00:00Z");

	@Autowired
	ExceptionWorker worker;

	@Autowired
	ExceptionReconciliation reconciliation;

	@Autowired
	ExceptionLifecycleService lifecycle;

	@Autowired
	ExceptionRecordRepository records;

	@Autowired
	ExceptionCheckQueue queue;

	@Autowired
	ExceptionThresholds thresholds;

	@Autowired
	EventIngestionService ingestion;

	@Autowired
	EventLogReader eventLog;

	@Autowired
	TenantService tenants;

	@Autowired
	ApiKeyService apiKeys;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	PlatformTransactionManager transactionManager;

	ExecutorService pool;

	UUID tenant;

	UUID actor;

	@BeforeEach
	void setUp() {
		jdbc.sql("update exception_checks set due_at = null, generation = generation + 1 where due_at is not null").update();
		pool = Executors.newFixedThreadPool(8);
		tenant = tenants.create("Concurrency").getId();
		actor = apiKeys.issue(tenant, "ops").key().getId();
		clock.set(T0);
	}

	@AfterEach
	void tearDown() throws InterruptedException {
		pool.shutdownNow();
		assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
	}

	// ---------------------------------------------------------------- helpers

	static String ev(String ref, String type, Instant at) {
		return "{\"shipmentRef\":\"" + ref + "\",\"eventType\":\"" + type + "\",\"occurredAt\":\"" + at + "\"}";
	}

	void ingest(String... events) {
		String body = "{\"events\":[" + String.join(",", events) + "]}";
		ingestion.ingest(tenant, "conc-" + KEYS.incrementAndGet(), IngestRequest.parse(body.getBytes(StandardCharsets.UTF_8)));
	}

	/** Runs all tasks behind a common start gate; returns results, failing on any thrown exception. */
	<T> List<T> runTogether(List<Callable<T>> tasks) throws Exception {
		CountDownLatch ready = new CountDownLatch(tasks.size());
		CountDownLatch go = new CountDownLatch(1);
		List<Future<T>> futures = new ArrayList<>();
		for (Callable<T> task : tasks) {
			futures.add(pool.submit(() -> {
				ready.countDown();
				go.await();
				return task.call();
			}));
		}
		assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
		go.countDown();
		List<T> results = new ArrayList<>();
		for (Future<T> f : futures) {
			results.add(f.get(120, TimeUnit.SECONDS)); // rethrows any exception (deadlock, lock failure, ...)
		}
		return results;
	}

	/** Runs the worker until nothing is due (sequential settle after a concurrent phase). */
	void settle() {
		for (int i = 0; i < 50; i++) {
			ExceptionWorker.RunResult r = worker.runOnce();
			assertThat(r.failed()).as("settle run %d", i).isZero();
			if (r.evaluated() + r.skipped() == 0) {
				return;
			}
		}
		throw new AssertionError("worker did not settle");
	}

	int count(String sql) {
		return jdbc.sql(sql).param("t", tenant).query(Integer.class).single();
	}

	UUID shipment(String ref) {
		return jdbc.sql("select id from shipments where tenant_id = :t and shipment_ref = :r").param("t", tenant).param("r", ref)
			.query(UUID.class).single();
	}

	UUID record(String ref, String type, String key) {
		return jdbc.sql("select id from exception_records where tenant_id = :t and shipment_ref = :r and exception_type = :ty and detection_key = :k")
			.param("t", tenant).param("r", ref).param("ty", type).param("k", key).query(UUID.class).single();
	}

	static void assertNoFailures(List<ExceptionWorker.RunResult> results) {
		assertThat(results).allSatisfy(r -> assertThat(r.failed()).as("worker failures (e.g. deadlocks)").isZero());
	}

	// ---------------------------------------------------------------- 1. many workers

	@Test
	void eightWorkersProcessFiftyShipmentsExactlyOnceEach() throws Exception {
		for (int round = 0; round < 3; round++) {
			String prefix = "W" + round + "-";
			clock.set(T0);
			for (int i = 0; i < 50; i++) {
				ingest(ev(prefix + i, "PICKED_UP", T0), ev(prefix + i, "LABEL_CREATED", T0.plusSeconds(60))); // + ANOMALY
			}
			clock.set(T0.plus(Duration.ofHours(49))); // + STALLED (frontier is the LABEL_CREATED at T0+60s)
			List<Callable<ExceptionWorker.RunResult>> tasks = new ArrayList<>();
			for (int w = 0; w < 8; w++) {
				tasks.add(worker::runOnce);
			}
			List<ExceptionWorker.RunResult> results = runTogether(tasks);

			assertNoFailures(results);
			assertThat(results.stream().mapToInt(ExceptionWorker.RunResult::evaluated).sum()).as("round %d evaluated once each", round)
				.isEqualTo(50);
			assertThat(results.stream().mapToInt(ExceptionWorker.RunResult::opened).sum()).isEqualTo(100);
			String like = "'" + prefix + "%'";
			assertThat(count("select count(*) from exception_records where tenant_id = :t and shipment_ref like " + like
					+ " and exception_type = 'STALLED'")).isEqualTo(50);
			assertThat(count("select count(*) from exception_records where tenant_id = :t and shipment_ref like " + like
					+ " and exception_type = 'ANOMALY'")).isEqualTo(50);
			assertThat(count("""
					select count(*) from exception_checks c join shipments s on s.tenant_id = c.tenant_id and s.id = c.shipment_id
					 where c.tenant_id = :t and s.shipment_ref like """ + like + " and c.evaluated_event_count = 2 and c.due_at is null"))
				.as("every row processed and parked").isEqualTo(50);
		}
	}

	// ---------------------------------------------------------------- 2. resolution vs worker

	/** 50 shipments, each with an active STALLED E1 and an eligible but blocked E2; rows parked. */
	List<String> blockedEpisodes(String prefix, int n) {
		List<String> refs = new ArrayList<>();
		for (int i = 0; i < n; i++) {
			refs.add(prefix + i);
			ingest(ev(prefix + i, "PICKED_UP", T0));
		}
		clock.set(T0.plus(Duration.ofHours(48)));
		settle(); // E1 opened
		Instant progress = T0.plus(Duration.ofHours(49));
		clock.set(progress);
		refs.forEach(r -> ingest(ev(r, "IN_TRANSIT", progress)));
		settle(); // E1 condition cleared
		clock.set(progress.plus(Duration.ofHours(48)));
		settle(); // E2 eligible, blocked, rows parked
		assertThat(count("select count(*) from exception_records where tenant_id = :t and exception_type = 'STALLED'")).isEqualTo(n);
		return refs;
	}

	@Test
	void resolutionRacingTheWorkerNeverDeadlocksOrLosesTheBlockedEpisode() throws Exception {
		List<String> refs = blockedEpisodes("RW-", 50);
		String e1Key = "T=2026-12-01T08:00:00.000000Z";
		String e2Key = "T=2026-12-03T09:00:00.000000Z";
		for (int i = 0; i < refs.size(); i++) {
			String ref = refs.get(i);
			UUID e1 = record(ref, "STALLED", e1Key);
			if (i % 2 == 0) {
				// Make the row due first, so the worker tends to hold it while the resolution waits.
				new TransactionTemplate(transactionManager).executeWithoutResult(
						s -> queue.enqueue(tenant, new ExceptionCheckQueue.ShipmentKey(shipment(ref), ref), clock.instant()));
			}
			List<Callable<Object>> tasks = List.of(() -> lifecycle.resolve(tenant, e1, actor, "race " + ref), worker::runOnce);
			List<Object> results = runTogether(tasks);
			assertThat((ExceptionWorker.RunResult) results.get(1)).satisfies(r -> assertThat(r.failed()).isZero());
		}
		settle();
		for (String ref : refs) {
			assertThat(jdbc.sql("""
					select detection_key || ':' || status from exception_records
					 where tenant_id = :t and shipment_ref = :r and exception_type = 'STALLED' order by detection_key
					""").param("t", tenant).param("r", ref).query(String.class).list()).as(ref)
				.containsExactly(e1Key + ":RESOLVED", e2Key + ":OPEN");
		}
	}

	@Test
	void resolutionWaitsForAWorkerHoldingTheQueueRowWithoutHoldingTheRecord() throws Exception {
		String ref = blockedEpisodes("RQ-", 1).get(0);
		UUID e1 = record(ref, "STALLED", "T=2026-12-01T08:00:00.000000Z");
		UUID shipmentId = shipment(ref);
		CountDownLatch held = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		// Simulates a worker inside Tx A: holds the queue row lock.
		Future<?> holder = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
			jdbc.sql("select generation from exception_checks where tenant_id = :t and shipment_id = :s for update")
				.param("t", tenant).param("s", shipmentId).query(Long.class).single();
			held.countDown();
			await(release);
		}));
		assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
		Future<ExceptionView> resolution = pool.submit(() -> lifecycle.resolve(tenant, e1, actor, "waits"));

		// While blocked on the queue row, the resolution holds no record lock: the record is still updatable.
		Thread.sleep(300);
		assertThat(resolution.isDone()).as("resolution waits for the queue row").isFalse();
		// NOWAIT fails immediately if anyone holds the record's row lock.
		UUID locked = new TransactionTemplate(transactionManager).execute(s -> jdbc.sql(
				"select id from exception_records where tenant_id = :t and id = :id for update nowait")
			.param("t", tenant).param("id", e1).query(UUID.class).single());
		assertThat(locked).as("record not locked by the waiting resolution").isEqualTo(e1);

		release.countDown();
		holder.get(10, TimeUnit.SECONDS);
		assertThat(resolution.get(10, TimeUnit.SECONDS).status()).isEqualTo("RESOLVED");
		settle();
		assertThat(count("select count(*) from exception_records where tenant_id = :t and shipment_ref = 'RQ-0' and status = 'OPEN'"))
			.as("E2 opened").isEqualTo(1);
	}

	// ---------------------------------------------------------------- 3. acknowledgement vs worker

	@Test
	void acknowledgementRacingConditionClearedMarkingNeverDeadlocks() throws Exception {
		List<String> refs = new ArrayList<>();
		for (int i = 0; i < 50; i++) {
			refs.add("AW-" + i);
			ingest(ev("AW-" + i, "PICKED_UP", T0));
		}
		clock.set(T0.plus(Duration.ofHours(48)));
		settle();
		clock.advance(Duration.ofMinutes(1));
		refs.forEach(r -> ingest(ev(r, "DELIVERED", clock.instant()))); // condition ends; rows due
		for (String ref : refs) {
			UUID id = record(ref, "STALLED", "T=2026-12-01T08:00:00.000000Z");
			List<Callable<Object>> tasks = List.of(() -> lifecycle.acknowledge(tenant, id, actor), worker::runOnce);
			List<Object> results = runTogether(tasks);
			assertThat(((ExceptionWorker.RunResult) results.get(1)).failed()).isZero();
		}
		settle();
		assertThat(count("""
				select count(*) from exception_records where tenant_id = :t and shipment_ref like 'AW-%'
				   and status = 'ACKNOWLEDGED' and acknowledged_by_key_id is not null and condition_cleared_at is not null
				""")).as("both changes applied to every record").isEqualTo(50);
	}

	// ---------------------------------------------------------------- 4. one-active index under a race

	@Test
	void twoConcurrentInsertsOfDifferentStalledEpisodesLeaveExactlyOneActive() throws Exception {
		ingest(ev("ONE", "PICKED_UP", T0));
		UUID shipmentId = shipment("ONE");
		CountDownLatch firstInserted = new CountDownLatch(1);
		CountDownLatch commitFirst = new CountDownLatch(1);
		Future<Boolean> first = pool.submit(() -> new TransactionTemplate(transactionManager).execute(s -> {
			boolean opened = records.openIfAbsent(tenant, shipmentId, "ONE", ExceptionType.STALLED, "T=episode-1", "{}", clock.instant());
			firstInserted.countDown();
			await(commitFirst);
			return opened;
		}));
		assertThat(firstInserted.await(10, TimeUnit.SECONDS)).isTrue();
		Future<Boolean> second = pool.submit(() -> new TransactionTemplate(transactionManager)
			.execute(s -> records.openIfAbsent(tenant, shipmentId, "ONE", ExceptionType.STALLED, "T=episode-2", "{}", clock.instant())));
		Thread.sleep(300);
		assertThat(second.isDone()).as("waits on the uncommitted conflicting index entry").isFalse();
		commitFirst.countDown();
		assertThat(first.get(10, TimeUnit.SECONDS)).isTrue();
		assertThat(second.get(10, TimeUnit.SECONDS)).as("ON CONFLICT DO NOTHING after the first committed").isFalse();
		assertThat(count("select count(*) from exception_records where tenant_id = :t and shipment_ref = 'ONE' and status = 'OPEN'"))
			.isEqualTo(1);
	}

	// ---------------------------------------------------------------- 5. everything at once

	@Test
	void ingestionWorkersResolutionsAndSweepTogetherConvergeToAFreshEvaluation() throws Exception {
		List<String> refs = new ArrayList<>();
		for (int i = 0; i < 20; i++) {
			refs.add("MIX-" + i);
			ingest(ev("MIX-" + i, "PICKED_UP", T0), ev("MIX-" + i, "LABEL_CREATED", T0.plusSeconds(30)));
		}
		clock.set(T0.plus(Duration.ofHours(48)));
		settle();
		Map<String, Long> generationsBefore = generations(refs);

		String[] types = { "IN_TRANSIT", "ARRIVED_AT_FACILITY", "EXCEPTION", "OUT_FOR_DELIVERY", "DELIVERED", "LABEL_CREATED" };
		ConcurrentLinkedQueue<String> conflicts = new ConcurrentLinkedQueue<>();
		List<Callable<Object>> tasks = new ArrayList<>();
		for (int t = 0; t < 2; t++) {
			int seed = t;
			tasks.add(() -> { // ingestion
				Random r = new Random(seed);
				for (int i = 0; i < 30; i++) {
					String ref = refs.get(r.nextInt(refs.size()));
					ingest(ev(ref, types[r.nextInt(types.length)], T0.plus(Duration.ofMinutes(60 + r.nextInt(3000)))));
				}
				return null;
			});
		}
		for (int w = 0; w < 3; w++) {
			tasks.add(() -> { // workers
				List<ExceptionWorker.RunResult> runs = new ArrayList<>();
				for (int i = 0; i < 10; i++) {
					runs.add(worker.runOnce());
				}
				assertNoFailures(runs);
				return null;
			});
		}
		tasks.add(() -> { // resolutions of whatever is active
			for (int i = 0; i < 20; i++) {
				List<UUID> active = jdbc.sql("select id from exception_records where tenant_id = :t and status <> 'RESOLVED' order by id limit 5")
					.param("t", tenant).query(UUID.class).list();
				for (UUID id : active) {
					try {
						lifecycle.resolve(tenant, id, actor, "stress");
					}
					catch (ExceptionStateConflictException e) {
						conflicts.add(id.toString()); // resolved concurrently: expected
					}
				}
			}
			return null;
		});
		tasks.add(() -> { // sweeps
			for (int i = 0; i < 3; i++) {
				reconciliation.sweep(ExceptionRules.RULES_VERSION, tenant);
			}
			return null;
		});

		runTogether(tasks);
		reconciliation.sweep(ExceptionRules.RULES_VERSION, tenant);
		settle();

		// Generations only ever increase.
		Map<String, Long> generationsAfter = generations(refs);
		refs.forEach(ref -> assertThat(generationsAfter.get(ref)).as(ref).isGreaterThan(generationsBefore.get(ref)));

		// Converged: a fresh evaluation of every shipment finds nothing left to open or to mark cleared.
		for (String ref : refs) {
			UUID id = shipment(ref);
			List<IdentifiedEvent> events = eventLog.read(tenant, id).stream().map(e -> new IdentifiedEvent(e.id(), e.event())).toList();
			Evaluation fresh = ExceptionRules.evaluate(events, new TransactionTemplate(transactionManager)
				.execute(s -> records.activeRecords(tenant, id)), clock.instant(), thresholds);
			assertThat(fresh.candidates()).as(ref + " nothing left to open")
				.noneMatch(c -> c.disposition() == Candidate.Disposition.INSERT && !recordedBefore(id, c));
			assertThat(fresh.conditionEnded()).as(ref + " every ended condition already marked").isEmpty();
		}
		assertThat(count("""
				select count(*) from (select shipment_id, exception_type from exception_records
				 where tenant_id = :t and status in ('OPEN','ACKNOWLEDGED') and exception_type in ('STALLED','LATE')
				 group by shipment_id, exception_type having count(*) > 1) x
				""")).as("at most one active STALLED/LATE per shipment").isZero();
	}

	/** An INSERT candidate may legitimately exist if that episode was recorded earlier and resolved. */
	boolean recordedBefore(UUID shipmentId, Candidate c) {
		return jdbc.sql("select count(*) from exception_records where tenant_id = :t and shipment_id = :s and exception_type = :ty and detection_key = :k")
			.param("t", tenant).param("s", shipmentId).param("ty", c.type().name()).param("k", c.detectionKey())
			.query(Integer.class).single() > 0;
	}

	Map<String, Long> generations(List<String> refs) {
		Map<String, Long> out = new HashMap<>();
		refs.forEach(ref -> out.put(ref, queue.find(tenant, shipment(ref)).orElseThrow().generation()));
		return Collections.unmodifiableMap(out);
	}

	static void await(CountDownLatch latch) {
		try {
			latch.await(30, TimeUnit.SECONDS);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

}
