package com.deekshith.logipulse.idempotency;

import static com.deekshith.logipulse.common.SqlTime.utc;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Tenant-scoped idempotency records. The primary key (tenant_id, idempotency_key) makes the same
 * key independent per tenant; every query includes the tenant id.
 */
@Repository
public class IdempotencyRepository {

	private final JdbcClient jdbc;

	IdempotencyRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** A committed record: always complete, because claim and completion share one transaction. */
	public record StoredResponse(byte[] requestSha256, int status, String body) {
	}

	/**
	 * Claims the key for this transaction. If another transaction holds an uncommitted claim for the
	 * same key, PostgreSQL makes this statement wait until it commits (then: not claimed) or rolls
	 * back (then: claimed).
	 *
	 * @return true if this transaction now owns the key
	 */
	public boolean claim(UUID tenantId, String key, byte[] requestSha256, Instant now) {
		return jdbc.sql("""
				insert into idempotency_keys (tenant_id, idempotency_key, request_sha256, created_at)
				values (:tenantId, :key, :hash, :now)
				on conflict (tenant_id, idempotency_key) do nothing
				""")
			.param("tenantId", tenantId)
			.param("key", key)
			.param("hash", requestSha256)
			.param("now", utc(now))
			.update() == 1;
	}

	public Optional<StoredResponse> find(UUID tenantId, String key) {
		return jdbc.sql("""
				select request_sha256, response_status, response_body::text as response_body
				  from idempotency_keys
				 where tenant_id = :tenantId and idempotency_key = :key
				""")
			.param("tenantId", tenantId)
			.param("key", key)
			.query((rs, n) -> {
				int status = rs.getInt("response_status");
				if (rs.wasNull()) {
					throw new IllegalStateException("Committed idempotency record without a response");
				}
				return new StoredResponse(rs.getBytes("request_sha256"), status, rs.getString("response_body"));
			})
			.optional();
	}

	public void complete(UUID tenantId, String key, int status, String body) {
		int updated = jdbc.sql("""
				update idempotency_keys
				   set response_status = :status, response_body = cast(:body as jsonb)
				 where tenant_id = :tenantId and idempotency_key = :key and response_status is null
				""")
			.param("status", status)
			.param("body", body)
			.param("tenantId", tenantId)
			.param("key", key)
			.update();
		if (updated != 1) {
			throw new IllegalStateException("Idempotency key was not claimed by this transaction");
		}
	}

}
