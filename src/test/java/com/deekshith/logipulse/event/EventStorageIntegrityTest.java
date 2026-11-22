package com.deekshith.logipulse.event;

import static com.deekshith.logipulse.common.SqlTime.utc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.deekshith.logipulse.event.EventIngestionService.Outcome;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/** Database-level guarantees: append-only events, composite tenant FKs, and transactional rollback. */
class EventStorageIntegrityTest extends PostgresIntegrationTest {

	@Autowired
	EventIngestionService ingestion;

	@Autowired
	TenantService tenants;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	JsonMapper jsonMapper;

	UUID tenantA;

	UUID tenantB;

	@BeforeEach
	void tenants() {
		tenantA = tenants.create("Integrity A").getId();
		tenantB = tenants.create("Integrity B").getId();
	}

	static IngestRequest request(String... events) {
		return IngestRequest.parse(EventIngestionTest.body(events).getBytes(StandardCharsets.UTF_8));
	}

	UUID ingestOne(UUID tenant, String ref) {
		Outcome o = ingestion.ingest(tenant, "seed-" + ref,
				request(EventIngestionTest.event(ref, "PICKED_UP", "2026-07-01T08:00:00Z", null, "{\"a\":1}")));
		return UUID.fromString(jsonMapper.readTree(o.body()).get("events").get(0).get("eventId").asString());
	}

	@Test
	void eventsCannotBeUpdated() {
		UUID id = ingestOne(tenantA, "SHP-RO-1");

		assertThatThrownBy(() -> jdbc.sql("update events set location = 'X' where id = :id").param("id", id).update())
			.isInstanceOf(DataAccessException.class)
			.hasMessageContaining("events is append-only: UPDATE is not allowed");
		assertThatThrownBy(() -> jdbc.sql("update events set payload = '{}'::jsonb where tenant_id = :t").param("t", tenantA).update())
			.hasMessageContaining("append-only");
	}

	@Test
	void eventsCannotBeDeleted() {
		UUID id = ingestOne(tenantA, "SHP-RO-2");

		assertThatThrownBy(() -> jdbc.sql("delete from events where id = :id").param("id", id).update())
			.isInstanceOf(DataAccessException.class)
			.hasMessageContaining("events is append-only: DELETE is not allowed");
		assertThat(jdbc.sql("select count(*) from events where id = :id").param("id", id).query(Integer.class).single()).isEqualTo(1);
	}

	@Test
	void shipmentsWithEventsCannotBeDeleted() {
		ingestOne(tenantA, "SHP-RO-3");
		assertThatThrownBy(() -> jdbc.sql("delete from shipments where tenant_id = :t and shipment_ref = 'SHP-RO-3'").param("t", tenantA).update())
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void anEventCannotReferenceAnotherTenantsShipmentOrAWrongRef() {
		ingestOne(tenantB, "SHP-B-ONLY");
		UUID bShipment = jdbc.sql("select id from shipments where tenant_id = :t and shipment_ref = 'SHP-B-ONLY'")
			.param("t", tenantB).query(UUID.class).single();

		// Tenant A's event pointing at tenant B's shipment violates the composite FK.
		assertThatThrownBy(() -> insertRaw(tenantA, bShipment, "SHP-B-ONLY")).isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_events_shipment");
		// Right tenant and shipment but a mismatching denormalised ref also violates it.
		assertThatThrownBy(() -> insertRaw(tenantB, bShipment, "SHP-WRONG")).isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_events_shipment");
	}

	private void insertRaw(UUID tenant, UUID shipment, String ref) {
		jdbc.sql("""
				insert into events (id, tenant_id, shipment_id, shipment_ref, event_type, occurred_at, received_at,
				                    location, payload, payload_sha256)
				values (:id, :t, :s, :ref, 'PICKED_UP', :at, :at, null, '{}'::jsonb, :hash)
				""")
			.param("id", UUID.randomUUID())
			.param("t", tenant)
			.param("s", shipment)
			.param("ref", ref)
			.param("at", utc(Instant.parse("2026-07-02T00:00:00Z")))
			.param("hash", CanonicalJson.sha256("{}"))
			.update();
	}

	@Test
	void failureMidBatchRollsBackEverythingAndTheKeyCanBeRetried() {
		String good = EventIngestionTest.event("SHP-RB-NEW", "PICKED_UP", "2026-07-01T08:00:00Z", null, "{\"a\":1}");
		// The test-only trigger (db/testmigration) makes this insert fail inside the transaction.
		String failing = EventIngestionTest.event("SHP-RB-NEW", "IN_TRANSIT", "2026-07-01T09:00:00Z", null, "{\"__test_fail_insert\":true}");

		assertThatThrownBy(() -> ingestion.ingest(tenantA, "rollback-key", request(good, failing)))
			.isInstanceOf(DataAccessException.class)
			.hasMessageContaining("test-induced event insert failure");

		assertThat(jdbc.sql("select count(*) from shipments where tenant_id = :t and shipment_ref = 'SHP-RB-NEW'").param("t", tenantA)
			.query(Integer.class).single()).isZero();
		assertThat(jdbc.sql("select count(*) from events where tenant_id = :t").param("t", tenantA).query(Integer.class).single()).isZero();
		assertThat(jdbc.sql("select count(*) from idempotency_keys where tenant_id = :t").param("t", tenantA).query(Integer.class).single()).isZero();

		// The key was not burned: a corrected retry with the same key succeeds.
		Outcome retry = ingestion.ingest(tenantA, "rollback-key", request(good));
		assertThat(retry.replayed()).isFalse();
		assertThat(jsonMapper.readTree(retry.body()).get("created").asInt()).isEqualTo(1);
	}

	@Test
	void storedPayloadHashesMatchCanonicalPayloadsForEveryRow() {
		ingestion.ingest(tenantA, "hash-scan", request(
				EventIngestionTest.event("SHP-HASH", "PICKED_UP", "2026-07-01T08:00:00Z", null, "{\"z\":[3,1],\"a\":{\"y\":null,\"x\":1.50}}"),
				EventIngestionTest.event("SHP-HASH", "IN_TRANSIT", "2026-07-01T08:00:00Z", "L", "{\"s\":\"caf\\u00e9 \\\"q\\\"\",\"big\":123456789012345678901234567890.10}")));

		jdbc.sql("select payload::text as payload, payload_sha256 from events where tenant_id = :t")
			.param("t", tenantA)
			.query((rs, n) -> {
				String canonical = CanonicalJson.canonicalize(rs.getString("payload"));
				assertThat(rs.getBytes("payload_sha256")).isEqualTo(CanonicalJson.sha256(canonical));
				return canonical;
			})
			.list()
			.forEach(c -> assertThat(CanonicalJson.canonicalize(c)).isEqualTo(c));
	}

}
