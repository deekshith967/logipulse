package com.deekshith.logipulse.support;

import com.deekshith.logipulse.TestcontainersConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * Base class for tests that need the full application context against a real PostgreSQL 17.
 * <p>
 * Every subclass shares the same configuration, so Spring reuses one context and one container
 * across the whole run. Do not add per-class {@code @MockitoBean}s or properties here or in
 * subclasses without reason: each distinct configuration starts a new context.
 * <p>
 * The {@code it} profile adds test-only Flyway migrations (see application-it.properties).
 * MockMvc is configured with the real servlet filters, including API-key authentication.
 * The injected {@code Clock} is a {@link MutableClock}, reset before each test.
 * <p>
 * Data is not wiped between tests: each test creates its own tenant(s), so tests stay isolated
 * by tenant exactly as production requests are.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, TestClockConfiguration.class })
@ActiveProfiles("it")
public abstract class PostgresIntegrationTest {

	@Autowired
	protected MutableClock clock;

	@BeforeEach
	void resetClock() {
		clock.reset();
	}

}
