package com.deekshith.logipulse.exceptions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Schedules the worker and the reconciliation sweep (cron in UTC, plus once at startup). Enabled unless
 * {@code logipulse.exceptions.worker.enabled=false} (the "it" test profile disables it; tests call the worker
 * and the sweep directly with a MutableClock). Multiple instances are safe: work is distributed with SKIP
 * LOCKED.
 * <p>
 * Each worker invocation {@linkplain ExceptionWorker#drain drains} due work in batches for up to
 * {@code worker.max-run-duration}; the next one starts {@code worker.fixed-delay} after it returned (fixed
 * delay, so an invocation never overlaps itself; an in-instance guard also refuses a concurrent one, e.g. with
 * a larger scheduler pool). On context close a stop flag makes a running drain and sweep return after the row
 * or batch in progress; {@code spring.task.scheduling.shutdown.await-termination} lets that finish before the
 * connection pool closes.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnBooleanProperty(name = "logipulse.exceptions.worker.enabled", matchIfMissing = true)
class ExceptionSchedulingConfiguration {

	@Bean
	ExceptionScheduler exceptionScheduler(ExceptionWorker worker, ExceptionReconciliation reconciliation,
			ExceptionProperties properties) {
		return new ExceptionScheduler(worker, reconciliation, properties);
	}

	static class ExceptionScheduler {

		private static final Logger log = LoggerFactory.getLogger(ExceptionScheduler.class);

		private final ExceptionWorker worker;

		private final ExceptionReconciliation reconciliation;

		private final ExceptionProperties properties;

		private final AtomicBoolean running = new AtomicBoolean();

		private volatile boolean stopping;

		ExceptionScheduler(ExceptionWorker worker, ExceptionReconciliation reconciliation, ExceptionProperties properties) {
			this.worker = worker;
			this.reconciliation = reconciliation;
			this.properties = properties;
		}

		@Scheduled(fixedDelayString = "${logipulse.exceptions.worker.fixed-delay:PT10S}")
		void runWorker() {
			if (stopping || !running.compareAndSet(false, true)) {
				return;
			}
			try {
				ExceptionWorker.DrainResult result = worker.drain(() -> stopping);
				if (result.evaluated() + result.failed() + result.skipped() > 0) {
					log.debug("Exception worker invocation: {}", result);
				}
			}
			catch (RuntimeException e) {
				log.error("Exception worker invocation failed", e);
			}
			finally {
				running.set(false);
			}
		}

		/** Published before lifecycle beans stop and before beans (the connection pool) are destroyed. */
		@EventListener(ContextClosedEvent.class)
		void onContextClosed() {
			stopping = true;
		}

		@Scheduled(cron = "${logipulse.exceptions.reconciliation.cron:0 0 3 * * *}", zone = "UTC")
		void runReconciliation() {
			sweepSafely();
		}

		@EventListener(ApplicationReadyEvent.class)
		void reconcileOnStartup() {
			if (properties.getReconciliation().isOnStartup()) {
				sweepSafely();
			}
		}

		private void sweepSafely() {
			try {
				reconciliation.sweep(() -> stopping);
			}
			catch (RuntimeException e) {
				log.error("Exception reconciliation sweep failed", e);
			}
		}

	}

}
