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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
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
 * <h2>Tx B (retry bookkeeping; separate transaction)</h2>
 * Runs only after Tx A was rolled back (TransactionTemplate rolls back before rethrowing). Writes
 * attempts, last_attempt_at, last_error and a backoff due_at <b>only if the generation is unchanged</b>;
 * if ingestion, a resolution, the sweep or another worker changed the row meanwhile, their newer request
 * wins. If Tx B itself fails, nothing persists, the row keeps its old state and is not claimed again in
 * this cycle; the cycle aborts after {@value #MAX_CONSECUTIVE_FAILURES} consecutive failures.
 * <p>
 * The worker never waits on queue or shipment rows, so it cannot deadlock with ingestion or the
 * lifecycle API. It only opens records and never changes their status (no automatic resolution).
 */
@Component
public class ExceptionWorker {

	private static final Logger log = LoggerFactory.getLogger(ExceptionWorker.class);

	static final int MAX_CONSECUTIVE_FAILURES = 3;

	static final int ERROR_LOG_FROM_ATTEMPT = 5;

	static final Duration MAX_BACKOFF = Duration.ofMinutes(60);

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

	/** Totals of one cycle. */
	public record RunResult(int evaluated, int skipped, int failed, int opened, int cleared, boolean aborted) {
	}

	private record Step(boolean claimed, boolean skipped, int opened, int cleared) {

		static final Step NOTHING_DUE = new Step(false, false, 0, 0);

	}

	/** One cycle: up to batch-size claims. Safe to run concurrently in any number of instances. */
	public RunResult runOnce() {
		Set<String> tried = new HashSet<>();
		int evaluated = 0;
		int skipped = 0;
		int failed = 0;
		int opened = 0;
		int cleared = 0;
		int consecutiveFailures = 0;
		boolean aborted = false;
		for (int i = 0; i < properties.getWorker().getBatchSize(); i++) {
			AtomicReference<Claim> claimed = new AtomicReference<>();
			try {
				Step step = tx.execute(status -> evaluateNext(tried, claimed));
				if (step == null || !step.claimed()) {
					break;
				}
				consecutiveFailures = 0;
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
				consecutiveFailures++;
				Claim claim = claimed.get();
				if (claim != null) {
					handleFailure(claim, failure);
				}
				else {
					log.error("Exception worker could not claim work", failure);
				}
				if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
					aborted = true;
					log.error("Exception worker cycle aborted after {} consecutive failures", consecutiveFailures);
					break;
				}
			}
		}
		return new RunResult(evaluated, skipped, failed, opened, cleared, aborted);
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

	private void handleFailure(Claim claim, RuntimeException failure) {
		int attempt = claim.attempts() + 1;
		boolean severe = failure instanceof StoredEventIntegrityException || attempt >= ERROR_LOG_FROM_ATTEMPT;
		if (severe) {
			log.error("Exception evaluation failed for shipment {} (tenant {}), attempt {}", claim.shipmentId(),
					claim.tenantId(), attempt, failure);
		}
		else {
			log.warn("Exception evaluation failed for shipment {} (tenant {}), attempt {}: {}", claim.shipmentId(),
					claim.tenantId(), attempt, describe(failure));
		}
		beforeRetryBookkeeping.run();
		try {
			Boolean written = tx.execute(status -> {
				Instant now = clock.instant();
				return queue.recordFailure(claim, now, describe(failure), now.plus(backoff(attempt)));
			});
			if (!Boolean.TRUE.equals(written)) {
				log.info("Retry bookkeeping for shipment {} skipped: the queue row changed since it was claimed",
						claim.shipmentId());
			}
		}
		catch (RuntimeException bookkeepingFailure) {
			log.error("Retry bookkeeping failed for shipment {}; the row keeps its previous state", claim.shipmentId(),
					bookkeepingFailure);
		}
	}

	/** min(2^attempt minutes, 60 minutes). */
	static Duration backoff(int attempt) {
		if (attempt >= 6) {
			return MAX_BACKOFF;
		}
		Duration d = Duration.ofMinutes(1L << attempt);
		return d.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : d;
	}

	/** Class and message only (never payloads), truncated to the column size. */
	static String describe(Throwable failure) {
		String text = failure.getClass().getSimpleName() + ": " + failure.getMessage();
		return text.length() <= 500 ? text : text.substring(0, 500);
	}

}
