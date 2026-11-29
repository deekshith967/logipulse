package com.deekshith.logipulse.tenancy;

import java.util.Optional;
import java.util.UUID;

/**
 * The authenticated tenant for the current request thread.
 * <p>
 * Only the authentication filter opens a scope, via {@link #open} in try-with-resources, so the
 * context is always cleared when the request ends, including when it throws. Application code reads
 * it with {@link #requireTenantId()} and passes the id explicitly into services and repositories;
 * a tenant id from request input (path, query, body or header) must never be used for authorization.
 * <p>
 * Thread-bound: it does not propagate to other threads. Work handed to another thread must receive
 * the tenant id as an explicit argument.
 */
public final class TenantContext {

	private static final ThreadLocal<AuthenticatedTenant> CURRENT = new ThreadLocal<>();

	private TenantContext() {
	}

	/** Closing the returned scope clears the context. Nesting is a programming error. */
	public static Scope open(AuthenticatedTenant tenant) {
		if (CURRENT.get() != null) {
			throw new IllegalStateException("A tenant context is already open on this thread");
		}
		CURRENT.set(tenant);
		return new Scope();
	}

	public static Optional<AuthenticatedTenant> current() {
		return Optional.ofNullable(CURRENT.get());
	}

	public static AuthenticatedTenant require() {
		AuthenticatedTenant tenant = CURRENT.get();
		if (tenant == null) {
			throw new IllegalStateException("No authenticated tenant on this thread");
		}
		return tenant;
	}

	public static UUID requireTenantId() {
		return require().tenantId();
	}

	public static final class Scope implements AutoCloseable {

		private Scope() {
		}

		@Override
		public void close() {
			CURRENT.remove();
		}

	}

}
