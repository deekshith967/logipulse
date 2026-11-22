package com.deekshith.logipulse.shipment;

import static com.deekshith.logipulse.common.SqlTime.utc;

import com.deekshith.logipulse.shipment.state.ShipmentProjection;
import com.deekshith.logipulse.shipment.state.ShipmentStateMachine;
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
				insert into shipments (id, tenant_id, shipment_ref, created_at, updated_at, event_count,
				                       state, ignored_event_count)
				values (:id, :tenantId, :ref, :now, :now, 0, 'PENDING', 0)
				on conflict (tenant_id, shipment_ref) do nothing
				""")
			.param("id", newShipmentId)
			.param("tenantId", tenantId)
			.param("ref", shipmentRef)
			.param("now", utc(now))
			.update() == 1;
	}

	/**
	 * Exception worker: share-locks the shipment if no writer holds it, so its projection cannot change
	 * during evaluation. Never waits ({@code SKIP LOCKED}): empty if ingestion is writing it right now.
	 *
	 * @return the persisted event_count, or empty if the row is locked by a writer
	 */
	public java.util.Optional<Integer> tryShareLock(UUID tenantId, UUID shipmentId) {
		return jdbc.sql("select event_count from shipments where tenant_id = :tenantId and id = :id for share skip locked")
			.param("tenantId", tenantId)
			.param("id", shipmentId)
			.query(Integer.class)
			.optional();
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
	 * Writes a projection derived by {@link ShipmentStateMachine} from the shipment's complete event
	 * set. Call only while holding the row lock from {@link #lockByRef}, after the events were loaded
	 * under that lock, so no concurrent ingestion can make it stale. {@code now} (from the injected
	 * Clock) only sets updated_at; every other value comes from the events.
	 */
	public void writeProjection(UUID tenantId, UUID shipmentId, ShipmentProjection projection, Instant now) {
		int updated = jdbc.sql("""
				update shipments
				   set state                = :state,
				       state_since          = cast(:stateSince as timestamptz),
				       expected_delivery_at = cast(:eta as timestamptz),
				       event_count          = :eventCount,
				       ignored_event_count  = :ignored,
				       first_occurred_at    = cast(:first as timestamptz),
				       last_occurred_at     = cast(:last as timestamptz),
				       updated_at           = greatest(updated_at, :now)
				 where tenant_id = :tenantId and id = :shipmentId
				""")
			.param("state", projection.state().name())
			.param("stateSince", utc(projection.stateSince()))
			.param("eta", utc(projection.expectedDeliveryAt()))
			.param("eventCount", projection.eventCount())
			.param("ignored", projection.ignoredEventCount())
			.param("first", utc(projection.firstOccurredAt()))
			.param("last", utc(projection.lastOccurredAt()))
			.param("now", utc(now))
			.param("tenantId", tenantId)
			.param("shipmentId", shipmentId)
			.update();
		if (updated != 1) {
			throw new IllegalStateException("Shipment " + shipmentId + " not found for tenant " + tenantId);
		}
	}

}
