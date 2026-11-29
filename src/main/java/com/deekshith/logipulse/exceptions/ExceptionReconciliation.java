package com.deekshith.logipulse.exceptions;

import static com.deekshith.logipulse.common.SqlTime.utc;

import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue;
import com.deekshith.logipulse.exceptions.rules.ExceptionRules;
import com.deekshith.logipulse.exceptions.rules.ExceptionThresholds;
import com.deekshith.logipulse.shipment.state.ShipmentState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reconciliation sweep (daily and at startup). Re-enqueues only shipments whose queue state is missing or
 * stale; healthy shipments are left alone (Step 10/11, audit C4). A shipment is enqueued if
 * <ol type="a">
 * <li>it has no queue row (a missed enqueue, or data from before V4); or its queue row is not in failure
 * handling ({@code attempts = 0}), not already due ({@code due_at} NULL or in the future), and</li>
 * <li>its event set grew since the last evaluation ({@code evaluated_event_count} NULL or below the persisted
 * {@code event_count}: events written without an evaluation; this also rediscovers anomalies such as
 * INVALID_ESTIMATED_DELIVERY on terminal shipments); or</li>
 * <li>it was evaluated with an older {@link ExceptionRules#RULES_VERSION}; or</li>
 * <li>it is non-terminal and, under the <b>currently configured</b> thresholds, its next deadline as of the
 * last evaluation ({@link ExceptionRules#nextDueAt} over the persisted state, last_occurred_at and
 * expected_delivery_at) is earlier than the stored {@code due_at} (NULL = never): the row was scheduled with
 * thresholds that are no longer configured. With unchanged thresholds this recomputes the stored due_at
 * exactly, so a healthy row is never selected.</li>
 * </ol>
 * Rows backing off after a failure already have their retry scheduled, and rows parked after
 * {@code worker.max-attempts} failures ({@code due_at IS NULL AND attempts > 0}) are never retried by the sweep;
 * new events, a resolution or a manual re-queue make them due again.
 * <p>
 * Keyset batches over {@code (tenant_id, id)} (prefix of the unique shipments index): one read transaction and
 * one write transaction per batch, rows written one at a time in {@code (tenant_id, shipment_id)} order. Each
 * write is conditional on the generation the sweep read ({@link ExceptionCheckQueue#enqueueForReconciliation}),
 * so a concurrent ingestion, worker or resolution always wins, and never waits on a locked queue row. A crash
 * resumes on the next run.
 */
@Component
public class ExceptionReconciliation {

	private static final Logger log = LoggerFactory.getLogger(ExceptionReconciliation.class);

	private static final UUID NIL = new UUID(0, 0);

	private final JdbcClient jdbc;

	private final ExceptionCheckQueue queue;

	private final ExceptionProperties properties;

	private final ExceptionThresholds thresholds;

	private final Clock clock;

	private final TransactionTemplate tx;

	/** TEST SEAM (package-private): runs after a batch was read and before it is written. No-op in production. */
	private volatile Runnable beforeWrite = () -> {
	};

	ExceptionReconciliation(JdbcClient jdbc, ExceptionCheckQueue queue, ExceptionProperties properties,
			ExceptionThresholds thresholds, Clock clock, PlatformTransactionManager transactionManager) {
		this.jdbc = jdbc;
		this.queue = queue;
		this.properties = properties;
		this.thresholds = thresholds;
		this.clock = clock;
		this.tx = new TransactionTemplate(transactionManager);
		this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	}

	void setBeforeWrite(Runnable hook) {
		this.beforeWrite = hook == null ? () -> {
		} : hook;
	}

	/** A shipment row joined with its queue row (if any), as read by the sweep. */
	private record Candidate(UUID tenantId, UUID shipmentId, String shipmentRef, ShipmentState state, Instant lastOccurredAt,
			Instant expectedDeliveryAt, Long generation, Instant dueAt, Instant evaluatedAt, boolean watermarkStale) {
	}

	/** @return the number of shipments enqueued */
	public int sweep() {
		return sweep(() -> false);
	}

	/** Like {@link #sweep()}, returning early (between batches) once {@code stopRequested} is true. */
	public int sweep(BooleanSupplier stopRequested) {
		return sweep(ExceptionRules.RULES_VERSION, null, thresholds, stopRequested);
	}

	int sweep(int rulesVersion) {
		return sweep(rulesVersion, null);
	}

	/**
	 * TEST SEAM (package-private): {@code onlyTenant} limits the sweep to one tenant, so concurrency tests in
	 * the shared test database are not affected by other tests' deliberately broken shipments. Production
	 * always sweeps every tenant ({@code onlyTenant == null}).
	 */
	int sweep(int rulesVersion, UUID onlyTenant) {
		return sweep(rulesVersion, onlyTenant, thresholds, () -> false);
	}

	/** TEST SEAM (package-private): sweep as if {@code configured} were the configured thresholds. */
	int sweep(int rulesVersion, UUID onlyTenant, ExceptionThresholds configured) {
		return sweep(rulesVersion, onlyTenant, configured, () -> false);
	}

	private int sweep(int rulesVersion, UUID onlyTenant, ExceptionThresholds configured, BooleanSupplier stopRequested) {
		int batchSize = properties.getReconciliation().getBatchSize();
		String tenantFilter = onlyTenant == null ? "" : " and s.tenant_id = :onlyTenant";
		UUID lastTenant = NIL;
		UUID lastShipment = NIL;
		int enqueued = 0;
		while (!stopRequested.getAsBoolean()) {
			UUID afterTenant = lastTenant;
			UUID afterShipment = lastShipment;
			Instant now = clock.instant();
			List<Candidate> batch = tx.execute(status -> {
				var spec = jdbc.sql("""
					select s.tenant_id, s.id, s.shipment_ref, s.state, s.last_occurred_at, s.expected_delivery_at,
					       c.generation, c.due_at, c.evaluated_at,
					       ( c.evaluated_event_count is null or c.evaluated_event_count < s.event_count
					         or c.evaluated_rules_version < :rulesVersion ) as watermark_stale
					  from shipments s
					  left join exception_checks c on c.tenant_id = s.tenant_id and c.shipment_id = s.id
					 where (s.tenant_id, s.id) > (:afterTenant, :afterShipment)""" + tenantFilter + """

					   and ( c.shipment_id is null
					      or ( c.attempts = 0
					       and ( c.due_at is null or c.due_at > :now )
					       and ( c.evaluated_event_count is null or c.evaluated_event_count < s.event_count
					          or c.evaluated_rules_version < :rulesVersion
					          or s.state not in ('DELIVERED', 'RETURNED', 'CANCELLED') ) ) )
					 order by s.tenant_id, s.id
					 limit :limit
					""");
				if (onlyTenant != null) {
					spec = spec.param("onlyTenant", onlyTenant);
				}
				return spec
					.param("afterTenant", afterTenant)
					.param("afterShipment", afterShipment)
					.param("rulesVersion", rulesVersion)
					.param("now", utc(now))
					.param("limit", batchSize)
					.query((rs, n) -> candidate(rs))
					.list();
			});
			if (batch == null || batch.isEmpty()) {
				break;
			}
			List<Candidate> due = batch.stream().filter(c -> needsEvaluation(c, configured)).toList();
			beforeWrite.run();
			Integer written = tx.execute(status -> {
				int count = 0;
				for (Candidate c : due) {
					if (queue.enqueueForReconciliation(c.tenantId(), new ExceptionCheckQueue.ShipmentKey(c.shipmentId(), c.shipmentRef()),
							c.generation(), now)) {
						count++;
					}
				}
				return count;
			});
			enqueued += written == null ? 0 : written;
			Candidate last = batch.get(batch.size() - 1);
			lastTenant = last.tenantId();
			lastShipment = last.shipmentId();
			if (batch.size() < batchSize) {
				break;
			}
		}
		log.info("Exception reconciliation enqueued {} shipment(s)", enqueued);
		return enqueued;
	}

	/** Conditions (a) to (d) of the class documentation; the SQL has already applied the attempts/due filter. */
	static boolean needsEvaluation(Candidate c, ExceptionThresholds configured) {
		if (c.generation() == null || c.watermarkStale()) {
			return true; // (a), (b), (c)
		}
		if (c.state().isTerminal() || c.evaluatedAt() == null) {
			return false;
		}
		Optional<Instant> next = ExceptionRules.nextDueAt(c.state(), c.lastOccurredAt(), c.expectedDeliveryAt(), c.evaluatedAt(),
				configured);
		return next.isPresent() && (c.dueAt() == null || next.get().isBefore(c.dueAt())); // (d)
	}

	private static Candidate candidate(ResultSet rs) throws SQLException {
		long generation = rs.getLong("generation");
		Long gen = rs.wasNull() ? null : generation;
		return new Candidate(rs.getObject("tenant_id", UUID.class), rs.getObject("id", UUID.class), rs.getString("shipment_ref"),
				ShipmentState.valueOf(rs.getString("state")), instant(rs.getObject("last_occurred_at", OffsetDateTime.class)),
				instant(rs.getObject("expected_delivery_at", OffsetDateTime.class)), gen,
				instant(rs.getObject("due_at", OffsetDateTime.class)), instant(rs.getObject("evaluated_at", OffsetDateTime.class)),
				rs.getBoolean("watermark_stale"));
	}

	private static Instant instant(OffsetDateTime t) {
		return t == null ? null : t.toInstant();
	}

}
