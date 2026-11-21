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
		assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("1");
	}

	@Test
	void historyTableRecordsV1() {
		List<Map<String, Object>> rows = jdbc
			.sql("select version, description, success from flyway_schema_history where version is not null order by installed_rank")
			.query()
			.listOfRows();
		assertThat(rows).first().satisfies(r -> {
			assertThat(r.get("version")).isEqualTo("1");
			assertThat(r.get("description")).isEqualTo("tenants and api keys");
			assertThat(r.get("success")).isEqualTo(true);
		});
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
		assertThat(constraints).containsExactlyInAnyOrder("pk_api_keys", "fk_api_keys_tenant", "uq_api_keys_hash",
				"ck_api_keys_hash_len", "ck_api_keys_revoked_after_created");
	}

}
