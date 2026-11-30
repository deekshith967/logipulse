package com.deekshith.logipulse.apikey;

import com.deekshith.logipulse.tenant.TenantNotFoundException;
import com.deekshith.logipulse.tenant.TenantService;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Issues, lists, revokes and authenticates API keys. Every tenant-facing method takes the tenant
 * id explicitly; it must come from the authenticated context, never from request input.
 * Logs only the non-secret key prefix.
 */
@Service
public class ApiKeyService {

	private static final Logger log = LoggerFactory.getLogger(ApiKeyService.class);

	private final ApiKeyRepository keys;

	private final TenantService tenants;

	private final Clock clock;

	private final SecureRandom random = new SecureRandom();

	ApiKeyService(ApiKeyRepository keys, TenantService tenants, Clock clock) {
		this.keys = keys;
		this.tenants = tenants;
		this.clock = clock;
	}

	@Transactional
	public IssuedApiKey issue(UUID tenantId, String label) {
		String trimmed = label == null ? "" : label.strip();
		if (trimmed.isEmpty() || trimmed.length() > ApiKey.MAX_LABEL_LENGTH) {
			throw new IllegalArgumentException("Label must be 1-" + ApiKey.MAX_LABEL_LENGTH + " non-blank characters");
		}
		if (!tenants.exists(tenantId)) {
			throw new TenantNotFoundException(tenantId);
		}
		ApiKeyFormat.Generated generated = ApiKeyFormat.generate(random);
		ApiKey key = new ApiKey(UUID.randomUUID(), tenantId, generated.prefix(), generated.sha256(), trimmed,
				clock.instant());
		keys.add(key);
		log.info("Issued API key {} for tenant {}", key.getKeyPrefix(), tenantId);
		return new IssuedApiKey(key, generated.plaintext());
	}

	@Transactional(readOnly = true)
	public List<ApiKey> list(UUID tenantId) {
		return keys.listForTenant(tenantId);
	}

	@Transactional(readOnly = true)
	public ApiKey get(UUID tenantId, UUID keyId) {
		return keys.findForTenant(tenantId, keyId).orElseThrow(() -> new ApiKeyNotFoundException(keyId));
	}

	/**
	 * Revokes (never deletes) a key of the tenant. Invariant: a tenant is never left without an active key through
	 * this method, also under concurrent calls.
	 * <ol>
	 * <li>Lock the tenant's row first. Every revocation takes this same lock, so for one tenant they run one at a
	 * time; under READ COMMITTED each later statement then sees what the previous revocation committed. A plain count
	 * followed by an update is not enough: two revocations of different keys would each count two active keys,
	 * update different rows (no row-lock conflict) and leave none.</li>
	 * <li>Load the key, scoped to the tenant (unknown or another tenant's id: {@link ApiKeyNotFoundException}).</li>
	 * <li>Already revoked: nothing to do (idempotent; the first revocation time is kept), whatever the count.</li>
	 * <li>Count the tenant's active keys; if this is the last one, {@link LastActiveApiKeyException} and nothing
	 * changes.</li>
	 * <li>Revoke; the lock is released when the transaction commits.</li>
	 * </ol>
	 * Issuing a key concurrently only adds an active key, so it cannot break the invariant (at worst a revocation is
	 * refused because the new key has not committed yet).
	 */
	@Transactional
	public ApiKey revoke(UUID tenantId, UUID keyId) {
		if (!keys.lockTenantForKeyChanges(tenantId)) {
			throw new ApiKeyNotFoundException(keyId); // no such tenant, so no such key
		}
		ApiKey key = keys.findForTenant(tenantId, keyId).orElseThrow(() -> new ApiKeyNotFoundException(keyId));
		if (!key.isActive()) {
			return key;
		}
		if (keys.countActive(tenantId) <= 1) {
			log.info("Refused to revoke API key {} for tenant {}: it is the last active key", key.getKeyPrefix(), tenantId);
			throw new LastActiveApiKeyException(keyId);
		}
		key.revoke(clock.instant());
		log.info("Revoked API key {} for tenant {}", key.getKeyPrefix(), tenantId);
		return key;
	}

	/**
	 * Returns the matching key only if the presented value is well formed, its hash is stored and the
	 * key is not revoked. All failure cases look identical to the caller.
	 */
	@Transactional(readOnly = true)
	public Optional<ApiKey> authenticate(String presentedKey) {
		if (!ApiKeyFormat.isWellFormed(presentedKey)) {
			return Optional.empty();
		}
		Optional<ApiKey> match = keys.findByHash(ApiKeyFormat.sha256(presentedKey));
		if (match.isPresent() && !match.get().isActive()) {
			log.debug("Rejected revoked API key {}", match.get().getKeyPrefix());
			return Optional.empty();
		}
		return match;
	}

}
