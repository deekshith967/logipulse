package com.deekshith.logipulse.exceptions;

import static com.deekshith.logipulse.common.SqlTime.utc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.deekshith.logipulse.apikey.ApiKeyService;
import com.deekshith.logipulse.event.EventIngestionService;
import com.deekshith.logipulse.event.IngestRequest;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * V4 schema guarantees, checked with raw SQL against PostgreSQL 17 (Phase 2: no worker or API yet).
 * Every constraint is exercised both ways: a valid row is accepted and each violation is rejected by
 * the named constraint.
 */
class ExceptionSchemaTest extends PostgresIntegrationTest {

	static final AtomicInteger KEYS = new AtomicInteger();

	static final Instant OPENED = Instant.parse("2026-10-01T10:00:00Z");

	@Autowired
	TenantService tenants;

	@Autowired
	ApiKeyService apiKeys;

	@Autowired
	EventIngestionService ingestion;

	@Autowired
	JdbcClient jdbc;

	UUID tenant;

	UUID otherTenant;

	UUID shipment;

	UUID actorKey;

	UUID otherTenantKey;

	@BeforeEach
	void fixture() {
		tenant = tenants.create("Schema A").getId();
		otherTenant = tenants.create("Schema B").getId();
		actorKey = apiKeys.issue(tenant, "actor").key().getId();
		otherTenantKey = apiKeys.issue(otherTenant, "other").key().getId();
		String body = "{\"events\":[{\"shipmentRef\":\"X-1\",\"eventType\":\"PICKED_UP\",\"occurredAt\":\"2026-10-01T08:00:00Z\"}]}";
		ingestion.ingest(tenant, "schema-" + KEYS.incrementAndGet(), IngestRequest.parse(body.getBytes(StandardCharsets.UTF_8)));
		ingestion.ingest(otherTenant, "schema-" + KEYS.incrementAndGet(), IngestRequest.parse(body.getBytes(StandardCharsets.UTF_8)));
		shipment = jdbc.sql("select id from shipments where tenant_id = :t and shipment_ref = 'X-1'").param("t", tenant)
			.query(UUID.class).single();
		// Since Phase 3 ingestion enqueues the shipment. These raw-table tests start without a queue row.
		assertThat(jdbc.sql("delete from exception_checks where tenant_id = :t and shipment_id = :s")
			.param("t", tenant).param("s", shipment).update()).as("ingestion created the queue row").isEqualTo(1);
	}

	/** A fluent row builder for exception_records; defaults are a valid OPEN STALLED record. */
	class Rec {

		final Map<String, Object> v = new java.util.LinkedHashMap<>();

		Rec() {
			v.put("id", UUID.randomUUID());
			v.put("tenant_id", tenant);
			v.put("shipment_id", shipment);
			v.put("shipment_ref", "X-1");
			v.put("exception_type", "STALLED");
			v.put("detection_key", "T=2026-10-01T08:00:00.000000Z");
			v.put("details", "{}");
			v.put("status", "OPEN");
			v.put("opened_at", utc(OPENED));
			v.put("acknowledged_at", null);
			v.put("acknowledged_by_key_id", null);
			v.put("resolved_at", null);
			v.put("resolved_by_key_id", null);
			v.put("resolution_note", null);
			v.put("condition_cleared_at", null);
		}

		Rec set(String column, Object value) {
			v.put(column, value instanceof Instant i ? utc(i) : value);
			return this;
		}

		Rec acknowledged(Instant at, UUID by) {
			return set("status", "ACKNOWLEDGED").set("acknowledged_at", at).set("acknowledged_by_key_id", by);
		}

		Rec resolved(Instant at, UUID by, String note) {
			return set("status", "RESOLVED").set("resolved_at", at).set("resolved_by_key_id", by).set("resolution_note", note);
		}

		void insert() {
			jdbc.sql("""
					insert into exception_records (id, tenant_id, shipment_id, shipment_ref, exception_type, detection_key,
					    details, status, opened_at, acknowledged_at, acknowledged_by_key_id, resolved_at, resolved_by_key_id,
					    resolution_note, condition_cleared_at)
					values (:id, :tenant_id, :shipment_id, :shipment_ref, :exception_type, :detection_key,
					    cast(:details as jsonb), :status, :opened_at, cast(:acknowledged_at as timestamptz),
					    cast(:acknowledged_by_key_id as uuid), cast(:resolved_at as timestamptz), cast(:resolved_by_key_id as uuid),
					    cast(:resolution_note as varchar), cast(:condition_cleared_at as timestamptz))
					""").params(v).update();
		}

	}

	Rec rec() {
		return new Rec();
	}

	static void rejectedBy(Runnable insert, String constraint) {
		assertThatThrownBy(insert::run).isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining(constraint);
	}

	/** For rows that genuinely violate several checks: PostgreSQL reports one of them, any is correct. */
	static void rejectedByAny(Runnable insert, String... constraints) {
		assertThatThrownBy(insert::run).isInstanceOf(DataIntegrityViolationException.class)
			.satisfies(e -> assertThat(e.getMessage()).containsAnyOf(constraints));
	}

	// ---------------------------------------------------------------- lifecycle and actors

	@Test
	void validRowsForEveryLifecycleStateAreAccepted() {
		Instant ack = OPENED.plusSeconds(60);
		Instant res = OPENED.plusSeconds(120);
		// One active record per STALLED/LATE slot: OPEN STALLED and ACKNOWLEDGED LATE.
		assertThatCode(() -> rec().set("detection_key", "T=open").insert()).doesNotThrowAnyException();
		assertThatCode(() -> rec().set("exception_type", "LATE").set("detection_key", "ETA=ack").acknowledged(ack, actorKey).insert())
			.doesNotThrowAnyException();
		// Resolved directly from OPEN (no acknowledgement) and after acknowledgement; resolved rows hold no slot.
		assertThatCode(() -> rec().set("detection_key", "T=res-direct").resolved(res, actorKey, "fixed").insert())
			.doesNotThrowAnyException();
		assertThatCode(() -> rec().set("detection_key", "T=res-acked").acknowledged(ack, actorKey).resolved(res, actorKey, "fixed")
			.insert()).doesNotThrowAnyException();
		assertThatCode(() -> rec().set("exception_type", "ANOMALY").set("detection_key", "EVENT=" + UUID.randomUUID())
			.set("condition_cleared_at", res).insert()).doesNotThrowAnyException();
	}

	@Test
	void acknowledgementRequiresTimeAndActorTogether() {
		Instant ack = OPENED.plusSeconds(60);
		rejectedBy(() -> rec().set("status", "ACKNOWLEDGED").insert(), "ck_exception_lifecycle");
		rejectedBy(() -> rec().set("status", "ACKNOWLEDGED").set("acknowledged_at", ack).insert(), "ck_exception_ack_pair");
		rejectedBy(() -> rec().set("status", "ACKNOWLEDGED").set("acknowledged_by_key_id", actorKey).insert(), "ck_exception_ack_pair");
		rejectedBy(() -> rec().acknowledged(ack, actorKey).set("status", "OPEN").insert(), "ck_exception_lifecycle");
	}

	@Test
	void resolutionRequiresTimeActorAndNonBlankNote() {
		Instant res = OPENED.plusSeconds(120);
		rejectedBy(() -> rec().set("status", "RESOLVED").insert(), "ck_exception_lifecycle");
		rejectedBy(() -> rec().resolved(res, null, "note").insert(), "ck_exception_resolve_triple");
		rejectedBy(() -> rec().resolved(res, actorKey, null).insert(), "ck_exception_resolve_triple");
		// RESOLVED without resolved_at violates both the triple and the lifecycle check.
		rejectedByAny(() -> rec().resolved(null, actorKey, "note").set("status", "RESOLVED").insert(), "ck_exception_resolve_triple",
				"ck_exception_lifecycle");
		rejectedBy(() -> rec().resolved(res, actorKey, "   ").insert(), "ck_exception_note_not_blank");
		rejectedBy(() -> rec().resolved(res, actorKey, "note").set("status", "ACKNOWLEDGED")
			.set("acknowledged_at", OPENED).set("acknowledged_by_key_id", actorKey).insert(), "ck_exception_lifecycle");
		rejectedBy(() -> rec().resolved(res, actorKey, "note").set("status", "OPEN").insert(), "ck_exception_lifecycle");
	}

	@Test
	void timestampsMustBeOrdered() {
		rejectedBy(() -> rec().acknowledged(OPENED.minusSeconds(1), actorKey).insert(), "ck_exception_times");
		rejectedBy(() -> rec().resolved(OPENED.minusSeconds(1), actorKey, "n").insert(), "ck_exception_times");
		rejectedBy(() -> rec().acknowledged(OPENED.plusSeconds(60), actorKey).resolved(OPENED.plusSeconds(30), actorKey, "n").insert(),
				"ck_exception_times");
		rejectedBy(() -> rec().set("condition_cleared_at", OPENED.minusSeconds(1)).insert(), "ck_exception_times");
	}

	@Test
	void actorsMustBeApiKeysOfTheSameTenant() {
		Instant ack = OPENED.plusSeconds(60);
		rejectedBy(() -> rec().acknowledged(ack, otherTenantKey).insert(), "fk_exception_ack_actor");
		rejectedBy(() -> rec().resolved(ack, otherTenantKey, "n").insert(), "fk_exception_resolve_actor");
		rejectedBy(() -> rec().acknowledged(ack, UUID.randomUUID()).insert(), "fk_exception_ack_actor");
	}

	@Test
	void revokedActorKeysRemainValidHistoricalReferencesAndCannotBeDeleted() {
		UUID id = UUID.randomUUID();
		rec().set("id", id).acknowledged(OPENED.plusSeconds(60), actorKey).insert();
		apiKeys.issue(tenant, "spare"); // the last active key cannot be revoked
		apiKeys.revoke(tenant, actorKey);

		UUID storedActor = jdbc.sql("select acknowledged_by_key_id from exception_records where id = :id").param("id", id)
			.query(UUID.class).single();
		assertThat(storedActor).isEqualTo(actorKey);
		// A revoked key can still be referenced by new history (e.g. it acted before revocation took effect).
		assertThatCode(() -> rec().set("detection_key", "T=later").resolved(OPENED.plusSeconds(90), actorKey, "n").insert())
			.doesNotThrowAnyException();
		assertThatThrownBy(() -> jdbc.sql("delete from api_keys where id = :id").param("id", actorKey).update())
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_exception_ack_actor");
	}

	// ---------------------------------------------------------------- identity and duplicates

	@Test
	void anEpisodeCanBeRecordedOnlyOnceEvenAfterResolution() {
		rec().resolved(OPENED.plusSeconds(60), actorKey, "done").insert();
		rejectedBy(() -> rec().insert(), "uq_exception_records_episode");
		rejectedBy(() -> rec().resolved(OPENED.plusSeconds(60), actorKey, "again").insert(), "uq_exception_records_episode");
	}

	@Test
	void atMostOneActiveStalledAndOneActiveLatePerShipment() {
		rec().set("detection_key", "T=2026-10-01T08:00:00.000000Z").insert();
		rejectedBy(() -> rec().set("detection_key", "T=2026-10-02T08:00:00.000000Z").insert(), "uq_exception_records_one_active");
		rejectedBy(() -> rec().set("detection_key", "T=2026-10-03T08:00:00.000000Z").acknowledged(OPENED.plusSeconds(1), actorKey)
			.insert(), "uq_exception_records_one_active");
		// A resolved one does not occupy the active slot.
		assertThatCode(() -> rec().set("detection_key", "T=2026-10-04T08:00:00.000000Z").resolved(OPENED.plusSeconds(1), actorKey, "n")
			.insert()).doesNotThrowAnyException();
		// LATE has its own slot.
		rec().set("exception_type", "LATE").set("detection_key", "ETA=2026-10-01T12:00:00.000000Z").insert();
		rejectedBy(() -> rec().set("exception_type", "LATE").set("detection_key", "ETA=2026-10-02T12:00:00.000000Z").insert(),
				"uq_exception_records_one_active");
	}

	@Test
	void resolvingTheActiveRecordFreesTheSlotForTheNextEpisode() {
		UUID first = UUID.randomUUID();
		rec().set("id", first).insert();
		rejectedBy(() -> rec().set("detection_key", "T=2026-10-02T08:00:00.000000Z").insert(), "uq_exception_records_one_active");
		jdbc.sql("""
				update exception_records set status = 'RESOLVED', resolved_at = :at, resolved_by_key_id = :by, resolution_note = 'ok'
				 where tenant_id = :t and id = :id
				""").param("at", utc(OPENED.plusSeconds(60))).param("by", actorKey).param("t", tenant).param("id", first).update();
		assertThatCode(() -> rec().set("detection_key", "T=2026-10-02T08:00:00.000000Z").insert()).doesNotThrowAnyException();
	}

	@Test
	void anomaliesAreNotLimitedToOneActivePerShipment() {
		for (int i = 0; i < 3; i++) {
			UUID event = UUID.randomUUID();
			assertThatCode(() -> rec().set("exception_type", "ANOMALY").set("detection_key", "EVENT=" + event).insert())
				.doesNotThrowAnyException();
		}
		assertThat(jdbc.sql("select count(*) from exception_records where tenant_id = :t and exception_type = 'ANOMALY' and status = 'OPEN'")
			.param("t", tenant).query(Integer.class).single()).isEqualTo(3);
	}

	@Test
	void sameDetectionKeyIsIndependentAcrossTypesShipmentsAndTenants() {
		rec().set("exception_type", "LATE").set("detection_key", "K").insert();
		assertThatCode(() -> rec().set("exception_type", "ANOMALY").set("detection_key", "K").insert()).doesNotThrowAnyException();
		UUID otherShipment = jdbc.sql("select id from shipments where tenant_id = :t and shipment_ref = 'X-1'").param("t", otherTenant)
			.query(UUID.class).single();
		assertThatCode(() -> rec().set("tenant_id", otherTenant).set("shipment_id", otherShipment).set("exception_type", "LATE")
			.set("detection_key", "K").insert()).doesNotThrowAnyException();
	}

	@Test
	void recordsCannotPointAtAnotherTenantsShipmentOrAWrongRef() {
		UUID otherShipment = jdbc.sql("select id from shipments where tenant_id = :t and shipment_ref = 'X-1'").param("t", otherTenant)
			.query(UUID.class).single();
		rejectedBy(() -> rec().set("shipment_id", otherShipment).insert(), "fk_exception_records_shipment");
		rejectedBy(() -> rec().set("shipment_ref", "X-WRONG").insert(), "fk_exception_records_shipment");
	}

	@Test
	void typeStatusKeyAndDetailsAreChecked() {
		rejectedBy(() -> rec().set("exception_type", "CANCELLED").insert(), "ck_exception_type");
		// An unknown status violates both the status list and the lifecycle check (which enumerates the statuses).
		rejectedByAny(() -> rec().set("status", "CLOSED").insert(), "ck_exception_status", "ck_exception_lifecycle");
		rejectedBy(() -> rec().set("detection_key", "  ").insert(), "ck_exception_detection_key_not_blank");
		rejectedBy(() -> rec().set("details", "[1]").insert(), "ck_exception_details_is_object");
		rejectedBy(() -> rec().set("opened_at", null).insert(), "opened_at");
	}

	// ---------------------------------------------------------------- exception_checks

	void insertCheck(UUID shipmentId, String ref, Instant due, long generation, int attempts, Integer evaluatedCount,
			Integer rulesVersion, Instant evaluatedAt) {
		jdbc.sql("""
				insert into exception_checks (tenant_id, shipment_id, shipment_ref, due_at, generation, attempts,
				    evaluated_event_count, evaluated_rules_version, evaluated_at)
				values (:t, :s, :ref, cast(:due as timestamptz), :gen, :attempts, cast(:cnt as integer), cast(:ver as integer),
				    cast(:at as timestamptz))
				""")
			.param("t", tenant).param("s", shipmentId).param("ref", ref).param("due", utc(due)).param("gen", generation)
			.param("attempts", attempts).param("cnt", evaluatedCount).param("ver", rulesVersion).param("at", utc(evaluatedAt))
			.update();
	}

	@Test
	void queueRowsAreOnePerShipmentAndMayBeParked() {
		insertCheck(shipment, "X-1", null, 1, 0, null, null, null); // parked, never evaluated
		assertThatThrownBy(() -> insertCheck(shipment, "X-1", OPENED, 2, 0, null, null, null))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("pk_exception_checks");
		jdbc.sql("update exception_checks set due_at = :due, generation = generation + 1 where tenant_id = :t and shipment_id = :s")
			.param("due", utc(OPENED)).param("t", tenant).param("s", shipment).update();
		assertThat(jdbc.sql("select generation from exception_checks where tenant_id = :t and shipment_id = :s")
			.param("t", tenant).param("s", shipment).query(Long.class).single()).isEqualTo(2L);
	}

	@Test
	void queueConstraintsAreEnforced() {
		rejectedBy(() -> insertCheck(shipment, "X-1", OPENED, 0, 0, null, null, null), "ck_exception_checks_generation");
		rejectedBy(() -> insertCheck(shipment, "X-1", OPENED, 1, -1, null, null, null), "ck_exception_checks_attempts");
		rejectedBy(() -> insertCheck(shipment, "X-1", OPENED, 1, 0, 3, null, OPENED), "ck_exception_checks_watermark");
		rejectedBy(() -> insertCheck(shipment, "X-1", OPENED, 1, 0, 3, 1, null), "ck_exception_checks_watermark");
		rejectedBy(() -> insertCheck(shipment, "X-1", OPENED, 1, 0, -1, 1, OPENED), "ck_exception_checks_watermark");
		rejectedBy(() -> insertCheck(shipment, "X-1", OPENED, 1, 0, 1, 0, OPENED), "ck_exception_checks_watermark");
		rejectedBy(() -> insertCheck(shipment, "X-WRONG", OPENED, 1, 0, null, null, null), "fk_exception_checks_shipment");
		assertThatCode(() -> insertCheck(shipment, "X-1", OPENED, 1, 0, 1, 1, OPENED)).doesNotThrowAnyException();
	}

	// ---------------------------------------------------------------- structure

	@Test
	void indexesAndNoDefaults() {
		Map<String, String> indexes = new java.util.HashMap<>();
		jdbc.sql("select indexname, indexdef from pg_indexes where tablename in ('exception_records', 'exception_checks', 'api_keys')")
			.query(rs -> {
				indexes.put(rs.getString("indexname"), rs.getString("indexdef"));
			});
		assertThat(indexes.get("uq_exception_records_one_active")).contains("UNIQUE")
			.contains("(tenant_id, shipment_id, exception_type)")
			.contains("'OPEN'").contains("'ACKNOWLEDGED'").contains("'STALLED'").contains("'LATE'");
		assertThat(indexes.get("ix_exception_checks_due")).contains("(due_at, tenant_id, shipment_id)").contains("due_at IS NOT NULL");
		assertThat(indexes).containsKeys("ix_exception_records_listing", "uq_exception_records_episode", "uq_api_keys_tenant_id",
				"pk_exception_checks");

		List<String> withDefaults = jdbc.sql("""
				select table_name || '.' || column_name from information_schema.columns
				 where table_schema = 'public' and table_name in ('exception_records', 'exception_checks')
				   and column_default is not null
				""").query(String.class).list();
		assertThat(withDefaults).as("no DB defaults").isEmpty();
	}

}
