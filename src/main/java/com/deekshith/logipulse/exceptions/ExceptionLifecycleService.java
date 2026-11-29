package com.deekshith.logipulse.exceptions;

import static com.deekshith.logipulse.common.SqlTime.utc;

import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Explicit exception lifecycle: OPEN → ACKNOWLEDGED → RESOLVED, or OPEN → RESOLVED; no reopening.
 * The only code that changes a record's status (the worker never does: no automatic resolution).
 * Every statement is scoped by the authenticated tenant; the actor is the calling API key.
 * <ul>
 * <li><b>acknowledge</b>: record row only. OPEN → ACKNOWLEDGED; already ACKNOWLEDGED → unchanged
 * (idempotent); RESOLVED → conflict.</li>
 * <li><b>resolve</b>: locks the shipment's queue row <em>first</em> (by enqueuing it: due now, generation
 * +1), then updates the record, in one transaction. Resolution can free the one-active slot, so the
 * enqueue lets the worker open a previously blocked episode. Locking the queue row before the record keeps
 * the approved lock order (no deadlock with the worker). RESOLVED → conflict (the original note is never
 * overwritten); a failed resolve rolls back its enqueue.</li>
 * </ul>
 * Status changes are conditional updates ({@code WHERE status ...}), so concurrent calls cannot overwrite
 * each other.
 */
@Service
public class ExceptionLifecycleService {

	private static final Logger log = LoggerFactory.getLogger(ExceptionLifecycleService.class);

	public static final int MAX_NOTE_LENGTH = 1000;

	private final ExceptionReadRepository reads;

	private final ExceptionCheckQueue queue;

	private final JdbcClient jdbc;

	private final Clock clock;

	ExceptionLifecycleService(ExceptionReadRepository reads, ExceptionCheckQueue queue, JdbcClient jdbc, Clock clock) {
		this.reads = reads;
		this.queue = queue;
		this.jdbc = jdbc;
		this.clock = clock;
	}

	/** Unknown id or another tenant's record: indistinguishable. */
	public static class ExceptionNotFoundException extends RuntimeException {

		ExceptionNotFoundException() {
			super("Exception not found.");
		}

	}

	/** The requested transition is not allowed from the record's current status. */
	public static class ExceptionStateConflictException extends RuntimeException {

		ExceptionStateConflictException(String message) {
			super(message);
		}

	}

	@Transactional(readOnly = true)
	public ExceptionView get(UUID tenantId, UUID id) {
		return reads.find(tenantId, id).orElseThrow(ExceptionNotFoundException::new);
	}

	@Transactional(readOnly = true)
	public ExceptionReadRepository.Page list(UUID tenantId, ExceptionQuery query) {
		return reads.find(tenantId, query);
	}

	@Transactional
	public ExceptionView acknowledge(UUID tenantId, UUID id, UUID actorKeyId) {
		Instant now = clock.instant();
		int updated = jdbc.sql("""
				update exception_records
				   set status = 'ACKNOWLEDGED', acknowledged_at = :now, acknowledged_by_key_id = :actor
				 where tenant_id = :t and id = :id and status = 'OPEN'
				""").param("now", utc(now)).param("actor", actorKeyId).param("t", tenantId).param("id", id).update();
		ExceptionView view = get(tenantId, id);
		if (updated == 0 && view.status().equals("RESOLVED")) {
			throw new ExceptionStateConflictException("A resolved exception cannot be acknowledged.");
		}
		if (updated == 1) {
			log.info("Exception {} acknowledged (tenant {})", id, tenantId);
		}
		return view; // already ACKNOWLEDGED: returned unchanged
	}

	@Transactional
	public ExceptionView resolve(UUID tenantId, UUID id, UUID actorKeyId, String resolutionNote) {
		String note = resolutionNote == null ? "" : resolutionNote.strip();
		if (note.isEmpty() || note.length() > MAX_NOTE_LENGTH) {
			throw new ExceptionQuery.InvalidQueryException("resolutionNote must be 1-" + MAX_NOTE_LENGTH + " non-blank characters");
		}
		Optional<ExceptionView> current = reads.find(tenantId, id);
		ExceptionView record = current.orElseThrow(ExceptionNotFoundException::new);
		if (record.status().equals("RESOLVED")) {
			throw new ExceptionStateConflictException("The exception is already resolved.");
		}
		Instant now = clock.instant();
		// Lock order: the shipment's queue row before the record.
		queue.enqueue(tenantId, new ExceptionCheckQueue.ShipmentKey(record.shipmentId(), record.shipmentRef()), now);
		int updated = jdbc.sql("""
				update exception_records
				   set status = 'RESOLVED', resolved_at = :now, resolved_by_key_id = :actor, resolution_note = :note
				 where tenant_id = :t and id = :id and status in ('OPEN', 'ACKNOWLEDGED')
				""").param("now", utc(now)).param("actor", actorKeyId).param("note", note).param("t", tenantId).param("id", id).update();
		if (updated == 0) {
			// Resolved concurrently: roll back (including the enqueue) and report the conflict.
			throw new ExceptionStateConflictException("The exception is already resolved.");
		}
		log.info("Exception {} resolved (tenant {})", id, tenantId);
		return get(tenantId, id);
	}

}
