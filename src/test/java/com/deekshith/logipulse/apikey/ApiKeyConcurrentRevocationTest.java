package com.deekshith.logipulse.apikey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The last-active-key invariant under real concurrency against PostgreSQL: revocations of different keys of one
 * tenant must not both succeed when together they would leave no active key (write skew under READ COMMITTED).
 * <p>
 * Thread counts stay below the connection pool size (10), because every waiting revocation holds a connection.
 */
class ApiKeyConcurrentRevocationTest extends PostgresIntegrationTest {

	static final int THREADS = 6;

	static final long TIMEOUT_SECONDS = 20;

	@Autowired
	ApiKeyService apiKeys;

	@Autowired
	TenantService tenants;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	DataSource dataSource;

	@Autowired
	ApiKeyRepository repository;

	@Autowired
	PlatformTransactionManager transactions;

	ExecutorService pool;

	@BeforeEach
	void startPool() {
		pool = Executors.newFixedThreadPool(THREADS);
	}

	@AfterEach
	void stopPool() throws InterruptedException {
		pool.shutdownNow();
		assertThat(pool.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
	}

	/**
	 * Forces the dangerous interleaving: another transaction has locked the tenant and revoked key A but not committed
	 * yet. Revoking key B must wait for it, then see A revoked and refuse. Without the tenant lock, B would count two
	 * active keys, revoke B without waiting and leave none.
	 */
	@Test
	void revocationWaitsForAConcurrentRevocationAndThenRefusesTheLastKey() throws Exception {
		UUID tenant = tenants.create("Interleaving").getId();
		UUID keyA = apiKeys.issue(tenant, "a").key().getId();
		UUID keyB = apiKeys.issue(tenant, "b").key().getId();

		try (Connection other = dataSource.getConnection()) {
			other.setAutoCommit(false);
			try {
				lockTenant(other, tenant);
				try (PreparedStatement revokeA = other.prepareStatement("update api_keys set revoked_at = now() where id = ?")) {
					revokeA.setObject(1, keyA);
					assertThat(revokeA.executeUpdate()).isEqualTo(1);
				}

				Future<ApiKey> revokeB = pool.submit(() -> apiKeys.revoke(tenant, keyB));
				awaitBlockedOnTenantLock();
				assertThat(revokeB).isNotDone();

				other.commit();

				assertThatThrownBy(() -> revokeB.get(TIMEOUT_SECONDS, TimeUnit.SECONDS))
					.isInstanceOf(ExecutionException.class)
					.hasCauseInstanceOf(LastActiveApiKeyException.class);
			}
			finally {
				other.rollback(); // no-op after the commit; releases the lock if an assertion failed first
			}
		}
		assertThat(activeKeys(tenant)).containsExactly(keyB);
	}

	/**
	 * The repository's lock must not block inserts that reference the tenant, such as issuing a key: their foreign-key
	 * checks take FOR KEY SHARE, which FOR NO KEY UPDATE allows (FOR UPDATE would not).
	 */
	@Test
	void tenantLockDoesNotBlockIssuingKeys() throws Exception {
		UUID tenant = tenants.create("Issue while locked").getId();
		apiKeys.issue(tenant, "existing");
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);

		Future<Boolean> holder = pool.submit(() -> new TransactionTemplate(transactions).execute(status -> {
			boolean found = repository.lockTenantForKeyChanges(tenant);
			locked.countDown();
			try {
				return found && release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			}
		}));
		try {
			assertThat(locked.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
			Future<IssuedApiKey> issued = pool.submit(() -> apiKeys.issue(tenant, "while locked"));
			assertThat(issued.get(5, TimeUnit.SECONDS).key().isActive()).isTrue();
		}
		finally {
			release.countDown();
		}
		assertThat(holder.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
		assertThat(activeKeys(tenant)).hasSize(2);
	}

	@Test
	void simultaneousRevocationOfEveryKeyLeavesExactlyOne() throws Exception {
		for (int round = 0; round < 20; round++) {
			UUID tenant = tenants.create("Stress " + round).getId();
			List<UUID> keys = new ArrayList<>();
			for (int i = 0; i < THREADS; i++) {
				keys.add(apiKeys.issue(tenant, "k" + i).key().getId());
			}

			List<Outcome> outcomes = runTogether(keys.stream().map(key -> (Callable<ApiKey>) () -> apiKeys.revoke(tenant, key)).toList());

			assertThat(outcomes).as("round %d", round).filteredOn(o -> o == Outcome.OK).hasSize(THREADS - 1);
			assertThat(outcomes).as("round %d", round).filteredOn(o -> o == Outcome.LAST_KEY).hasSize(1);
			assertThat(activeKeys(tenant)).as("round %d", round).hasSize(1);
		}
	}

	@Test
	void simultaneousRevocationOfTheSameKeyAllSucceedAndKeepTheOtherKey() throws Exception {
		UUID tenant = tenants.create("Same key").getId();
		UUID target = apiKeys.issue(tenant, "target").key().getId();
		UUID other = apiKeys.issue(tenant, "other").key().getId();

		List<Callable<ApiKey>> calls = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			calls.add(() -> apiKeys.revoke(tenant, target));
		}

		assertThat(runTogether(calls)).containsOnly(Outcome.OK);
		assertThat(activeKeys(tenant)).containsExactly(other);
	}

	@Test
	void revokingWhileIssuingNeverLeavesTheTenantWithoutAKey() throws Exception {
		for (int round = 0; round < 20; round++) {
			UUID tenant = tenants.create("Issue and revoke " + round).getId();
			UUID original = apiKeys.issue(tenant, "original").key().getId();

			List<Outcome> outcomes = runTogether(List.of(() -> apiKeys.revoke(tenant, original),
					() -> apiKeys.issue(tenant, "new").key()));

			// The issue always succeeds; the revocation succeeds only if it saw the new key committed.
			assertThat(outcomes.get(1)).isEqualTo(Outcome.OK);
			assertThat(outcomes.get(0)).isIn(Outcome.OK, Outcome.LAST_KEY);
			assertThat(activeKeys(tenant)).as("round %d", round).isNotEmpty();
		}
	}

	enum Outcome {

		OK, LAST_KEY

	}

	/** Starts every call at the same moment (barrier) and returns the outcomes in call order. */
	private List<Outcome> runTogether(List<Callable<ApiKey>> calls) throws Exception {
		CyclicBarrier start = new CyclicBarrier(calls.size());
		List<Future<Outcome>> futures = new ArrayList<>();
		for (Callable<ApiKey> call : calls) {
			futures.add(pool.submit(() -> {
				start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
				try {
					call.call();
					return Outcome.OK;
				}
				catch (LastActiveApiKeyException e) {
					return Outcome.LAST_KEY;
				}
			}));
		}
		List<Outcome> outcomes = new ArrayList<>();
		for (Future<Outcome> future : futures) {
			outcomes.add(future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)); // any other exception fails the test
		}
		return outcomes;
	}

	private static void lockTenant(Connection connection, UUID tenant) throws Exception {
		try (PreparedStatement lock = connection.prepareStatement("select id from tenants where id = ? for no key update")) {
			lock.setObject(1, tenant);
			assertThat(lock.executeQuery().next()).isTrue();
		}
	}

	/** Waits until some other session is waiting for a row lock on a tenants row. */
	private void awaitBlockedOnTenantLock() throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
		while (System.nanoTime() < deadline) {
			Integer waiting = jdbc.sql("""
					select count(*) from pg_stat_activity
					where wait_event_type = 'Lock' and query ilike '%from tenants%'
					""").query(Integer.class).single();
			if (waiting > 0) {
				return;
			}
			Thread.sleep(20);
		}
		throw new AssertionError("revocation never waited for the tenant lock");
	}

	private List<UUID> activeKeys(UUID tenant) {
		return jdbc.sql("select id from api_keys where tenant_id = :tenant and revoked_at is null")
			.param("tenant", tenant)
			.query(UUID.class)
			.list();
	}

}
