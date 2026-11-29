package com.deekshith.logipulse.exceptions;

import com.deekshith.logipulse.exceptions.rules.ExceptionThresholds;
import com.deekshith.logipulse.shipment.state.ShipmentState;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code logipulse.exceptions.*} configuration. Thresholds are overrides on top of the approved
 * defaults ({@link ExceptionThresholds#defaults()}); the merged result is validated at startup, so an
 * invalid value fails the application instead of silently disabling a rule.
 *
 * <pre>
 * logipulse.exceptions.stalled.in-transit=36h       # any non-terminal state
 * logipulse.exceptions.late-grace=30m
 * logipulse.exceptions.worker.enabled=true          # false in the "it" test profile
 * logipulse.exceptions.worker.fixed-delay=PT10S       # pause between worker invocations
 * logipulse.exceptions.worker.max-run-duration=PT50S  # budget of one invocation (it drains several batches)
 * logipulse.exceptions.worker.batch-size=100
 * logipulse.exceptions.worker.max-attempts=5        # row-specific failures before a check is parked
 * logipulse.exceptions.reconciliation.cron=0 0 3 * * *   # UTC
 * logipulse.exceptions.reconciliation.on-startup=true
 * logipulse.exceptions.reconciliation.batch-size=1000
 * </pre>
 */
@ConfigurationProperties("logipulse.exceptions")
public class ExceptionProperties {

	private Map<ShipmentState, Duration> stalled = new EnumMap<>(ShipmentState.class);

	private Duration lateGrace;

	private final Worker worker = new Worker();

	private final Reconciliation reconciliation = new Reconciliation();

	public Map<ShipmentState, Duration> getStalled() {
		return stalled;
	}

	public void setStalled(Map<ShipmentState, Duration> stalled) {
		this.stalled = stalled;
	}

	public Duration getLateGrace() {
		return lateGrace;
	}

	public void setLateGrace(Duration lateGrace) {
		this.lateGrace = lateGrace;
	}

	public Worker getWorker() {
		return worker;
	}

	public Reconciliation getReconciliation() {
		return reconciliation;
	}

	/** Defaults with configured overrides applied; throws IllegalArgumentException if invalid. */
	public ExceptionThresholds thresholds() {
		ExceptionThresholds defaults = ExceptionThresholds.defaults();
		Map<ShipmentState, Duration> merged = new EnumMap<>(defaults.stalled());
		merged.putAll(stalled);
		return new ExceptionThresholds(merged, lateGrace == null ? defaults.lateGrace() : lateGrace);
	}

	public static class Worker {

		private boolean enabled = true;

		private Duration fixedDelay = Duration.ofSeconds(10);

		private Duration maxRunDuration = Duration.ofSeconds(50);

		private int batchSize = 100;

		private int maxAttempts = 5;

		public boolean isEnabled() {
			return enabled;
		}

		public void setEnabled(boolean enabled) {
			this.enabled = enabled;
		}

		public Duration getFixedDelay() {
			return fixedDelay;
		}

		public void setFixedDelay(Duration fixedDelay) {
			this.fixedDelay = fixedDelay;
		}

		public Duration getMaxRunDuration() {
			return maxRunDuration;
		}

		public void setMaxRunDuration(Duration maxRunDuration) {
			if (maxRunDuration == null || maxRunDuration.isNegative() || maxRunDuration.isZero()) {
				throw new IllegalArgumentException("worker.max-run-duration must be positive");
			}
			this.maxRunDuration = maxRunDuration;
		}

		public int getBatchSize() {
			return batchSize;
		}

		public void setBatchSize(int batchSize) {
			if (batchSize < 1) {
				throw new IllegalArgumentException("worker.batch-size must be >= 1");
			}
			this.batchSize = batchSize;
		}

		public int getMaxAttempts() {
			return maxAttempts;
		}

		public void setMaxAttempts(int maxAttempts) {
			if (maxAttempts < 1) {
				throw new IllegalArgumentException("worker.max-attempts must be >= 1");
			}
			this.maxAttempts = maxAttempts;
		}

	}

	public static class Reconciliation {

		private String cron = "0 0 3 * * *";

		private boolean onStartup = true;

		private int batchSize = 1000;

		public String getCron() {
			return cron;
		}

		public void setCron(String cron) {
			this.cron = cron;
		}

		public boolean isOnStartup() {
			return onStartup;
		}

		public void setOnStartup(boolean onStartup) {
			this.onStartup = onStartup;
		}

		public int getBatchSize() {
			return batchSize;
		}

		public void setBatchSize(int batchSize) {
			if (batchSize < 1) {
				throw new IllegalArgumentException("reconciliation.batch-size must be >= 1");
			}
			this.batchSize = batchSize;
		}

	}

}
