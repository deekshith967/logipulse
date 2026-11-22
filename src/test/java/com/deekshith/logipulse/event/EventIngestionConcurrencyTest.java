package com.deekshith.logipulse.event;

import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.event.EventIngestionService.Outcome;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real concurrent transactions against PostgreSQL: all threads are released at once and each call
 * runs in its own transaction through the transactional service.
 */
class EventIngestionConcurrencyTest extends PostgresIntegrationTest {

	static final int THREADS = 8;

	@Autowired
	EventIngestionService ingestion;

	@Autowired
	TenantService tenants;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	JsonMapper jsonMapper;

	ExecutorService pool;

	UUID tenant;

	@BeforeEach
	void setUp() {
		pool = Executors.newFixedThreadPool(THREADS);
		tenant = tenants.create("Concurrency").getId();
	}

	@AfterEach
	void tearDown() throws InterruptedException {
		pool.shutdownNow();
		assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
	}

	static IngestRequest request(String... events) {
		return IngestRequest.parse(EventIngestionTest.body(events).getBytes(StandardCharsets.UTF_8));
	}

	static String event(String ref, String type, String occurredAt, String payload) {
		return EventIngestionTest.event(ref, type, occurredAt, null, payload);
	}

	/** Runs all tasks with a common start gate and returns each result or thrown exception. */
	List<Object> runConcurrently(List<Callable<Object>> tasks) throws Exception {
		CountDownLatch ready = new CountDownLatch(tasks.size());
		CountDownLatch go = new CountDownLatch(1);
		List<Future<Object>> futures = new ArrayList<>();
		for (Callable<Object> task : tasks) {
			futures.add(pool.submit(() -> {
				ready.countDown();
				go.await();
				try {
					return task.call();
				}
				catch (Exception e) {
					return e;
				}
			}));
		}
		assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
		go.countDown();
		List<Object> results = new ArrayList<>();
		for (Future<Object> f : futures) {
			results.add(f.get(60, TimeUnit.SECONDS));
		}
		return results;
	}

	int count(String sql) {
		return jdbc.sql(sql).param("t", tenant).query(Integer.class).single();
	}

	@Test
	void concurrentRequestsWithTheSameKeyProcessOnce() throws Exception {
		IngestRequest req = request(event("SHP-CONC-KEY", "PICKED_UP", "2026-06-01T08:00:00Z", "{\"n\":1}"));
		List<Callable<Object>> tasks = new ArrayList<>();
		for (int i = 0; i < THREADS; i++) {
			tasks.add(() -> ingestion.ingest(tenant, "same-key", req));
		}

		List<Object> results = runConcurrently(tasks);

		assertThat(results).allSatisfy(r -> assertThat(r).isInstanceOf(Outcome.class));
		List<Outcome> outcomes = results.stream().map(Outcome.class::cast).toList();
		assertThat(outcomes).filteredOn(o -> !o.replayed()).hasSize(1);
		assertThat(outcomes).filteredOn(Outcome::replayed).hasSize(THREADS - 1);
		var first = jsonMapper.readTree(outcomes.get(0).body());
		assertThat(outcomes).allSatisfy(o -> assertThat(jsonMapper.readTree(o.body())).isEqualTo(first));

		assertThat(count("select count(*) from events where tenant_id = :t")).isEqualTo(1);
		assertThat(count("select count(*) from shipments where tenant_id = :t")).isEqualTo(1);
		assertThat(count("select count(*) from idempotency_keys where tenant_id = :t")).isEqualTo(1);
	}

	@Test
	void concurrentRequestsWithTheSameKeyButDifferentBodiesNeverBothSucceed() throws Exception {
		List<Callable<Object>> tasks = new ArrayList<>();
		for (int i = 0; i < THREADS; i++) {
			IngestRequest req = request(event("SHP-CONC-DIFF-" + i, "PICKED_UP", "2026-06-01T08:00:00Z", null));
			tasks.add(() -> ingestion.ingest(tenant, "contested-key", req));
		}

		List<Object> results = runConcurrently(tasks);

		assertThat(results).filteredOn(Outcome.class::isInstance).hasSize(1);
		assertThat(results).filteredOn(IdempotencyConflictException.class::isInstance).hasSize(THREADS - 1);
		assertThat(count("select count(*) from shipments where tenant_id = :t")).isEqualTo(1);
		assertThat(count("select count(*) from events where tenant_id = :t")).isEqualTo(1);
	}

	@Test
	void simultaneousFirstEventsForTheSameShipmentCreateItOnce() throws Exception {
		List<Callable<Object>> tasks = new ArrayList<>();
		for (int i = 0; i < THREADS; i++) {
			IngestRequest req = request(event("SHP-FIRST", "SCANNED", "2026-06-01T08:00:0" + i + "Z", null));
			String key = "first-" + i;
			tasks.add(() -> ingestion.ingest(tenant, key, req));
		}

		List<Object> results = runConcurrently(tasks);

		assertThat(results).allSatisfy(r -> assertThat(r).isInstanceOf(Outcome.class));
		assertThat(count("select count(*) from shipments where tenant_id = :t and shipment_ref = 'SHP-FIRST'")).isEqualTo(1);
		assertThat(count("select count(*) from events where tenant_id = :t and shipment_ref = 'SHP-FIRST'")).isEqualTo(THREADS);
		assertThat(count("select event_count from shipments where tenant_id = :t and shipment_ref = 'SHP-FIRST'")).isEqualTo(THREADS);
		int shipmentsCreated = results.stream()
			.map(o -> jsonMapper.readTree(((Outcome) o).body()).get("shipmentsCreated").asInt())
			.mapToInt(Integer::intValue)
			.sum();
		assertThat(shipmentsCreated).isEqualTo(1);
	}

	@Test
	void simultaneousIdenticalEventsUnderDifferentKeysAreStoredOnce() throws Exception {
		IngestRequest req = request(event("SHP-SAME-EVENT", "DELIVERED", "2026-06-01T08:00:00Z", "{\"sig\":\"x\"}"));
		List<Callable<Object>> tasks = new ArrayList<>();
		for (int i = 0; i < THREADS; i++) {
			String key = "identical-" + i;
			tasks.add(() -> ingestion.ingest(tenant, key, req));
		}

		List<Object> results = runConcurrently(tasks);

		assertThat(results).allSatisfy(r -> assertThat(r).isInstanceOf(Outcome.class));
		int created = results.stream().mapToInt(o -> jsonMapper.readTree(((Outcome) o).body()).get("created").asInt()).sum();
		assertThat(created).isEqualTo(1);
		assertThat(count("select count(*) from events where tenant_id = :t")).isEqualTo(1);
		assertThat(count("select event_count from shipments where tenant_id = :t")).isEqualTo(1);
	}

	@Test
	void batchesTouchingTheSameShipmentsInOppositeOrderDoNotDeadlock() throws Exception {
		List<Callable<Object>> tasks = new ArrayList<>();
		for (int i = 0; i < THREADS; i++) {
			String ts = "2026-06-01T08:00:0" + i + "Z";
			IngestRequest req = i % 2 == 0
					? request(event("SHP-ORDER-A", "SCANNED", ts, null), event("SHP-ORDER-B", "SCANNED", ts, null))
					: request(event("SHP-ORDER-B", "SCANNED", ts, null), event("SHP-ORDER-A", "SCANNED", ts, null));
			String key = "order-" + i;
			tasks.add(() -> ingestion.ingest(tenant, key, req));
		}

		List<Object> results = runConcurrently(tasks);

		assertThat(results).allSatisfy(r -> assertThat(r).isInstanceOf(Outcome.class));
		assertThat(count("select count(*) from shipments where tenant_id = :t")).isEqualTo(2);
		assertThat(count("select sum(event_count)::int from shipments where tenant_id = :t")).isEqualTo(2 * THREADS);
	}

}
