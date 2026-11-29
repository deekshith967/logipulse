package com.deekshith.logipulse.event;

import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue;
import com.deekshith.logipulse.idempotency.IdempotencyRepository;
import com.deekshith.logipulse.idempotency.IdempotencyRepository.StoredResponse;
import com.deekshith.logipulse.shipment.ShipmentRepository;
import com.deekshith.logipulse.shipment.state.RecordedEvent;
import com.deekshith.logipulse.shipment.state.ShipmentProjection;
import com.deekshith.logipulse.shipment.state.ShipmentStateMachine;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Idempotent, tenant-scoped ingestion of a batch of tracking events, in one transaction:
 * <ol>
 * <li>Claim (tenant, Idempotency-Key). If already taken: same request hash, replay the stored
 * response; different hash, 409. A concurrent claim of the same key waits for the other
 * transaction, so a key is processed at most once.</li>
 * <li>For each distinct shipment ref, in sorted order (a fixed lock order, so concurrent batches
 * cannot deadlock on each other): {@code INSERT ... ON CONFLICT DO NOTHING}, then
 * {@code SELECT ... FOR UPDATE}.</li>
 * <li>Insert each event with {@code ON CONFLICT ON CONSTRAINT uq_events_natural DO NOTHING};
 * semantic duplicates are reported, never stored twice.</li>
 * <li>After the whole batch, for each shipment that received a new event and while still holding its
 * row lock: load all of its stored events and derive the projection with the pure
 * {@link ShipmentStateMachine} (state, state_since, expected_delivery_at, counts, first/last).</li>
 * <li>Enqueue each shipment with new events for exception evaluation (exception_checks: due now,
 * attempts reset, generation incremented), in shipment_id order.</li>
 * <li>Store the response on the idempotency record.</li>
 * </ol>
 * Any failure rolls back all of it, including the claim, so the key can be retried.
 * The tenant id is always the authenticated one, passed in explicitly.
 */
@Service
public class EventIngestionService {

	private static final Logger log = LoggerFactory.getLogger(EventIngestionService.class);

	static final int OK = 200;

	private final IdempotencyRepository idempotency;

	private final ShipmentRepository shipments;

	private final EventRepository events;

	private final Clock clock;

	private final JsonMapper jsonMapper;

	private final ExceptionCheckQueue exceptionChecks;

	EventIngestionService(IdempotencyRepository idempotency, ShipmentRepository shipments, EventRepository events,
			Clock clock, JsonMapper jsonMapper, ExceptionCheckQueue exceptionChecks) {
		this.idempotency = idempotency;
		this.shipments = shipments;
		this.events = events;
		this.clock = clock;
		this.jsonMapper = jsonMapper;
		this.exceptionChecks = exceptionChecks;
	}

	/** The HTTP result of an ingestion; {@code replayed} is true when it came from a stored response. */
	public record Outcome(int status, String body, boolean replayed) {
	}

	public enum ResultStatus {

		CREATED, DUPLICATE

	}

	public record EventResult(int index, ResultStatus status, UUID eventId, UUID shipmentId, String shipmentRef,
			String payloadSha256) {
	}

	public record IngestionResponse(Instant receivedAt, int created, int duplicates, int shipmentsCreated,
			List<EventResult> events) {
	}

	@Transactional
	public Outcome ingest(UUID tenantId, String idempotencyKey, IngestRequest request) {
		Instant receivedAt = clock.instant();

		if (!idempotency.claim(tenantId, idempotencyKey, request.requestSha256(), receivedAt)) {
			StoredResponse stored = idempotency.find(tenantId, idempotencyKey)
				.orElseThrow(() -> new IllegalStateException("Idempotency key neither claimable nor stored"));
			if (!Arrays.equals(stored.requestSha256(), request.requestSha256())) {
				throw new IdempotencyConflictException();
			}
			return new Outcome(stored.status(), stored.body(), true);
		}

		// Lock (and create if needed) every shipment of the batch in a fixed, sorted order.
		Map<String, UUID> shipmentIds = new TreeMap<>();
		request.events().forEach(e -> shipmentIds.put(e.shipmentRef(), null));
		int shipmentsCreated = 0;
		for (Map.Entry<String, UUID> entry : shipmentIds.entrySet()) {
			if (shipments.insertIfAbsent(tenantId, UUID.randomUUID(), entry.getKey(), receivedAt)) {
				shipmentsCreated++;
			}
			entry.setValue(shipments.lockByRef(tenantId, entry.getKey()));
		}

		List<EventResult> results = new ArrayList<>(request.events().size());
		Set<UUID> changedShipments = new LinkedHashSet<>();
		int created = 0;
		int index = 0;
		for (NewEvent event : request.events()) {
			UUID shipmentId = shipmentIds.get(event.shipmentRef());
			UUID eventId = UUID.randomUUID();
			ResultStatus status;
			if (events.insertIfAbsent(eventId, tenantId, shipmentId, event, receivedAt)) {
				status = ResultStatus.CREATED;
				created++;
				changedShipments.add(shipmentId);
			}
			else {
				status = ResultStatus.DUPLICATE;
				eventId = events.findIdByNaturalKey(tenantId, shipmentId, event);
			}
			results.add(new EventResult(index++, status, eventId, shipmentId, event.shipmentRef(), event.payloadSha256Hex()));
		}

		// Still holding every shipment's row lock: derive from the complete stored event set.
		for (UUID shipmentId : changedShipments) {
			List<RecordedEvent> stored = events.loadForShipment(tenantId, shipmentId);
			ShipmentProjection projection = ShipmentStateMachine.derive(stored);
			if (projection.eventCount() != stored.size()) {
				throw new IllegalStateException("Stored events of shipment " + shipmentId + " contain semantic duplicates");
			}
			shipments.writeProjection(tenantId, shipmentId, projection, receivedAt);
		}

		// Request exception re-evaluation for every shipment with new events, in the same transaction
		// (queue rows are locked after the shipments, in shipment_id order).
		List<ExceptionCheckQueue.ShipmentKey> toCheck = new ArrayList<>();
		shipmentIds.forEach((ref, id) -> {
			if (changedShipments.contains(id)) {
				toCheck.add(new ExceptionCheckQueue.ShipmentKey(id, ref));
			}
		});
		exceptionChecks.enqueueAfterIngestion(tenantId, toCheck, receivedAt);

		String body = jsonMapper.writeValueAsString(new IngestionResponse(receivedAt, created,
				results.size() - created, shipmentsCreated, results));
		idempotency.complete(tenantId, idempotencyKey, OK, body);
		log.info("Ingested {} event(s) for tenant {}: {} created, {} duplicate, {} new shipment(s)", results.size(),
				tenantId, created, results.size() - created, shipmentsCreated);
		return new Outcome(OK, body, false);
	}

}
