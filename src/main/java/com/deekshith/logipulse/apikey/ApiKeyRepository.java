package com.deekshith.logipulse.apikey;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/**
 * Every query except {@link #findByHash} is scoped by tenant id. There is intentionally no
 * unscoped "find by id" or "find all".
 */
@Repository
class ApiKeyRepository {

	@PersistenceContext
	private EntityManager em;

	void add(ApiKey key) {
		em.persist(key);
	}

	/**
	 * The only cross-tenant lookup, used solely to authenticate a presented key: the tenant is not
	 * known until the hash is matched. Backed by the unique index on key_hash.
	 */
	Optional<ApiKey> findByHash(byte[] keyHash) {
		return em.createQuery("select k from ApiKey k where k.keyHash = :hash", ApiKey.class)
			.setParameter("hash", keyHash)
			.getResultStream()
			.findFirst();
	}

	Optional<ApiKey> findForTenant(UUID tenantId, UUID keyId) {
		return em.createQuery("select k from ApiKey k where k.tenantId = :tenantId and k.id = :id", ApiKey.class)
			.setParameter("tenantId", tenantId)
			.setParameter("id", keyId)
			.getResultStream()
			.findFirst();
	}

	/**
	 * Locks the tenant's row for the rest of the transaction, so changes to the tenant's set of active keys happen one
	 * at a time. {@code FOR NO KEY UPDATE} (not {@code FOR UPDATE}) does not conflict with the {@code FOR KEY SHARE}
	 * lock that foreign-key checks take, so inserts that reference the tenant (shipments, events, keys) never wait for
	 * it; two revocations for the same tenant do. Returns false if the tenant does not exist.
	 */
	boolean lockTenantForKeyChanges(UUID tenantId) {
		return !em.createNativeQuery("select id from tenants where id = :tenantId for no key update")
			.setParameter("tenantId", tenantId)
			.getResultList()
			.isEmpty();
	}

	long countActive(UUID tenantId) {
		return em.createQuery("select count(k) from ApiKey k where k.tenantId = :tenantId and k.revokedAt is null", Long.class)
			.setParameter("tenantId", tenantId)
			.getSingleResult();
	}

	List<ApiKey> listForTenant(UUID tenantId) {
		return em.createQuery("select k from ApiKey k where k.tenantId = :tenantId order by k.createdAt, k.id", ApiKey.class)
			.setParameter("tenantId", tenantId)
			.getResultList();
	}

}
