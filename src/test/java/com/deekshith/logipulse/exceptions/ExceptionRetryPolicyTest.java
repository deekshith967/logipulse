package com.deekshith.logipulse.exceptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.event.EventIngestionService;
import com.deekshith.logipulse.event.IngestRequest;
import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue;
import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue.Claim;
import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue.Row;
import com.deekshith.logipulse.exceptions.rules.ExceptionRules;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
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
 * Step 10 (C3): the worker's retry policy against PostgreSQL 17. Failures are injected per shipment ref with a
 * chosen SQLState through the test-only {@code test_worker_failures} table (R__test_controlled_worker_failure):
 * P0001 is a row-specific failure, 53300 an infrastructure failure. Every test first parks all other queue rows
 * (other test classes enqueue too), so the worker only sees this test's shipments.
 */
class ExceptionRetryPolicyTest extends PostgresIntegrationTest {

	static final AtomicInteger KEYS = new AtomicInteger();

	static final Instant T0 = Instant.parse("2026-11-01T08:00:00Z");

	static final String ROW_FAILURE = "P0001";

	static final String INFRA_FAILURE = "53300";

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
	JdbcClient jdbc;

	@Autowired
	PlatformTransactionManager transactionManager;

	UUID tenant;

	@BeforeEach
	void isolate() {
		jdbc.sql("update exception_checks set due_at = null, generation = generation + 1 where due_at is not null").update();
		jdbc.sql("delete from test_worker_failures").update();
		tenant = tenants.create("Retry policy").getId();
		clock.set(T0);
	}

	@AfterEach
	void cleanUp() {
		worker.setBeforeRetryBookkeeping(null);
		jdbc.sql("delete from test_worker_failures").update();
	}

	// ---------------------------------------------------------------- helpers

	static String ev(String ref, String type, Instant at) {
		return "{\"shipmentRef\":\"" + ref + "\",\"eventType\":\"" + type + "\",\"occurredAt\":\"" + at + "\"}";
	}

	void ingest(String... events) {
		String body = "{\"events\":[" + String.join(",", events) + "]}";
		ingestion.ingest(tenant, "retry-" + KEYS.incrementAndGet(), IngestRequest.parse(body.getBytes(StandardCharsets.UTF_8)));
	}

	/** One shipment per ref, each with a single PICKED_UP event (non-terminal: success schedules a deadline). */
	void ingestShipments(List<String> refs) {
		for (int from = 0; from < refs.size(); from += 50) {
			ingest(refs.subList(from, Math.min(refs.size(), from + 50)).stream().map(r -> ev(r, "PICKED_UP", T0)).toArray(String[]::new));
		}
	}

	void failing(String ref, String sqlState) {
		jdbc.sql("insert into test_worker_failures (shipment_ref, sqlstate) values (:r, :s)").param("r", ref).param("s", sqlState).update();
	}

	void healed(String ref) {
		jdbc.sql("delete from test_worker_failures where shipment_ref = :r").param("r", ref).update();
	}

	static List<String> refs(String prefix, int count) {
		List<String> refs = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			refs.add(prefix + i);
		}
		return refs;
	}

	UUID shipment(String ref) {
		return jdbc.sql("select id from shipments where tenant_id = :t and shipment_ref = :r").param("t", tenant).param("r", ref)
			.query(UUID.class).single();
	}

	Row row(String ref) {
		return queue.find(tenant, shipment(ref)).orElseThrow();
	}

	/** Runs cycles, moving the clock to each retry, until the row is parked; returns the parked row. */
	Row driveToParked(String ref) {
		int maxAttempts = properties.getWorker().getMaxAttempts();
		for (int attempt = 1; attempt <= maxAttempts; attempt++) {
			ExceptionWorker.RunResult result = worker.runOnce();
			assertThat(result.failed()).as("attempt %d", attempt).isEqualTo(1);
			Row after = row(ref);
			assertThat(after.attempts()).isEqualTo(attempt);
			if (attempt < maxAttempts) {
				assertThat(result.parked()).isZero();
				assertThat(after.dueAt()).as("backoff after attempt %d", attempt)
					.isEqualTo(clock.instant().plus(ExceptionWorker.backoff(attempt)));
				clock.set(after.dueAt());
			}
			else {
				assertThat(result.parked()).isEqualTo(1);
			}
		}
		return row(ref);
	}

	/** Runs {@code n} failing cycles for a single due row, moving the clock to each retry. */
	void failTimes(String ref, int n) {
		for (int i = 0; i < n; i++) {
			assertThat(worker.runOnce().failed()).isEqualTo(1);
			clock.set(row(ref).dueAt());
		}
	}

	// ---------------------------------------------------------------- 1, 2: no starvation

	@Test
	void onePermanentlyFailingRowDoesNotBlockHealthyRows() {
		failing("RP1-BAD", ROW_FAILURE);
		ingest(ev("RP1-BAD", "PICKED_UP", T0)); // due first
		clock.advance(Duration.ofSeconds(1));
		List<String> healthy = refs("RP1-OK-", 5);
		ingestShipments(healthy);

		ExceptionWorker.RunResult result = worker.runOnce();

		assertThat(result.failed()).isEqualTo(1);
		assertThat(result.evaluated()).isEqualTo(5);
		assertThat(result.aborted()).isFalse();
		healthy.forEach(r -> assertThat(row(r).evaluatedEventCount()).as(r).isEqualTo(1));
		assertThat(row("RP1-BAD").attempts()).isEqualTo(1);
		assertThat(row("RP1-BAD").dueAt()).isEqualTo(clock.instant().plus(Duration.ofMinutes(2)));
	}

	@Test
	void aLargeBlockOfPermanentlyFailingRowsDoesNotBlockHealthyRows() {
		List<String> bad = refs("RP2-BAD-", 150); // more than a whole batch (100), all due before the healthy rows
		bad.forEach(r -> failing(r, ROW_FAILURE));
		ingestShipments(bad);
		clock.advance(Duration.ofSeconds(1));
		List<String> healthy = refs("RP2-OK-", 10);
		ingestShipments(healthy);

		ExceptionWorker.RunResult first = worker.runOnce();
		assertThat(first.failed()).as("the whole batch is used, no abort after 3").isEqualTo(100);
		assertThat(first.aborted()).isFalse();

		ExceptionWorker.RunResult second = worker.runOnce();
		assertThat(second.failed()).isEqualTo(50);
		assertThat(second.evaluated()).isEqualTo(10);
		assertThat(second.aborted()).isFalse();
		healthy.forEach(r -> assertThat(row(r).evaluatedEventCount()).as(r).isEqualTo(1));
		bad.forEach(r -> assertThat(row(r).attempts()).as(r).isEqualTo(1));

		assertThat(worker.runOnce().failed()).as("all failing rows are backing off").isZero();
	}

	// ---------------------------------------------------------------- 3, 4: bounded retries and parking

	@Test
	void aRowIsParkedWhenItReachesMaxAttempts() {
		failing("RP3", ROW_FAILURE);
		ingest(ev("RP3", "PICKED_UP", T0));

		Row parked = driveToParked("RP3");

		assertThat(parked.dueAt()).as("parked").isNull();
		assertThat(parked.attempts()).isEqualTo(5);
		assertThat(parked.lastAttemptAt()).isEqualTo(clock.instant());
		assertThat(parked.lastError()).contains("[P0001]").contains("test-induced worker failure");
		assertThat(parked.evaluatedEventCount()).as("never evaluated").isNull();
		assertThat(clock.instant()).as("2 + 4 + 8 + 16 minutes of backoff").isEqualTo(T0.plus(Duration.ofMinutes(30)));
	}

	@Test
	void aParkedRowIsNotRetriedAutomatically() {
		failing("RP4", ROW_FAILURE);
		ingest(ev("RP4", "PICKED_UP", T0));
		Row parked = driveToParked("RP4");

		for (int day = 1; day <= 3; day++) {
			clock.advance(Duration.ofDays(1));
			assertThat(worker.runOnce().failed()).as("day %d", day).isZero();
		}
		assertThat(row("RP4")).as("untouched").isEqualTo(parked);
	}

	// ---------------------------------------------------------------- 5: recovery

	@Test
	void aNewEventRequeuesAParkedRowWithAFreshBudgetAndItRecovers() {
		failing("RP5", ROW_FAILURE);
		ingest(ev("RP5", "PICKED_UP", T0));
		Row parked = driveToParked("RP5");

		clock.advance(Duration.ofHours(1));
		ingest(ev("RP5", "IN_TRANSIT", clock.instant().minusSeconds(1)));
		Row requeued = row("RP5");
		assertThat(requeued.dueAt()).as("due now").isEqualTo(clock.instant());
		assertThat(requeued.attempts()).as("fresh budget").isZero();
		assertThat(requeued.generation()).isEqualTo(parked.generation() + 1);

		ExceptionWorker.RunResult stillFailing = worker.runOnce();
		assertThat(stillFailing.failed()).isEqualTo(1);
		assertThat(stillFailing.parked()).as("not parked again at once").isZero();
		assertThat(row("RP5").attempts()).isEqualTo(1);

		healed("RP5");
		clock.set(row("RP5").dueAt());
		assertThat(worker.runOnce().evaluated()).isEqualTo(1);
		Row recovered = row("RP5");
		assertThat(recovered.evaluatedEventCount()).isEqualTo(2);
		assertThat(recovered.attempts()).isZero();
		assertThat(recovered.lastError()).isNull();
		assertThat(recovered.dueAt()).as("next deadline scheduled").isAfter(clock.instant());
	}

	@Test
	void aResolutionGivesAParkedRowOneMoreAttemptWithoutResettingItsBudget() {
		failing("RP6", ROW_FAILURE);
		ingest(ev("RP6", "PICKED_UP", T0));
		driveToParked("RP6");

		new TransactionTemplate(transactionManager)
			.executeWithoutResult(s -> queue.enqueue(tenant, new ExceptionCheckQueue.ShipmentKey(shipment("RP6"), "RP6"), clock.instant()));
		assertThat(row("RP6").dueAt()).isEqualTo(clock.instant());
		assertThat(row("RP6").attempts()).isEqualTo(5);

		ExceptionWorker.RunResult result = worker.runOnce();
		assertThat(result.parked()).isEqualTo(1);
		assertThat(row("RP6").dueAt()).isNull();
		assertThat(row("RP6").attempts()).isEqualTo(6);
	}

	// ---------------------------------------------------------------- 6: generation guard

	@Test
	void aNewEventDuringTheFinalFailingAttemptWinsOverParking() {
		failing("RP7", ROW_FAILURE);
		ingest(ev("RP7", "PICKED_UP", T0));
		failTimes("RP7", 4);
		assertThat(row("RP7").attempts()).isEqualTo(4);
		worker.setBeforeRetryBookkeeping(() -> ingest(ev("RP7", "IN_TRANSIT", clock.instant().minusSeconds(1))));

		ExceptionWorker.RunResult result = worker.runOnce();

		assertThat(result.failed()).isEqualTo(1);
		assertThat(result.parked()).as("Tx B saw a newer generation").isZero();
		Row after = row("RP7");
		assertThat(after.dueAt()).as("ingestion's request won").isEqualTo(clock.instant());
		assertThat(after.attempts()).isZero();
	}

	@Test
	void staleParkingAndDeferralBookkeepingIsRejected() {
		ingest(ev("RP8", "PICKED_UP", T0));
		Row before = row("RP8");
		Claim stale = new Claim(tenant, shipment("RP8"), "RP8", before.generation(), 4);
		ingest(ev("RP8", "IN_TRANSIT", T0.plusSeconds(60))); // the generation moves on

		TransactionTemplate tx = new TransactionTemplate(transactionManager);
		Boolean parkWritten = tx.execute(s -> queue.recordFailure(stale, T0, "x", null));
		Boolean deferWritten = tx.execute(s -> queue.deferAfterInfrastructureFailure(stale, T0, "x", T0.plusSeconds(120)));
		assertThat(parkWritten).as("park").isFalse();
		assertThat(deferWritten).as("defer").isFalse();

		Row after = row("RP8");
		assertThat(after.dueAt()).isEqualTo(T0);
		assertThat(after.attempts()).isZero();
		assertThat(after.lastError()).isNull();
		assertThat(after.generation()).isEqualTo(before.generation() + 1);
	}

	// ---------------------------------------------------------------- 7: infrastructure failures

	@Test
	void infrastructureFailuresAbortTheCycleWithoutChargingAttempts() {
		List<String> infra = refs("RI-", 4);
		infra.forEach(r -> failing(r, INFRA_FAILURE));
		ingestShipments(infra);
		clock.advance(Duration.ofSeconds(1));
		ingest(ev("RI-OK", "PICKED_UP", T0));

		ExceptionWorker.RunResult result = worker.runOnce();

		assertThat(result.aborted()).isTrue();
		assertThat(result.failed()).isEqualTo(3);
		assertThat(result.deferred()).isEqualTo(3);
		assertThat(result.evaluated()).isZero();
		List<Row> tried = infra.stream().map(this::row).filter(r -> r.lastError() != null).toList();
		assertThat(tried).hasSize(3).allSatisfy(r -> {
			assertThat(r.attempts()).as("not charged").isZero();
			assertThat(r.dueAt()).as("deferred").isEqualTo(clock.instant().plus(ExceptionWorker.INFRASTRUCTURE_DEFER));
			assertThat(r.lastError()).contains("[53300]");
		});
		assertThat(row("RI-OK").evaluatedEventCount()).as("not reached: the cycle stopped").isNull();

		ExceptionWorker.RunResult next = worker.runOnce();
		assertThat(next.failed()).as("the untried row").isEqualTo(1);
		assertThat(next.evaluated()).as("the healthy row").isEqualTo(1);
		assertThat(next.aborted()).isFalse();

		for (int i = 0; i < 8; i++) {
			clock.advance(ExceptionWorker.INFRASTRUCTURE_DEFER);
			worker.runOnce();
		}
		infra.forEach(r -> {
			assertThat(row(r).attempts()).as("%s: an outage never consumes the budget", r).isZero();
			assertThat(row(r).dueAt()).as("%s: never parked", r).isNotNull();
		});
	}

	// ---------------------------------------------------------------- 8: success resets

	@Test
	void aSuccessfulEvaluationResetsTheFailureState() {
		failing("RP9", ROW_FAILURE);
		ingest(ev("RP9", "PICKED_UP", T0));
		failTimes("RP9", 2);
		assertThat(row("RP9").attempts()).isEqualTo(2);
		assertThat(row("RP9").lastError()).isNotNull();

		healed("RP9");
		assertThat(worker.runOnce().evaluated()).isEqualTo(1);

		Row after = row("RP9");
		assertThat(after.attempts()).isZero();
		assertThat(after.lastError()).isNull();
		assertThat(after.evaluatedEventCount()).isEqualTo(1);
	}

	// ---------------------------------------------------------------- 9: concurrency

	@Test
	void concurrentWorkersChargeEachFailingRowOnceAndEvaluateEachHealthyRowOnce() throws Exception {
		List<String> bad = refs("RC-BAD-", 20);
		List<String> healthy = refs("RC-OK-", 20);
		bad.forEach(r -> failing(r, ROW_FAILURE));
		ingestShipments(bad);
		ingestShipments(healthy);
		Map<String, Long> generations = new HashMap<>();
		bad.forEach(r -> generations.put(r, row(r).generation()));
		healthy.forEach(r -> generations.put(r, row(r).generation()));

		int workers = 4;
		ExecutorService pool = Executors.newFixedThreadPool(workers);
		List<ExceptionWorker.RunResult> results = new ArrayList<>();
		try {
			CountDownLatch ready = new CountDownLatch(workers);
			CountDownLatch go = new CountDownLatch(1);
			List<Future<ExceptionWorker.RunResult>> futures = new ArrayList<>();
			for (int i = 0; i < workers; i++) {
				futures.add(pool.submit(() -> {
					ready.countDown();
					assertThat(go.await(30, TimeUnit.SECONDS)).isTrue();
					return worker.runOnce();
				}));
			}
			assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
			go.countDown();
			for (Future<ExceptionWorker.RunResult> f : futures) {
				results.add(f.get(60, TimeUnit.SECONDS));
			}
		}
		finally {
			pool.shutdownNow();
		}

		assertThat(results).noneMatch(ExceptionWorker.RunResult::aborted);
		assertThat(results.stream().mapToInt(ExceptionWorker.RunResult::evaluated).sum()).isEqualTo(20);
		assertThat(results.stream().mapToInt(ExceptionWorker.RunResult::failed).sum())
			.as("a row can be re-claimed between Tx A's rollback and Tx B; its second bookkeeping is rejected")
			.isGreaterThanOrEqualTo(20);
		healthy.forEach(r -> {
			assertThat(row(r).evaluatedEventCount()).as(r).isEqualTo(1);
			assertThat(row(r).generation()).as("%s: exactly one completion", r).isEqualTo(generations.get(r) + 1);
		});
		bad.forEach(r -> {
			assertThat(row(r).attempts()).as("%s: charged exactly once", r).isEqualTo(1);
			assertThat(row(r).generation()).as("%s: exactly one bookkeeping write", r).isEqualTo(generations.get(r) + 1);
			assertThat(row(r).dueAt()).isEqualTo(T0.plus(Duration.ofMinutes(2)));
		});
	}

	// ---------------------------------------------------------------- 10: reconciliation

	@Test
	void reconciliationLeavesParkedAndBackingOffRowsAlone() {
		failing("RS-PARKED", ROW_FAILURE);
		ingest(ev("RS-PARKED", "PICKED_UP", T0));
		driveToParked("RS-PARKED");
		failing("RS-BACKOFF", ROW_FAILURE);
		ingest(ev("RS-BACKOFF", "PICKED_UP", clock.instant()), ev("RS-OK", "PICKED_UP", clock.instant()));
		ExceptionWorker.RunResult cycle = worker.runOnce();
		assertThat(cycle.failed()).isEqualTo(1);
		assertThat(cycle.evaluated()).isEqualTo(1);
		Row parked = row("RS-PARKED");
		Row backingOff = row("RS-BACKOFF");
		assertThat(backingOff.attempts()).isEqualTo(1);
		clock.advance(Duration.ofMinutes(1)); // still inside RS-BACKOFF's backoff

		// The daily and the startup sweep both run this method (production sweeps every tenant). Since Step 11 a
		// healthy row (RS-OK) is not re-enqueued either; a rules-version bump re-enqueues it, but never the
		// parked or backing-off rows.
		assertThat(reconciliation.sweep(ExceptionRules.RULES_VERSION, tenant)).as("nothing stale").isZero();
		assertThat(reconciliation.sweep(ExceptionRules.RULES_VERSION + 1, tenant)).as("rules bump: only RS-OK").isEqualTo(1);

		// The sweep's write itself is guarded too (a row can start failing between the sweep's read and write).
		Boolean written = new TransactionTemplate(transactionManager).execute(s -> queue.enqueueForReconciliation(tenant,
				new ExceptionCheckQueue.ShipmentKey(shipment("RS-PARKED"), "RS-PARKED"), parked.generation(), clock.instant()));
		assertThat(written).isFalse();

		assertThat(row("RS-PARKED")).as("parked row untouched").isEqualTo(parked);
		assertThat(row("RS-BACKOFF")).as("backoff not cut short").isEqualTo(backingOff);
		assertThat(row("RS-OK").dueAt()).isEqualTo(clock.instant());

		ExceptionWorker.RunResult afterSweep = worker.runOnce();
		assertThat(afterSweep.failed()).as("no retry storm").isZero();
		assertThat(afterSweep.evaluated()).isEqualTo(1);
	}

}
