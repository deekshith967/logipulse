package com.deekshith.logipulse.event;

import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.shipment.state.RecordedEvent;
import com.deekshith.logipulse.shipment.state.ShipmentProjection;
import com.deekshith.logipulse.shipment.state.ShipmentState;
import com.deekshith.logipulse.shipment.state.ShipmentStateMachine;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** TEST HELPER: the projection columns as stored, and the I6 check "stored == derive(all events)". */
record StoredProjection(ShipmentState state, Instant stateSince, Instant expectedDeliveryAt, Instant firstOccurredAt,
		Instant lastOccurredAt, int eventCount, int ignoredEventCount) {

	static StoredProjection load(JdbcClient jdbc, UUID tenantId, String shipmentRef) {
		return jdbc.sql("""
				select state, state_since, expected_delivery_at, first_occurred_at, last_occurred_at,
				       event_count, ignored_event_count
				  from shipments where tenant_id = :t and shipment_ref = :ref
				""")
			.param("t", tenantId)
			.param("ref", shipmentRef)
			.query((rs, n) -> new StoredProjection(ShipmentState.valueOf(rs.getString("state")),
					instant(rs.getObject("state_since", OffsetDateTime.class)),
					instant(rs.getObject("expected_delivery_at", OffsetDateTime.class)),
					instant(rs.getObject("first_occurred_at", OffsetDateTime.class)),
					instant(rs.getObject("last_occurred_at", OffsetDateTime.class)), rs.getInt("event_count"),
					rs.getInt("ignored_event_count")))
			.single();
	}

	static StoredProjection of(ShipmentProjection p) {
		return new StoredProjection(p.state(), p.stateSince(), p.expectedDeliveryAt(), p.firstOccurredAt(), p.lastOccurredAt(),
				p.eventCount(), p.ignoredEventCount());
	}

	/** Every stored event of the shipment, loaded independently of the production repository. */
	static List<RecordedEvent> storedEvents(JdbcClient jdbc, UUID tenantId, String shipmentRef) {
		return jdbc.sql("""
				select e.event_type, e.occurred_at, e.location, e.payload::text as payload
				  from events e join shipments s on s.tenant_id = e.tenant_id and s.id = e.shipment_id
				 where s.tenant_id = :t and s.shipment_ref = :ref
				""")
			.param("t", tenantId)
			.param("ref", shipmentRef)
			.query((rs, n) -> new RecordedEvent(rs.getString("event_type"), rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
					rs.getString("location"), CanonicalJson.canonicalize(rs.getString("payload"))))
			.list();
	}

	/** I6: the persisted projection equals a fresh derivation from all stored events. */
	static StoredProjection assertConsistent(JdbcClient jdbc, UUID tenantId, String shipmentRef) {
		StoredProjection stored = load(jdbc, tenantId, shipmentRef);
		assertThat(stored).as("stored projection of %s", shipmentRef)
			.isEqualTo(of(ShipmentStateMachine.derive(storedEvents(jdbc, tenantId, shipmentRef))));
		return stored;
	}

	private static Instant instant(OffsetDateTime t) {
		return t == null ? null : t.toInstant();
	}

}
