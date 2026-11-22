package com.deekshith.logipulse.exceptions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Schedules the worker (fixed delay, so a slow cycle never overlaps itself) and the reconciliation sweep
 * (cron in UTC, plus once at startup). Enabled unless {@code logipulse.exceptions.worker.enabled=false}
 * (the "it" test profile disables it; tests call the worker and the sweep directly with a MutableClock).
 * Multiple instances are safe: work is distributed with SKIP LOCKED.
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

		ExceptionScheduler(ExceptionWorker worker, ExceptionReconciliation reconciliation, ExceptionProperties properties) {
			this.worker = worker;
			this.reconciliation = reconciliation;
			this.properties = properties;
		}

		@Scheduled(fixedDelayString = "${logipulse.exceptions.worker.fixed-delay:PT60S}")
		void runWorker() {
			try {
				ExceptionWorker.RunResult result = worker.runOnce();
				if (result.evaluated() + result.failed() > 0) {
					log.debug("Exception worker cycle: {}", result);
				}
			}
			catch (RuntimeException e) {
				log.error("Exception worker cycle failed", e);
			}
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
				reconciliation.sweep();
			}
			catch (RuntimeException e) {
				log.error("Exception reconciliation sweep failed", e);
			}
		}

	}

}
