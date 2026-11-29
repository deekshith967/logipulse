package com.deekshith.logipulse.exceptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.event.EventIngestionService;
import com.deekshith.logipulse.event.IngestRequest;
import com.deekshith.logipulse.exceptions.ExceptionWorker.DrainResult;
import com.deekshith.logipulse.exceptions.ExceptionWorker.StopReason;
import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue;
import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue.Row;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Step 11 (C2): one worker invocation drains due work in consecutive batches until nothing is due, its time
 * budget has elapsed, infrastructure failures abort a batch, or a stop is requested. The budget is driven by a
 * fake monotonic ticker (no sleeps); failures are injected through the test-only {@code test_worker_failures}
 * table (P0001 row-specific, 53300 infrastructure).
 */
class ExceptionDrainTest extends PostgresIntegrationTest {

	static final AtomicInteger KEYS = new AtomicInteger();

	static final Instant T0 = Instant.parse("2026-11-15T08:00:00Z");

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

	UUID tenant;

	Duration originalBudget;

	@BeforeEach
	void isolate() {
		jdbc.sql("update exception_checks set due_at = null, generation = generation + 1 where due_at is not null").update();
		jdbc.sql("delete from test_worker_failures").update();
		tenant = tenants.create("Drain").getId();
		clock.set(T0);
		originalBudget = properties.getWorker().getMaxRunDuration();
	}

	@AfterEach
	void cleanUp() {
		worker.setTicker(null);
		properties.getWorker().setMaxRunDuration(originalBudget);
		jdbc.sql("delete from test_worker_failures").update();
	}

	// ---------------------------------------------------------------- helpers

	static String ev(String ref) {
		return "{\"shipmentRef\":\"" + ref + "\",\"eventType\":\"PICKED_UP\",\"occurredAt\":\"" + T0 + "\"}";
	}

	void ingestShipments(List<String> refs) {
		for (int from = 0; from < refs.size(); from += 50) {
			String body = "{\"events\":[" + String.join(",", refs.subList(from, Math.min(refs.size(), from + 50)).stream()
				.map(ExceptionDrainTest::ev).toList()) + "]}";
			ingestion.ingest(tenant, "drain-" + KEYS.incrementAndGet(), IngestRequest.parse(body.getBytes(StandardCharsets.UTF_8)));
		}
	}

	static List<String> refs(String prefix, int count) {
		List<String> refs = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			refs.add(prefix + i);
		}
		return refs;
	}

	void failing(List<String> refs, String sqlState) {
		refs.forEach(r -> jdbc.sql("insert into test_worker_failures (shipment_ref, sqlstate) values (:r, :s)").param("r", r)
			.param("s", sqlState).update());
	}

	Row row(String ref) {
		UUID id = jdbc.sql("select id from shipments where tenant_id = :t and shipment_ref = :r").param("t", tenant).param("r", ref)
			.query(UUID.class).single();
		return queue.find(tenant, id).orElseThrow();
	}

	int evaluatedCount(String prefix) {
		return jdbc.sql("""
				select count(*) from exception_checks c join shipments s on s.tenant_id = c.tenant_id and s.id = c.shipment_id
				 where c.tenant_id = :t and s.shipment_ref like :p and c.evaluated_event_count is not null
				""").param("t", tenant).param("p", prefix + "%").query(Integer.class).single();
	}

	int dueCount(String prefix) {
		return jdbc.sql("""
				select count(*) from exception_checks c join shipments s on s.tenant_id = c.tenant_id and s.id = c.shipment_id
				 where c.tenant_id = :t and s.shipment_ref like :p and c.due_at <= :now
				""").param("t", tenant).param("p", prefix + "%").param("now", java.time.OffsetDateTime.ofInstant(clock.instant(),
				java.time.ZoneOffset.UTC)).query(Integer.class).single();
	}

	/** A fake monotonic ticker: the n-th reading returns n seconds (the drain's start is reading 0). */
	static AtomicLong secondsTicker(ExceptionWorker worker, Runnable onEachRead) {
		AtomicLong reads = new AtomicLong();
		worker.setTicker(() -> {
			onEachRead.run();
			return Duration.ofSeconds(reads.getAndIncrement()).toNanos();
		});
		return reads;
	}

	// ---------------------------------------------------------------- draining

	@Test
	void oneInvocationDrainsMoreThanOneBatch() {
		List<String> refs = refs("D1-", 250);
		ingestShipments(refs);

		DrainResult result = worker.drain(() -> false);

		assertThat(result.stopReason()).isEqualTo(StopReason.NO_WORK);
		assertThat(result.batches()).as("100 + 100 + 50").isEqualTo(3);
		assertThat(result.evaluated()).isEqualTo(250);
		assertThat(result.failed()).isZero();
		assertThat(evaluatedCount("D1-")).isEqualTo(250);
		assertThat(dueCount("D1-")).isZero();
	}

	@Test
	void anInvocationReturnsAtOnceWhenNothingIsDue() {
		DrainResult empty = worker.drain(() -> false);
		assertThat(empty).isEqualTo(new DrainResult(1, 0, 0, 0, 0, 0, 0, 0, StopReason.NO_WORK));

		ingestShipments(refs("D2-", 3));
		assertThat(worker.drain(() -> false).evaluated()).isEqualTo(3);
		assertThat(worker.drain(() -> false)).as("drained: nothing left").isEqualTo(new DrainResult(1, 0, 0, 0, 0, 0, 0, 0, StopReason.NO_WORK));
	}

	@Test
	void anInvocationStopsWhenItsTimeBudgetHasElapsed() {
		ingestShipments(refs("D3-", 250));
		properties.getWorker().setMaxRunDuration(Duration.ofSeconds(10));
		secondsTicker(worker, () -> {
		}); // reading 0 = start; the check before the k-th claim reads k seconds

		DrainResult result = worker.drain(() -> false);

		assertThat(result.stopReason()).isEqualTo(StopReason.BUDGET);
		assertThat(result.evaluated()).as("claims at 1..9 s; the check at 10 s stops").isEqualTo(9);
		assertThat(evaluatedCount("D3-")).as("every started evaluation committed").isEqualTo(9);
		assertThat(dueCount("D3-")).as("the rest is left for the next invocation").isEqualTo(241);
	}

	@Test
	void concurrentInvocationsEvaluateEveryRowExactlyOnce() throws Exception {
		List<String> refs = refs("D4-", 200);
		ingestShipments(refs);
		Map<String, Long> generations = new HashMap<>();
		refs.forEach(r -> generations.put(r, row(r).generation()));

		int workers = 4;
		ExecutorService pool = Executors.newFixedThreadPool(workers);
		List<DrainResult> results = new ArrayList<>();
		try {
			CountDownLatch ready = new CountDownLatch(workers);
			CountDownLatch go = new CountDownLatch(1);
			List<Future<DrainResult>> futures = new ArrayList<>();
			for (int i = 0; i < workers; i++) {
				futures.add(pool.submit(() -> {
					ready.countDown();
					assertThat(go.await(30, TimeUnit.SECONDS)).isTrue();
					return worker.drain(() -> false);
				}));
			}
			assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
			go.countDown();
			for (Future<DrainResult> f : futures) {
				results.add(f.get(120, TimeUnit.SECONDS));
			}
		}
		finally {
			pool.shutdownNow();
		}

		assertThat(results).allSatisfy(r -> assertThat(r.stopReason()).isEqualTo(StopReason.NO_WORK));
		assertThat(results.stream().mapToInt(DrainResult::evaluated).sum()).isEqualTo(200);
		refs.forEach(r -> {
			assertThat(row(r).evaluatedEventCount()).as(r).isEqualTo(1);
			assertThat(row(r).generation()).as("%s: exactly one completion", r).isEqualTo(generations.get(r) + 1);
		});
	}

	// ---------------------------------------------------------------- failures

	@Test
	void infrastructureFailuresStopTheInvocation() {
		List<String> infra = refs("D5-INFRA-", 4);
		failing(infra, "53300");
		ingestShipments(infra);
		clock.advance(Duration.ofSeconds(1));
		ingestShipments(refs("D5-OK-", 150));

		DrainResult result = worker.drain(() -> false);

		assertThat(result.stopReason()).isEqualTo(StopReason.ABORTED);
		assertThat(result.batches()).isEqualTo(1);
		assertThat(result.failed()).isEqualTo(3);
		assertThat(result.deferred()).isEqualTo(3);
		assertThat(evaluatedCount("D5-OK-")).as("healthy rows wait for the next invocation").isZero();
	}

	@Test
	void rowSpecificFailuresDoNotStopTheInvocation() {
		List<String> bad = refs("D6-BAD-", 150);
		failing(bad, "P0001");
		ingestShipments(bad);
		clock.advance(Duration.ofSeconds(1));
		ingestShipments(refs("D6-OK-", 20));

		DrainResult result = worker.drain(() -> false);

		assertThat(result.stopReason()).isEqualTo(StopReason.NO_WORK);
		assertThat(result.batches()).isEqualTo(2);
		assertThat(result.failed()).isEqualTo(150);
		assertThat(result.evaluated()).isEqualTo(20);
		assertThat(evaluatedCount("D6-OK-")).isEqualTo(20);
	}

	// ---------------------------------------------------------------- shutdown and overlap

	@Test
	void aStopRequestEndsTheInvocationAfterTheRowInProgress() {
		ingestShipments(refs("D7-", 10));
		AtomicBoolean stop = new AtomicBoolean();
		AtomicLong reads = new AtomicLong();
		worker.setTicker(() -> {
			if (reads.incrementAndGet() == 4) {
				stop.set(true); // during the check before the 3rd claim: that claim still runs
			}
			return 0L;
		});

		DrainResult result = worker.drain(stop::get);

		assertThat(result.stopReason()).isEqualTo(StopReason.STOPPED);
		assertThat(result.evaluated()).isEqualTo(3);
		assertThat(evaluatedCount("D7-")).as("committed, not interrupted").isEqualTo(3);
		assertThat(dueCount("D7-")).isEqualTo(7);
	}

	@Test
	void anInterruptedThreadClaimsNothing() {
		ingestShipments(refs("D8-", 2));
		Thread.currentThread().interrupt();
		DrainResult result;
		try {
			result = worker.drain(() -> false);
		}
		finally {
			Thread.interrupted(); // clear the flag for the rest of the suite
		}
		assertThat(result.stopReason()).isEqualTo(StopReason.STOPPED);
		assertThat(result.evaluated()).isZero();
		assertThat(dueCount("D8-")).isEqualTo(2);
	}

	@Test
	void theSchedulerRefusesAnOverlappingInvocationAndStopsOnContextClose() {
		ingestShipments(refs("D9-", 5));
		var scheduler = new ExceptionSchedulingConfiguration.ExceptionScheduler(worker, reconciliation, properties);
		AtomicInteger evaluatedDuringNestedCall = new AtomicInteger(-1);
		AtomicBoolean first = new AtomicBoolean(true);
		worker.setTicker(() -> {
			if (first.getAndSet(false)) {
				scheduler.runWorker(); // a second invocation while the first one runs: refused
				evaluatedDuringNestedCall.set(evaluatedCount("D9-"));
			}
			return 0L;
		});

		scheduler.runWorker();

		assertThat(evaluatedDuringNestedCall).as("the nested invocation did nothing").hasValue(0);
		assertThat(evaluatedCount("D9-")).as("the first invocation drained everything").isEqualTo(5);

		ingestShipments(refs("D9-LATE-", 2));
		scheduler.onContextClosed();
		scheduler.runWorker();
		assertThat(dueCount("D9-LATE-")).as("no invocation after the context started closing").isEqualTo(2);
	}

}
