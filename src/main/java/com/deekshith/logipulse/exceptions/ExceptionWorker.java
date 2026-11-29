package com.deekshith.logipulse.exceptions;

import com.deekshith.logipulse.event.EventLogReader;
import com.deekshith.logipulse.event.StoredEventIntegrityException;
import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue;
import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue.Claim;
import com.deekshith.logipulse.exceptions.rules.ActiveRecord;
import com.deekshith.logipulse.exceptions.rules.Candidate;
import com.deekshith.logipulse.exceptions.rules.Evaluation;
import com.deekshith.logipulse.exceptions.rules.ExceptionRules;
import com.deekshith.logipulse.exceptions.rules.ExceptionThresholds;
import com.deekshith.logipulse.exceptions.rules.IdentifiedEvent;
import com.deekshith.logipulse.shipment.ShipmentRepository;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Exception worker: evaluates due shipments, one shipment per transaction.
 * <h2>Tx A (claim, evaluate, write, reschedule; REQUIRES_NEW)</h2>
 * <ol>
 * <li>Claim the earliest due queue row ({@code FOR UPDATE SKIP LOCKED}); capture its generation.</li>
 * <li>Share-lock the shipment ({@code FOR SHARE SKIP LOCKED}); if ingestion holds it, commit without
 * writing: the row stays due (ingestion re-enqueues it anyway).</li>
 * <li>Read the event log (payload hashes verified) and the active records; run the pure
 * {@link ExceptionRules#evaluate}.</li>
 * <li>Open candidates ({@code ON CONFLICT DO NOTHING}; the database's episode key and one-active index are
 * authoritative), set condition_cleared_at once where a condition ended.</li>
 * <li>Reschedule or park the row, write the watermark, increment the generation.</li>
 * </ol>
 * <h2>Tx B (failure bookkeeping; separate transaction)</h2>
 * Runs only after Tx A was rolled back (TransactionTemplate rolls back before rethrowing) and writes
 * <b>only if the generation is unchanged</b>; if ingestion, a resolution, the sweep or another worker
 * changed the row meanwhile, their newer request wins. What it writes depends on {@link #classify}:
 * <ul>
 * <li><b>Row-specific failure</b> (the shipment's own data or its evaluation failed): the row is charged
 * an attempt and backs off ({@link #backoff}), or is <b>parked</b> ({@code due_at} NULL, attempts &gt; 0,
 * last_error kept) once it reaches {@code worker.max-attempts}. The cycle continues with other rows.</li>
 * <li><b>Infrastructure failure</b> (no claim, connection or resource errors, transaction failures): the
 * row is only deferred by {@link #INFRASTRUCTURE_DEFER}, attempts unchanged, so an outage never parks
 * healthy shipments. The cycle aborts after {@value #MAX_CONSECUTIVE_INFRA_FAILURES} consecutive
 * infrastructure failures. A failed Tx B also counts as one (the database is not healthy).</li>
 * </ul>
 * A row is never claimed twice in one cycle. A parked row is evaluated again only after new events
 * (attempts reset), a resolution (one more attempt) or a manual re-queue; the reconciliation sweep leaves
 * rows with attempts &gt; 0 alone.
 * <p>
 * The worker never waits on queue or shipment rows, so it cannot deadlock with ingestion or the
 * lifecycle API. It only opens records and never changes their status (no automatic resolution).
 */
@Component
public class ExceptionWorker {

	private static final Logger log = LoggerFactory.getLogger(ExceptionWorker.class);

	static final int MAX_CONSECUTIVE_INFRA_FAILURES = 3;

	static final Duration MAX_BACKOFF = Duration.ofMinutes(60);

	static final Duration INFRASTRUCTURE_DEFER = Duration.ofMinutes(2);

	/** SQLState classes that mean the database or the connection, not the row: 08, 53, 57, 58. */
	private static final Set<String> INFRASTRUCTURE_SQLSTATE_CLASSES = Set.of("08", "53", "57", "58");

	/** How a failure is handled: see the class documentation. */
	enum FailureKind {
		INFRASTRUCTURE, ROW
	}

	/** What Tx B did. */
	private enum Bookkeeping {
		RESCHEDULED, PARKED, DEFERRED, SUPERSEDED, FAILED
	}

	private final ExceptionCheckQueue queue;

	private final ExceptionRecordRepository records;

	private final ShipmentRepository shipments;

	private final EventLogReader eventLog;

	private final ExceptionThresholds thresholds;

	private final ExceptionProperties properties;

	private final Clock clock;

	private final JsonMapper jsonMapper;

	private final TransactionTemplate tx;

	/** TEST SEAM (package-private): runs after Tx A rolled back and before Tx B. No-op in production. */
	private volatile Runnable beforeRetryBookkeeping = () -> {
	};

	/**
	 * TEST SEAM (package-private): monotonic time source for {@link #drain}'s budget, in nanoseconds. Never the
	 * application {@link Clock}: the budget is elapsed run time, unaffected by wall-clock changes.
	 */
	private volatile LongSupplier ticker = System::nanoTime;

	ExceptionWorker(ExceptionCheckQueue queue, ExceptionRecordRepository records, ShipmentRepository shipments,
			EventLogReader eventLog, ExceptionThresholds thresholds, ExceptionProperties properties, Clock clock,
			JsonMapper jsonMapper, PlatformTransactionManager transactionManager) {
		this.queue = queue;
		this.records = records;
		this.shipments = shipments;
		this.eventLog = eventLog;
		this.thresholds = thresholds;
		this.properties = properties;
		this.clock = clock;
		this.jsonMapper = jsonMapper;
		this.tx = new TransactionTemplate(transactionManager);
		this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	}

	void setBeforeRetryBookkeeping(Runnable hook) {
		this.beforeRetryBookkeeping = hook == null ? () -> {
		} : hook;
	}

	void setTicker(LongSupplier ticker) {
		this.ticker = ticker == null ? System::nanoTime : ticker;
	}

	/** Totals of one cycle. */
	public record RunResult(int evaluated, int skipped, int failed, int opened, int cleared, int parked, int deferred,
			boolean aborted) {
	}

	/** Why {@link #drain} returned. */
	public enum StopReason {
		/** A batch found no more due work. */
		NO_WORK,
		/** {@code worker.max-run-duration} elapsed; due work may remain for the next invocation. */
		BUDGET,
		/** A batch aborted after consecutive infrastructure failures. */
		ABORTED,
		/** Shutdown was requested or the thread was interrupted. */
		STOPPED
	}

	/** Totals of one {@link #drain} invocation. */
	public record DrainResult(int batches, int evaluated, int skipped, int failed, int opened, int cleared, int parked,
			int deferred, StopReason stopReason) {
	}

	private enum BatchEnd {
		NOTHING_DUE, FULL, ABORTED, HALTED
	}

	private record Batch(RunResult result, BatchEnd end) {
	}

	private record Step(boolean claimed, boolean skipped, int opened, int cleared) {

		static final Step NOTHING_DUE = new Step(false, false, 0, 0);

	}

	/**
	 * Drains due work in consecutive batches (each one {@link #runOnce}-style cycle) until a batch finds nothing
	 * more due, a batch aborts on infrastructure failures, {@code worker.max-run-duration} has elapsed, or
	 * {@code stopRequested} / a thread interrupt asks it to stop. The budget and stop conditions are checked
	 * before every claim, never inside a transaction: the row in progress always commits or rolls back
	 * normally. One shipment and one connection at a time; safe to run concurrently in any number of instances.
	 */
	public DrainResult drain(BooleanSupplier stopRequested) {
		long start = ticker.getAsLong();
		long budget = properties.getWorker().getMaxRunDuration().toNanos();
		BooleanSupplier halted = () -> stopRequested.getAsBoolean() || Thread.currentThread().isInterrupted();
		BooleanSupplier mayClaim = () -> !halted.getAsBoolean() && ticker.getAsLong() - start < budget;
		int batches = 0;
		int evaluated = 0;
		int skipped = 0;
		int failed = 0;
		int opened = 0;
		int cleared = 0;
		int parked = 0;
		int deferred = 0;
		StopReason reason;
		while (true) {
			Batch batch = runBatch(mayClaim);
			RunResult r = batch.result();
			batches++;
			evaluated += r.evaluated();
			skipped += r.skipped();
			failed += r.failed();
			opened += r.opened();
			cleared += r.cleared();
			parked += r.parked();
			deferred += r.deferred();
			if (batch.end() == BatchEnd.NOTHING_DUE) {
				reason = StopReason.NO_WORK;
				break;
			}
			if (batch.end() == BatchEnd.ABORTED) {
				reason = StopReason.ABORTED;
				break;
			}
			if (batch.end() == BatchEnd.HALTED) {
				reason = halted.getAsBoolean() ? StopReason.STOPPED : StopReason.BUDGET;
				break;
			}
		}
		return new DrainResult(batches, evaluated, skipped, failed, opened, cleared, parked, deferred, reason);
	}

	/** One cycle: up to batch-size claims. Safe to run concurrently in any number of instances. */
	public RunResult runOnce() {
		return runBatch(() -> true).result();
	}

	private Batch runBatch(BooleanSupplier mayClaim) {
		Set<String> tried = new HashSet<>();
		int evaluated = 0;
		int skipped = 0;
		int failed = 0;
		int opened = 0;
		int cleared = 0;
		int parked = 0;
		int deferred = 0;
		int consecutiveInfraFailures = 0;
		boolean aborted = false;
		BatchEnd end = BatchEnd.FULL;
		for (int i = 0; i < properties.getWorker().getBatchSize(); i++) {
			if (!mayClaim.getAsBoolean()) {
				end = BatchEnd.HALTED;
				break;
			}
			AtomicReference<Claim> claimed = new AtomicReference<>();
			try {
				Step step = tx.execute(status -> evaluateNext(tried, claimed));
				if (step == null || !step.claimed()) {
					end = BatchEnd.NOTHING_DUE;
					break;
				}
				consecutiveInfraFailures = 0;
				if (step.skipped()) {
					skipped++;
				}
				else {
					evaluated++;
					opened += step.opened();
					cleared += step.cleared();
				}
			}
			catch (RuntimeException failure) {
				// Tx A has been rolled back at this point: none of its writes persist, its locks are released.
				failed++;
				Claim claim = claimed.get();
				boolean infrastructure;
				if (claim == null) {
					log.error("Exception worker could not claim work: {}", describe(failure));
					log.debug("Claim failure", failure);
					infrastructure = true;
				}
				else {
					FailureKind kind = classify(failure);
					Bookkeeping outcome = handleFailure(claim, kind, failure);
					parked += outcome == Bookkeeping.PARKED ? 1 : 0;
					deferred += outcome == Bookkeeping.DEFERRED ? 1 : 0;
					infrastructure = kind == FailureKind.INFRASTRUCTURE || outcome == Bookkeeping.FAILED;
				}
				if (!infrastructure) {
					consecutiveInfraFailures = 0; // Tx B worked: the database is healthy, only this row is broken
				}
				else if (++consecutiveInfraFailures >= MAX_CONSECUTIVE_INFRA_FAILURES) {
					aborted = true;
					end = BatchEnd.ABORTED;
					log.error("Exception worker cycle aborted after {} consecutive infrastructure failures", consecutiveInfraFailures);
					break;
				}
			}
		}
		return new Batch(new RunResult(evaluated, skipped, failed, opened, cleared, parked, deferred, aborted), end);
	}

	private Step evaluateNext(Set<String> tried, AtomicReference<Claim> claimed) {
		Instant now = clock.instant();
		Optional<Claim> next = queue.claimNext(now, tried);
		if (next.isEmpty()) {
			return Step.NOTHING_DUE;
		}
		Claim claim = next.get();
		claimed.set(claim);
		tried.add(ExceptionCheckQueue.claimKey(claim.tenantId(), claim.shipmentId()));

		Optional<Integer> persistedEventCount = shipments.tryShareLock(claim.tenantId(), claim.shipmentId());
		if (persistedEventCount.isEmpty()) {
			return new Step(true, true, 0, 0); // ingestion is writing it; it stays due
		}

		List<IdentifiedEvent> events = eventLog.read(claim.tenantId(), claim.shipmentId())
			.stream()
			.map(e -> new IdentifiedEvent(e.id(), e.event()))
			.toList();
		List<ActiveRecord> active = records.activeRecords(claim.tenantId(), claim.shipmentId());
		Evaluation evaluation = ExceptionRules.evaluate(events, active, now, thresholds);
		if (evaluation.evaluatedEventCount() != persistedEventCount.get()) {
			// Rules are evaluated on the event log itself, so the result is still correct; the persisted
			// projection is stale, which means some writer bypassed ingestion (rule R6).
			log.warn("Shipment {} projection event_count {} differs from its event log ({} events)", claim.shipmentId(),
					persistedEventCount.get(), evaluation.evaluatedEventCount());
		}

		int opened = 0;
		for (Candidate candidate : evaluation.candidates()) {
			if (candidate.disposition() != Candidate.Disposition.INSERT) {
				continue; // already active, or blocked by another active episode until it is resolved
			}
			if (records.openIfAbsent(claim.tenantId(), claim.shipmentId(), claim.shipmentRef(), candidate.type(),
					candidate.detectionKey(), jsonMapper.writeValueAsString(candidate.details()), now)) {
				opened++;
				log.info("Opened {} exception {} for shipment {} (tenant {})", candidate.type(), candidate.detectionKey(),
						claim.shipmentRef(), claim.tenantId());
			}
		}
		int cleared = 0;
		for (UUID recordId : evaluation.conditionEnded()) {
			if (records.markConditionCleared(claim.tenantId(), recordId, now)) {
				cleared++;
			}
		}
		queue.completeEvaluation(claim, evaluation.nextDueAt().orElse(null), evaluation.evaluatedEventCount(),
				evaluation.rulesVersion(), now);
		return new Step(true, false, opened, cleared);
	}

	private Bookkeeping handleFailure(Claim claim, FailureKind kind, RuntimeException failure) {
		String error = describe(failure);
		log.debug("Exception evaluation failure for shipment {}", claim.shipmentId(), failure);
		int attempt = claim.attempts() + 1;
		int maxAttempts = properties.getWorker().getMaxAttempts();
		boolean park = kind == FailureKind.ROW && attempt >= maxAttempts;
		if (kind == FailureKind.INFRASTRUCTURE) {
			log.warn("Exception evaluation for shipment {} (tenant {}) hit an infrastructure failure, deferring: {}",
					claim.shipmentId(), claim.tenantId(), error);
		}
		else if (!park && failure instanceof StoredEventIntegrityException) {
			log.error("Exception evaluation failed for shipment {} (tenant {}), attempt {} of {}: {}", claim.shipmentId(),
					claim.tenantId(), attempt, maxAttempts, error);
		}
		else if (!park) {
			log.warn("Exception evaluation failed for shipment {} (tenant {}), attempt {} of {}: {}", claim.shipmentId(),
					claim.tenantId(), attempt, maxAttempts, error);
		}
		beforeRetryBookkeeping.run();
		try {
			Boolean written = tx.execute(status -> {
				Instant now = clock.instant();
				if (kind == FailureKind.INFRASTRUCTURE) {
					return queue.deferAfterInfrastructureFailure(claim, now, error, now.plus(INFRASTRUCTURE_DEFER));
				}
				return queue.recordFailure(claim, now, error, park ? null : now.plus(backoff(attempt)));
			});
			if (!Boolean.TRUE.equals(written)) {
				log.info("Failure bookkeeping for shipment {} skipped: the queue row changed since it was claimed",
						claim.shipmentId());
				return Bookkeeping.SUPERSEDED;
			}
			if (park) {
				log.error("Exception check for shipment {} (tenant {}) parked after {} failed attempts: {}. It is evaluated "
						+ "again after new events, a resolution or a manual re-queue", claim.shipmentId(), claim.tenantId(),
						attempt, error);
				return Bookkeeping.PARKED;
			}
			return kind == FailureKind.INFRASTRUCTURE ? Bookkeeping.DEFERRED : Bookkeeping.RESCHEDULED;
		}
		catch (RuntimeException bookkeepingFailure) {
			log.error("Failure bookkeeping failed for shipment {}; the row keeps its previous state: {}", claim.shipmentId(),
					describe(bookkeepingFailure));
			log.debug("Bookkeeping failure", bookkeepingFailure);
			return Bookkeeping.FAILED;
		}
	}

	/**
	 * Infrastructure: a transaction-infrastructure, transient, recoverable or resource-failure exception, or an
	 * SQLState of class 08 (connection), 53 (insufficient resources), 57 (operator intervention, e.g. shutdown)
	 * or 58 (system error) anywhere in the cause chain. Everything else that fails after a successful claim
	 * (stored-event integrity, constraint violations, rule or serialization errors) is row-specific.
	 */
	static FailureKind classify(Throwable failure) {
		int depth = 0;
		for (Throwable t = failure; t != null && depth < 32; t = t.getCause(), depth++) {
			if (t instanceof TransactionException || t instanceof TransientDataAccessException
					|| t instanceof RecoverableDataAccessException || t instanceof DataAccessResourceFailureException
					|| t instanceof SQLTransientException || t instanceof SQLRecoverableException
					|| t instanceof SQLNonTransientConnectionException) {
				return FailureKind.INFRASTRUCTURE;
			}
			if (t instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().length() >= 2
					&& INFRASTRUCTURE_SQLSTATE_CLASSES.contains(sql.getSQLState().substring(0, 2))) {
				return FailureKind.INFRASTRUCTURE;
			}
		}
		return FailureKind.ROW;
	}

	/** min(2^attempt minutes, 60 minutes). */
	static Duration backoff(int attempt) {
		if (attempt >= 6) {
			return MAX_BACKOFF;
		}
		Duration d = Duration.ofMinutes(1L << attempt);
		return d.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : d;
	}

	/**
	 * Class, SQLState and the first line of the most specific message, truncated to the column size. For a
	 * database error that is the server's primary message only: the SQL text and the server's Detail lines
	 * (which can quote row values, e.g. "Failing row contains ...") are dropped. Never payloads or keys.
	 */
	static String describe(Throwable failure) {
		SQLException sql = null;
		int depth = 0;
		for (Throwable t = failure; t != null && depth < 32; t = t.getCause(), depth++) {
			if (t instanceof SQLException e) {
				sql = e;
			}
		}
		String message = sql != null ? sql.getMessage() : failure.getMessage();
		String firstLine = message == null ? "" : message.lines().findFirst().orElse("").strip();
		String state = sql != null && sql.getSQLState() != null ? " [" + sql.getSQLState() + "]" : "";
		String text = failure.getClass().getSimpleName() + state + ": " + firstLine;
		return text.length() <= 500 ? text : text.substring(0, 500);
	}

}
