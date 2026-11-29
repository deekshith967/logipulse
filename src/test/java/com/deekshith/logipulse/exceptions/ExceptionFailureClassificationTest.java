package com.deekshith.logipulse.exceptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.event.StoredEventIntegrityException;
import com.deekshith.logipulse.exceptions.ExceptionWorker.FailureKind;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Step 10 (C3): which failures stop the worker cycle, and what is logged and stored about them. */
class ExceptionFailureClassificationTest {

	static UncategorizedSQLException sql(String sqlState, String message) {
		return new UncategorizedSQLException("PreparedStatementCallback", "update exception_checks\n   set due_at = ?",
				new SQLException(message, sqlState));
	}

	@Test
	void connectionResourceAndTransactionFailuresAreInfrastructure() {
		assertThat(ExceptionWorker.classify(new CannotCreateTransactionException("no connection"))).isEqualTo(FailureKind.INFRASTRUCTURE);
		assertThat(ExceptionWorker.classify(new TransactionSystemException("commit failed"))).isEqualTo(FailureKind.INFRASTRUCTURE);
		assertThat(ExceptionWorker.classify(new DataAccessResourceFailureException("gone"))).isEqualTo(FailureKind.INFRASTRUCTURE);
		assertThat(ExceptionWorker.classify(new QueryTimeoutException("slow"))).isEqualTo(FailureKind.INFRASTRUCTURE);
		assertThat(ExceptionWorker.classify(new CannotAcquireLockException("lock"))).isEqualTo(FailureKind.INFRASTRUCTURE);
		assertThat(ExceptionWorker.classify(new RuntimeException(new SQLTransientConnectionException("pool exhausted"))))
			.isEqualTo(FailureKind.INFRASTRUCTURE);
		assertThat(ExceptionWorker.classify(sql("08006", "connection failure"))).isEqualTo(FailureKind.INFRASTRUCTURE);
		assertThat(ExceptionWorker.classify(sql("53300", "too many connections"))).isEqualTo(FailureKind.INFRASTRUCTURE);
		assertThat(ExceptionWorker.classify(sql("57P01", "terminating connection due to administrator command")))
			.isEqualTo(FailureKind.INFRASTRUCTURE);
		assertThat(ExceptionWorker.classify(sql("58030", "io error"))).isEqualTo(FailureKind.INFRASTRUCTURE);
	}

	@Test
	void dataIntegrityRuleAndSerializationFailuresAreRowSpecific() {
		JacksonException jackson = null;
		try {
			JsonMapper.builder().build().readTree("{");
		}
		catch (JacksonException e) {
			jackson = e;
		}
		assertThat(jackson).isNotNull();
		assertThat(ExceptionWorker.classify(new StoredEventIntegrityException("payload hash mismatch"))).isEqualTo(FailureKind.ROW);
		assertThat(ExceptionWorker.classify(new DataIntegrityViolationException("check"))).isEqualTo(FailureKind.ROW);
		assertThat(ExceptionWorker.classify(sql("23514", "check violation"))).isEqualTo(FailureKind.ROW);
		assertThat(ExceptionWorker.classify(sql("P0001", "raised by a trigger"))).isEqualTo(FailureKind.ROW);
		assertThat(ExceptionWorker.classify(new IllegalStateException("rule invariant"))).isEqualTo(FailureKind.ROW);
		assertThat(ExceptionWorker.classify(new IllegalArgumentException("bad value"))).isEqualTo(FailureKind.ROW);
		assertThat(ExceptionWorker.classify(jackson)).isEqualTo(FailureKind.ROW);
	}

	@Test
	void describeKeepsTheClassStateAndPrimaryMessageButDropsSqlTextAndServerDetail() {
		String described = ExceptionWorker.describe(sql("23514",
				"ERROR: new row for relation \"exception_records\" violates check constraint \"ck_x\"\n  Detail: Failing row contains (secret-value)."));
		assertThat(described)
			.isEqualTo("UncategorizedSQLException [23514]: ERROR: new row for relation \"exception_records\" violates check constraint \"ck_x\"");
		assertThat(described).doesNotContain("secret-value", "update exception_checks", "Detail");
		assertThat(ExceptionWorker.describe(new IllegalStateException("first\nsecond"))).isEqualTo("IllegalStateException: first");
		assertThat(ExceptionWorker.describe(new IllegalStateException((String) null))).isEqualTo("IllegalStateException: ");
	}

}
