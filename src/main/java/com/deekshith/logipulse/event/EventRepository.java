package com.deekshith.logipulse.event;

import static com.deekshith.logipulse.common.SqlTime.utc;

import com.deekshith.logipulse.shipment.state.RecordedEvent;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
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

	/**
	 * Every stored event of the shipment, as input for the state machine. No ORDER BY: ordering is
	 * decided in Java (database collation and jsonb text formatting must not influence it). Each payload
	 * is re-canonicalized and checked against its stored hash; a mismatch is an integrity error.
	 * Call only while holding the shipment row lock, so the set cannot change underneath.
	 */
	List<RecordedEvent> loadForShipment(UUID tenantId, UUID shipmentId) {
		return jdbc.sql("""
				select id, event_type, occurred_at, location, payload::text as payload, payload_sha256
				  from events
				 where tenant_id = :tenantId and shipment_id = :shipmentId
				""")
			.param("tenantId", tenantId)
			.param("shipmentId", shipmentId)
			.query((rs, n) -> {
				String canonical = CanonicalJson.canonicalize(rs.getString("payload"));
				if (!Arrays.equals(CanonicalJson.sha256(canonical), rs.getBytes("payload_sha256"))) {
					throw new StoredEventIntegrityException("Stored payload does not match payload_sha256 for event " + rs.getObject("id"));
				}
				return new RecordedEvent(rs.getString("event_type"), rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
						rs.getString("location"), canonical);
			})
			.list();
	}

	/** A stored event for the read API, with its integrity-checked canonical payload. */
	record StoredEvent(UUID id, RecordedEvent recorded, Instant receivedAt, String payloadSha256Hex) {
	}

	/**
	 * Every stored event of the tenant's shipment, unordered (callers order in Java with
	 * {@link RecordedEvent#FOLD_ORDER}). Payloads are re-canonicalized and verified like
	 * {@link #loadForShipment}; a mismatch raises {@link StoredEventIntegrityException}.
	 */
	List<StoredEvent> readForShipment(UUID tenantId, UUID shipmentId) {
		return jdbc.sql("""
				select id, event_type, occurred_at, received_at, location, payload::text as payload, payload_sha256
				  from events
				 where tenant_id = :tenantId and shipment_id = :shipmentId
				""")
			.param("tenantId", tenantId)
			.param("shipmentId", shipmentId)
			.query((rs, n) -> {
				String canonical = CanonicalJson.canonicalize(rs.getString("payload"));
				byte[] hash = rs.getBytes("payload_sha256");
				if (!Arrays.equals(CanonicalJson.sha256(canonical), hash)) {
					throw new StoredEventIntegrityException("Stored payload does not match payload_sha256 for event " + rs.getObject("id"));
				}
				return new StoredEvent(rs.getObject("id", UUID.class),
						new RecordedEvent(rs.getString("event_type"), rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
								rs.getString("location"), canonical),
						rs.getObject("received_at", OffsetDateTime.class).toInstant(), java.util.HexFormat.of().formatHex(hash));
			})
			.list();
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
