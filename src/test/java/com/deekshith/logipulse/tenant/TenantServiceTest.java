package com.deekshith.logipulse.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.deekshith.logipulse.support.MutableClock;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

class TenantServiceTest extends PostgresIntegrationTest {

	@Autowired
	TenantService tenants;

	@Autowired
	JdbcClient jdbc;

	@Test
	void createPersistsAppGeneratedIdAndClockTimestamp() {
		Instant now = Instant.parse("2026-03-04T05:06:07.123456Z");
		clock.set(now);

		Tenant created = tenants.create("  Acme Logistics  ");

		assertThat(created.getId()).isNotNull();
		assertThat(created.getName()).isEqualTo("Acme Logistics");
		assertThat(created.getCreatedAt()).isEqualTo(now);

		String name = jdbc.sql("select name from tenants where id = :id").param("id", created.getId()).query(String.class).single();
		OffsetDateTime createdAt = jdbc.sql("select created_at from tenants where id = :id")
			.param("id", created.getId())
			.query(OffsetDateTime.class)
			.single();
		assertThat(name).isEqualTo("Acme Logistics");
		assertThat(createdAt.toInstant()).isEqualTo(now);
	}

	@Test
	void getReturnsTheStoredTenant() {
		Tenant created = tenants.create("Globex");

		Tenant loaded = tenants.get(created.getId());

		assertThat(loaded.getId()).isEqualTo(created.getId());
		assertThat(loaded.getName()).isEqualTo("Globex");
		assertThat(loaded.getCreatedAt()).isEqualTo(MutableClock.DEFAULT);
	}

	@Test
	void tenantsAreIndependent() {
		Tenant a = tenants.create("Same Name");
		Tenant b = tenants.create("Same Name");

		assertThat(a.getId()).isNotEqualTo(b.getId());
		assertThat(tenants.get(a.getId()).getId()).isEqualTo(a.getId());
		assertThat(tenants.get(b.getId()).getId()).isEqualTo(b.getId());
	}

	@Test
	void unknownTenantIsNotFound() {
		UUID unknown = UUID.randomUUID();
		assertThatThrownBy(() -> tenants.get(unknown)).isInstanceOf(TenantNotFoundException.class);
		assertThat(tenants.exists(unknown)).isFalse();
	}

	@Test
	void invalidNamesAreRejected() {
		assertThatThrownBy(() -> tenants.create(null)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> tenants.create("   ")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> tenants.create("x".repeat(201))).isInstanceOf(IllegalArgumentException.class);
		assertThat(tenants.create("x".repeat(200)).getName()).hasSize(200);
	}

}
