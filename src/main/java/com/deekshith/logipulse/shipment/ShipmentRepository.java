package com.deekshith.logipulse.shipment;

import static com.deekshith.logipulse.common.SqlTime.utc;

import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Shipment writes for ingestion. Every statement is scoped by the tenant id passed in. Runs inside
 * the caller's transaction (JdbcClient shares the JPA transaction's connection).
 */
@Repository
public class ShipmentRepository {

	private final JdbcClient jdbc;

	ShipmentRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * Creates the shipment if this tenant has none with that ref. A concurrent transaction inserting
	 * the same (tenant_id, shipment_ref) makes this statement wait for it, then do nothing.
	 *
	 * @return true if this call created the shipment
	 */
	public boolean insertIfAbsent(UUID tenantId, UUID newShipmentId, String shipmentRef, Instant now) {
		return jdbc.sql("""
				insert into shipments (id, tenant_id, shipment_ref, created_at, updated_at, event_count)
				values (:id, :tenantId, :ref, :now, :now, 0)
				on conflict (tenant_id, shipment_ref) do nothing
				""")
			.param("id", newShipmentId)
			.param("tenantId", tenantId)
			.param("ref", shipmentRef)
			.param("now", utc(now))
			.update() == 1;
	}

	/** Locks the tenant's shipment row until the transaction ends and returns its id. */
	public UUID lockByRef(UUID tenantId, String shipmentRef) {
		return jdbc.sql("select id from shipments where tenant_id = :tenantId and shipment_ref = :ref for update")
			.param("tenantId", tenantId)
			.param("ref", shipmentRef)
			.query(UUID.class)
			.single();
	}

	/**
	 * Recomputes the projection from the full event log of this shipment. Call only while holding
	 * the row lock from {@link #lockByRef}, so no concurrent ingestion can interleave.
	 */
	public void recomputeProjection(UUID tenantId, UUID shipmentId, Instant now) {
		int updated = jdbc.sql("""
				update shipments s
				   set event_count       = agg.cnt,
				       first_occurred_at = agg.first_at,
				       last_occurred_at  = agg.last_at,
				       updated_at        = greatest(s.updated_at, :now)
				  from (select count(*)::int as cnt, min(occurred_at) as first_at, max(occurred_at) as last_at
				          from events
				         where tenant_id = :tenantId and shipment_id = :shipmentId) agg
				 where s.tenant_id = :tenantId and s.id = :shipmentId
				""")
			.param("tenantId", tenantId)
			.param("shipmentId", shipmentId)
			.param("now", utc(now))
			.update();
		if (updated != 1) {
			throw new IllegalStateException("Shipment " + shipmentId + " not found for tenant " + tenantId);
		}
	}

}
