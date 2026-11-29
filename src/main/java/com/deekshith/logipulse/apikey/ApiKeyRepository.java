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

	List<ApiKey> listForTenant(UUID tenantId) {
		return em.createQuery("select k from ApiKey k where k.tenantId = :tenantId order by k.createdAt, k.id", ApiKey.class)
			.setParameter("tenantId", tenantId)
			.getResultList();
	}

}
