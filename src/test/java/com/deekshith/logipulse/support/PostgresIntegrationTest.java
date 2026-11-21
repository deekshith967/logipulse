package com.deekshith.logipulse.support;

import com.deekshith.logipulse.TestcontainersConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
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
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("it")
public abstract class PostgresIntegrationTest {
}
