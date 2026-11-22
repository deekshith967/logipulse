package com.deekshith.logipulse.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Plain unit tests; no Spring. */
class TenantContextTest {

	private final AuthenticatedTenant tenant = new AuthenticatedTenant(UUID.randomUUID(), UUID.randomUUID(), "lp_0011aabb");

	@AfterEach
	void nothingLeaks() {
		assertThat(TenantContext.current()).isEmpty();
	}

	@Test
	void emptyOutsideAScope() {
		assertThat(TenantContext.current()).isEmpty();
		assertThatThrownBy(TenantContext::require).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(TenantContext::requireTenantId).isInstanceOf(IllegalStateException.class);
	}

	@Test
	void resolvesInsideScopeAndClearsOnClose() {
		try (TenantContext.Scope ignored = TenantContext.open(tenant)) {
			assertThat(TenantContext.require()).isEqualTo(tenant);
			assertThat(TenantContext.requireTenantId()).isEqualTo(tenant.tenantId());
		}
		assertThat(TenantContext.current()).isEmpty();
	}

	@Test
	void clearsWhenTheScopedWorkThrows() {
		assertThatThrownBy(() -> {
			try (TenantContext.Scope ignored = TenantContext.open(tenant)) {
				throw new IllegalArgumentException("boom");
			}
		}).hasMessage("boom");
		assertThat(TenantContext.current()).isEmpty();
	}

	@Test
	void nestedScopesAreRejectedWithoutReplacingTheOuterTenant() {
		try (TenantContext.Scope ignored = TenantContext.open(tenant)) {
			AuthenticatedTenant other = new AuthenticatedTenant(UUID.randomUUID(), UUID.randomUUID(), "lp_ffffffff");
			assertThatThrownBy(() -> TenantContext.open(other)).isInstanceOf(IllegalStateException.class);
			assertThat(TenantContext.require()).isEqualTo(tenant);
		}
	}

	@Test
	void doesNotLeakToOtherThreads() throws Exception {
		try (TenantContext.Scope ignored = TenantContext.open(tenant)) {
			boolean visibleElsewhere = CompletableFuture.supplyAsync(() -> TenantContext.current().isPresent()).get();
			assertThat(visibleElsewhere).isFalse();
		}
	}

}
