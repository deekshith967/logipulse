package com.deekshith.logipulse.event;

import static com.deekshith.logipulse.common.SqlTime.utc;

import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Append-only event writes, scoped by tenant. Explicit SQL is used deliberately: it needs
 * {@code ON CONFLICT}, and the payload must be stored as the exact canonical text whose hash is
 * stored next to it, never re-serialized by an ORM or HTTP {@code JsonMapper}.
 */
@Repository
class EventRepository {

	private final JdbcClient jdbc;

	EventRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** @return true if inserted, false if an event with the same natural key already exists */
	boolean insertIfAbsent(UUID id, UUID tenantId, UUID shipmentId, NewEvent event, Instant receivedAt) {
		return jdbc.sql("""
				insert into events (id, tenant_id, shipment_id, shipment_ref, event_type, occurred_at,
				                    received_at, location, payload, payload_sha256)
				values (:id, :tenantId, :shipmentId, :ref, :type, :occurredAt,
				        :receivedAt, :location, cast(:payload as jsonb), :hash)
				on conflict on constraint uq_events_natural do nothing
				""")
			.param("id", id)
			.param("tenantId", tenantId)
			.param("shipmentId", shipmentId)
			.param("ref", event.shipmentRef())
			.param("type", event.eventType())
			.param("occurredAt", utc(event.occurredAt()))
			.param("receivedAt", utc(receivedAt))
			.param("location", event.location())
			.param("payload", event.canonicalPayload())
			.param("hash", event.payloadSha256())
			.update() == 1;
	}

	/** The id of the stored event with this natural key (used when an insert was a duplicate). */
	UUID findIdByNaturalKey(UUID tenantId, UUID shipmentId, NewEvent event) {
		return jdbc.sql("""
				select id from events
				 where tenant_id = :tenantId and shipment_id = :shipmentId and event_type = :type
				   and occurred_at = :occurredAt and location is not distinct from cast(:location as varchar)
				   and payload_sha256 = :hash
				""")
			.param("tenantId", tenantId)
			.param("shipmentId", shipmentId)
			.param("type", event.eventType())
			.param("occurredAt", utc(event.occurredAt()))
			.param("location", event.location())
			.param("hash", event.payloadSha256())
			.query(UUID.class)
			.single();
	}

}
