package com.deekshith.logipulse.apikey;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Stored API key metadata. Holds only the SHA-256 hash; the plaintext key never reaches this class.
 */
@Entity
@Table(name = "api_keys")
public class ApiKey {

	public static final int MAX_LABEL_LENGTH = 100;

	@Id
	private UUID id;

	@Column(name = "tenant_id", nullable = false, updatable = false)
	private UUID tenantId;

	@Column(name = "key_prefix", nullable = false, updatable = false, length = 16)
	private String keyPrefix;

	@Column(name = "key_hash", nullable = false, updatable = false)
	private byte[] keyHash;

	@Column(name = "label", nullable = false, length = MAX_LABEL_LENGTH)
	private String label;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	@Column(name = "revoked_at")
	private Instant revokedAt;

	protected ApiKey() {
	}

	ApiKey(UUID id, UUID tenantId, String keyPrefix, byte[] keyHash, String label, Instant createdAt) {
		this.id = Objects.requireNonNull(id, "id");
		this.tenantId = Objects.requireNonNull(tenantId, "tenantId");
		this.keyPrefix = Objects.requireNonNull(keyPrefix, "keyPrefix");
		this.keyHash = Objects.requireNonNull(keyHash, "keyHash").clone();
		this.label = Objects.requireNonNull(label, "label");
		this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
	}

	/** Idempotent: revoking an already revoked key keeps the original revocation time. */
	void revoke(Instant at) {
		if (revokedAt != null) {
			return;
		}
		if (at.isBefore(createdAt)) {
			throw new IllegalStateException("Cannot revoke a key before it was created");
		}
		revokedAt = at;
	}

	public boolean isActive() {
		return revokedAt == null;
	}

	public UUID getId() {
		return id;
	}

	public UUID getTenantId() {
		return tenantId;
	}

	public String getKeyPrefix() {
		return keyPrefix;
	}

	public String getLabel() {
		return label;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}

	public Instant getRevokedAt() {
		return revokedAt;
	}

	@Override
	public String toString() {
		return "ApiKey[id=" + id + ", tenantId=" + tenantId + ", prefix=" + keyPrefix + ", active=" + isActive() + "]";
	}

}
