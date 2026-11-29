package com.deekshith.logipulse.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Verifies the schema Flyway builds in the Testcontainers database, not the compose one. */
class FlywayMigrationTest extends PostgresIntegrationTest {

	@Autowired
	Flyway flyway;

	@Autowired
	JdbcClient jdbc;

	@Test
	void runsAgainstPostgres17() {
		String version = jdbc.sql("show server_version").query(String.class).single();
		assertThat(version).startsWith("17.");
	}

	@Test
	void allMigrationsAppliedAndNonePending() {
		MigrationInfo[] applied = flyway.info().applied();
		assertThat(applied).isNotEmpty().allSatisfy(m -> assertThat(m.getState()).isEqualTo(MigrationState.SUCCESS));
		assertThat(flyway.info().pending()).isEmpty();
		assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("5");
	}

	@Test
	void historyTableRecordsVersionedMigrationsInOrder() {
		List<Map<String, Object>> rows = jdbc
			.sql("select version, description, success from flyway_schema_history where version is not null order by installed_rank")
			.query()
			.listOfRows();
		assertThat(rows).extracting(r -> r.get("version")).containsExactly("1", "2", "3", "4", "5");
		assertThat(rows).extracting(r -> r.get("description"))
			.containsExactly("tenants and api keys", "shipments events idempotency", "shipment state projection", "exception records",
				"listing indexes");
		assertThat(rows).allSatisfy(r -> assertThat(r.get("success")).isEqualTo(true));
	}

	@Test
	void v5AddsTheListingIndexes() {
		Map<String, String> definitions = new java.util.HashMap<>();
		jdbc.sql("""
				select indexname, indexdef from pg_indexes where schemaname = 'public'
				   and indexname in ('ix_shipments_tenant_created', 'ix_exception_records_tenant_opened', 'ix_exception_records_active_opened')
				""").query(rs -> {
			definitions.put(rs.getString("indexname"), rs.getString("indexdef"));
		});
		assertThat(definitions).containsOnlyKeys("ix_shipments_tenant_created", "ix_exception_records_tenant_opened",
				"ix_exception_records_active_opened");
		assertThat(definitions.get("ix_shipments_tenant_created")).endsWith("ON public.shipments USING btree (tenant_id, created_at)");
		assertThat(definitions.get("ix_exception_records_tenant_opened"))
			.endsWith("ON public.exception_records USING btree (tenant_id, opened_at)");
		assertThat(definitions.get("ix_exception_records_active_opened"))
			.endsWith("ON public.exception_records USING btree (tenant_id, opened_at) WHERE ((status)::text = ANY ((ARRAY['OPEN'::character varying, 'ACKNOWLEDGED'::character varying])::text[]))");
		assertThat(jdbc.sql("select count(*) from pg_indexes where indexname = 'ix_exception_records_listing'").query(Integer.class).single())
			.as("V4 listing index kept").isEqualTo(1);
	}

	@Test
	void v2TablesConstraintsAndTriggersExist() {
		List<String> constraints = jdbc
			.sql("select conname from pg_constraint where conrelid = 'events'::regclass order by 1")
			.query(String.class)
			.list();
		assertThat(constraints).contains("pk_events", "fk_events_shipment", "uq_events_natural", "ck_events_payload_hash_len");

		Boolean nullsNotDistinct = jdbc
			.sql("select i.indnullsnotdistinct from pg_index i join pg_class c on c.oid = i.indexrelid where c.relname = 'uq_events_natural'")
			.query(Boolean.class)
			.single();
		assertThat(nullsNotDistinct).isTrue();

		List<String> triggers = jdbc
			.sql("select tgname from pg_trigger where tgrelid = 'events'::regclass and not tgisinternal order by 1")
			.query(String.class)
			.list();
		assertThat(triggers).contains("trg_events_append_only");

		Integer defaults = jdbc
			.sql("select count(*) from information_schema.columns where table_schema = 'public' and table_name in ('shipments', 'events', 'idempotency_keys') and column_default is not null")
			.query(Integer.class)
			.single();
		assertThat(defaults).as("no DB defaults: ids and timestamps come from the application").isZero();
	}

	@Test
	void v3StateProjectionColumnsAndConstraintsExist() {
		List<Map<String, Object>> columns = jdbc.sql("""
				select column_name, is_nullable from information_schema.columns
				 where table_schema = 'public' and table_name = 'shipments'
				   and column_name in ('state', 'state_since', 'expected_delivery_at', 'ignored_event_count')
				 order by column_name
				""").query().listOfRows();
		assertThat(columns).extracting(c -> c.get("column_name") + ":" + c.get("is_nullable"))
			.containsExactly("expected_delivery_at:YES", "ignored_event_count:NO", "state:NO", "state_since:YES");

		List<String> constraints = jdbc
			.sql("select conname from pg_constraint where conrelid = 'shipments'::regclass order by 1")
			.query(String.class)
			.list();
		assertThat(constraints).contains("ck_shipments_state", "ck_shipments_state_since", "ck_shipments_ignored_count");
	}

	@Test
	void v1TablesAndConstraintsExist() {
		List<String> tables = jdbc
			.sql("select table_name from information_schema.tables where table_schema = 'public' and table_name in ('tenants', 'api_keys') order by 1")
			.query(String.class)
			.list();
		assertThat(tables).containsExactly("api_keys", "tenants");

		List<String> constraints = jdbc
			.sql("select conname from pg_constraint where conrelid = 'api_keys'::regclass order by 1")
			.query(String.class)
			.list();
		// uq_api_keys_tenant_id is added by V4 (tenant-safe actor references); the V1 constraints are unchanged.
		assertThat(constraints).containsExactlyInAnyOrder("pk_api_keys", "fk_api_keys_tenant", "uq_api_keys_hash",
				"ck_api_keys_hash_len", "ck_api_keys_revoked_after_created", "uq_api_keys_tenant_id");
	}

}
