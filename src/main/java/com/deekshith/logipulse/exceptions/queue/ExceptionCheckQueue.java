package com.deekshith.logipulse.exceptions.queue;

import static com.deekshith.logipulse.common.SqlTime.utc;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The exception-check work queue ({@code exception_checks}): one row per shipment, never deleted;
 * {@code due_at} NULL means parked. <b>Every write increments {@code generation}</b>, so a retry can
 * detect any intervening change even when {@code due_at} is numerically unchanged.
 * <p>
 * Multi-row writers lock rows in {@code (tenant_id, shipment_id)} order (global queue lock order).
 * All statements run in the caller's transaction.
 */
@Repository
public class ExceptionCheckQueue {

	private final JdbcClient jdbc;

	ExceptionCheckQueue(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** A shipment to (re-)enqueue. */
	public record ShipmentKey(UUID shipmentId, String shipmentRef) {
	}

	/** A claimed queue row; {@code generation} is captured at claim time for retry bookkeeping. */
	public record Claim(UUID tenantId, UUID shipmentId, String shipmentRef, long generation, int attempts) {
	}

	/**
	 * Ingestion: new events arrived for these shipments. Makes each row due now (inserting it if absent),
	 * resets attempts (new data may fix a failure) and increments the generation, even if the row was
	 * already overdue. Rows are written in shipment_id order.
	 */
	public void enqueueAfterIngestion(UUID tenantId, List<ShipmentKey> shipments, Instant now) {
		shipments.stream().sorted(Comparator.comparing(ShipmentKey::shipmentId)).forEach(s -> jdbc.sql("""
				insert into exception_checks (tenant_id, shipment_id, shipment_ref, due_at, generation, attempts)
				values (:t, :s, :ref, :now, 1, 0)
				on conflict (tenant_id, shipment_id) do update
				   set due_at = least(exception_checks.due_at, excluded.due_at),
				       generation = exception_checks.generation + 1,
				       attempts = 0
				""").param("t", tenantId).param("s", s.shipmentId()).param("ref", s.shipmentRef()).param("now", utc(now)).update());
	}

	/**
	 * Resolution (Phase 4) and reconciliation: make the row due now (inserting it if absent) and
	 * increment the generation; attempts unchanged.
	 */
	public void enqueue(UUID tenantId, ShipmentKey shipment, Instant now) {
		jdbc.sql("""
				insert into exception_checks (tenant_id, shipment_id, shipment_ref, due_at, generation, attempts)
				values (:t, :s, :ref, :now, 1, 0)
				on conflict (tenant_id, shipment_id) do update
				   set due_at = least(exception_checks.due_at, excluded.due_at),
				       generation = exception_checks.generation + 1
				""").param("t", tenantId).param("s", shipment.shipmentId()).param("ref", shipment.shipmentRef())
			.param("now", utc(now))
			.update();
	}

	/**
	 * Reconciliation sweep write; never waits. {@code expectedGeneration} is the generation the sweep read, or
	 * null if it found no row. A missing row is inserted due now ({@code ON CONFLICT DO NOTHING}: if ingestion
	 * inserted it meanwhile, ingestion's row wins). An existing row is made due now only if it is
	 * <ul>
	 * <li>unchanged since the sweep read it (same generation): a newer write by ingestion, a worker, a
	 * resolution or another sweep wins;</li>
	 * <li>not in failure handling ({@code attempts = 0}): a row backing off already has its retry scheduled,
	 * and a row parked after failures must not be retried by every sweep (new events, a resolution or an
	 * operator re-queue it);</li>
	 * <li>not locked by someone else (it is being enqueued or evaluated right now anyway).</li>
	 * </ul>
	 *
	 * @return true if the row was inserted or made due
	 */
	public boolean enqueueForReconciliation(UUID tenantId, ShipmentKey shipment, Long expectedGeneration, Instant now) {
		if (expectedGeneration == null) {
			return jdbc.sql("""
					insert into exception_checks (tenant_id, shipment_id, shipment_ref, due_at, generation, attempts)
					values (:t, :s, :ref, :now, 1, 0)
					on conflict (tenant_id, shipment_id) do nothing
					""").param("t", tenantId).param("s", shipment.shipmentId()).param("ref", shipment.shipmentRef())
				.param("now", utc(now))
				.update() == 1;
		}
		return jdbc.sql("""
				update exception_checks
				   set due_at = least(due_at, :now), generation = generation + 1
				 where (tenant_id, shipment_id) in (
				       select tenant_id, shipment_id from exception_checks
				        where tenant_id = :t and shipment_id = :s and generation = :g and attempts = 0
				          for update skip locked)
				""").param("t", tenantId).param("s", shipment.shipmentId()).param("g", expectedGeneration)
			.param("now", utc(now))
			.update() == 1;
	}

	/**
	 * Worker: claim the earliest due row not tried in this cycle. The only cross-tenant statement of
	 * the worker. Rows locked by another worker or writer are skipped, never waited on.
	 */
	public Optional<Claim> claimNext(Instant now, Set<String> triedThisCycle) {
		String exclusion = triedThisCycle.isEmpty() ? "" : " and (tenant_id::text || ':' || shipment_id::text) not in (:tried)";
		var spec = jdbc.sql("""
				select tenant_id, shipment_id, shipment_ref, generation, attempts
				  from exception_checks
				 where due_at is not null and due_at <= :now""" + exclusion + """

				 order by due_at, tenant_id, shipment_id
				 limit 1
				   for update skip locked
				""").param("now", utc(now));
		if (!triedThisCycle.isEmpty()) {
			spec = spec.param("tried", List.copyOf(triedThisCycle));
		}
		return spec.query((rs, n) -> new Claim(rs.getObject("tenant_id", UUID.class), rs.getObject("shipment_id", UUID.class),
				rs.getString("shipment_ref"), rs.getLong("generation"), rs.getInt("attempts")))
			.optional();
	}

	public static String claimKey(UUID tenantId, UUID shipmentId) {
		return tenantId + ":" + shipmentId;
	}

	/**
	 * Worker success (inside the claim transaction): reschedule ({@code nextDueAt}) or park (null), write
	 * the evaluation watermark, reset failure state, increment the generation.
	 */
	public void completeEvaluation(Claim claim, Instant nextDueAt, int evaluatedEventCount, int rulesVersion, Instant now) {
		int updated = jdbc.sql("""
				update exception_checks
				   set due_at = cast(:next as timestamptz), generation = generation + 1, attempts = 0, last_error = null,
				       evaluated_event_count = :count, evaluated_rules_version = :version, evaluated_at = :now
				 where tenant_id = :t and shipment_id = :s and generation = :g
				""")
			.param("next", utc(nextDueAt))
			.param("count", evaluatedEventCount)
			.param("version", rulesVersion)
			.param("now", utc(now))
			.param("t", claim.tenantId())
			.param("s", claim.shipmentId())
			.param("g", claim.generation())
			.update();
		if (updated != 1) {
			throw new IllegalStateException("Claimed queue row changed while locked: " + claimKey(claim.tenantId(), claim.shipmentId()));
		}
	}

	/**
	 * Row-specific failure bookkeeping, in its own transaction after the evaluation transaction rolled back:
	 * charges an attempt and reschedules at {@code retryAt}, or parks the row when {@code retryAt} is null
	 * (parked after failures: {@code due_at IS NULL AND attempts > 0}; a successful evaluation always resets
	 * attempts to 0). Applies only if the generation still equals the one captured at claim time; otherwise
	 * someone (ingestion, resolution, the sweep, another worker) changed the row and their newer request wins.
	 *
	 * @return true if the bookkeeping was written
	 */
	public boolean recordFailure(Claim claim, Instant now, String error, Instant retryAt) {
		return jdbc.sql("""
				update exception_checks
				   set attempts = attempts + 1, last_attempt_at = :now, last_error = :error,
				       due_at = cast(:retryAt as timestamptz), generation = generation + 1
				 where tenant_id = :t and shipment_id = :s and generation = :g
				""")
			.param("now", utc(now))
			.param("error", error)
			.param("retryAt", utc(retryAt))
			.param("t", claim.tenantId())
			.param("s", claim.shipmentId())
			.param("g", claim.generation())
			.update() == 1;
	}

	/**
	 * Infrastructure failure bookkeeping (same transaction rules as {@link #recordFailure}): the row is not
	 * charged an attempt, it is only moved to no earlier than {@code deferUntil} so it cannot stay at the
	 * head of the queue, with the error recorded.
	 *
	 * @return true if the bookkeeping was written
	 */
	public boolean deferAfterInfrastructureFailure(Claim claim, Instant now, String error, Instant deferUntil) {
		return jdbc.sql("""
				update exception_checks
				   set last_attempt_at = :now, last_error = :error, due_at = greatest(due_at, :until),
				       generation = generation + 1
				 where tenant_id = :t and shipment_id = :s and generation = :g
				""")
			.param("now", utc(now))
			.param("error", error)
			.param("until", utc(deferUntil))
			.param("t", claim.tenantId())
			.param("s", claim.shipmentId())
			.param("g", claim.generation())
			.update() == 1;
	}

	/** Read-only view of a row (tests, diagnostics). */
	public record Row(Instant dueAt, long generation, int attempts, Instant lastAttemptAt, String lastError,
			Integer evaluatedEventCount, Integer evaluatedRulesVersion, Instant evaluatedAt) {
	}

	public Optional<Row> find(UUID tenantId, UUID shipmentId) {
		return jdbc.sql("""
				select due_at, generation, attempts, last_attempt_at, last_error, evaluated_event_count,
				       evaluated_rules_version, evaluated_at
				  from exception_checks where tenant_id = :t and shipment_id = :s
				""").param("t", tenantId).param("s", shipmentId).query((rs, n) -> new Row(instant(rs.getObject("due_at", OffsetDateTime.class)),
				rs.getLong("generation"), rs.getInt("attempts"), instant(rs.getObject("last_attempt_at", OffsetDateTime.class)),
				rs.getString("last_error"), (Integer) rs.getObject("evaluated_event_count"),
				(Integer) rs.getObject("evaluated_rules_version"), instant(rs.getObject("evaluated_at", OffsetDateTime.class))))
			.optional();
	}

	private static Instant instant(OffsetDateTime t) {
		return t == null ? null : t.toInstant();
	}

}
