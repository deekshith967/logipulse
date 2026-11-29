package com.deekshith.logipulse.tenant;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/**
 * Deliberately minimal: no "find all" or search. Callers look a tenant up only by the id of the
 * authenticated tenant (or the id they just created).
 */
@Repository
class TenantRepository {

	@PersistenceContext
	private EntityManager em;

	void add(Tenant tenant) {
		em.persist(tenant);
	}

	Optional<Tenant> findById(UUID id) {
		return Optional.ofNullable(em.find(Tenant.class, id));
	}

}
