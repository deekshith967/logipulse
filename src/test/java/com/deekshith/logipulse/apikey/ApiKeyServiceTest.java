package com.deekshith.logipulse.apikey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantNotFoundException;
import com.deekshith.logipulse.tenant.TenantService;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

class ApiKeyServiceTest extends PostgresIntegrationTest {

	@Autowired
	ApiKeyService apiKeys;

	@Autowired
	TenantService tenants;

	@Autowired
	JdbcClient jdbc;

	UUID tenantA;

	UUID tenantB;

	@BeforeEach
	void freshTenants() {
		tenantA = tenants.create("Tenant A").getId();
		tenantB = tenants.create("Tenant B").getId();
	}

	@Test
	void issuedKeyHas32ByteSecretAndIsReturnedWithMetadata() {
		IssuedApiKey issued = apiKeys.issue(tenantA, " ci pipeline ");

		String secret = issued.plaintext().substring(ApiKeyFormat.PREFIX_LENGTH + 1);
		assertThat(Base64.getUrlDecoder().decode(secret)).hasSize(32);
		assertThat(issued.key().getTenantId()).isEqualTo(tenantA);
		assertThat(issued.key().getLabel()).isEqualTo("ci pipeline");
		assertThat(issued.key().getKeyPrefix()).isEqualTo(issued.plaintext().substring(0, 11));
		assertThat(issued.key().getCreatedAt()).isEqualTo(clock.instant());
		assertThat(issued.key().isActive()).isTrue();
		assertThat(issued.toString()).doesNotContain(secret);
	}

	@Test
	void onlyTheSha256HashIsStoredNeverThePlaintext() {
		IssuedApiKey issued = apiKeys.issue(tenantA, "hash check");
		String secret = issued.plaintext().substring(ApiKeyFormat.PREFIX_LENGTH + 1);

		Map<String, Object> row = jdbc.sql("select key_prefix, key_hash, octet_length(key_hash) as len from api_keys where id = :id")
			.param("id", issued.key().getId())
			.query()
			.singleRow();
		assertThat(row.get("key_prefix")).isEqualTo(issued.key().getKeyPrefix());
		assertThat((byte[]) row.get("key_hash")).isEqualTo(ApiKeyFormat.sha256(issued.plaintext()));
		assertThat(row.get("len")).isEqualTo(32);

		// No column of any api_keys row (as text, including hex of the hash) contains the key or secret.
		Integer leaks = jdbc.sql("""
				select count(*) from api_keys k
				where strpos(row_to_json(k)::text, :plaintext) > 0
				   or strpos(row_to_json(k)::text, :secret) > 0
				""").param("plaintext", issued.plaintext()).param("secret", secret).query(Integer.class).single();
		assertThat(leaks).isZero();
	}

	@Test
	void validKeyAuthenticatesToItsTenant() {
		IssuedApiKey issued = apiKeys.issue(tenantA, "valid");

		assertThat(apiKeys.authenticate(issued.plaintext())).hasValueSatisfying(k -> {
			assertThat(k.getId()).isEqualTo(issued.key().getId());
			assertThat(k.getTenantId()).isEqualTo(tenantA);
		});
	}

	@Test
	void unknownWellFormedKeyIsRejected() {
		String neverIssued = ApiKeyFormat.generate(new java.security.SecureRandom()).plaintext();
		assertThat(apiKeys.authenticate(neverIssued)).isEmpty();
	}

	@Test
	void malformedOrTamperedKeysAreRejected() {
		String valid = apiKeys.issue(tenantA, "tamper").plaintext();
		char last = valid.charAt(valid.length() - 1);
		String tampered = valid.substring(0, valid.length() - 1) + (last == 'A' ? 'B' : 'A');

		assertThat(apiKeys.authenticate(null)).isEmpty();
		assertThat(apiKeys.authenticate("")).isEmpty();
		assertThat(apiKeys.authenticate("not-a-key")).isEmpty();
		assertThat(apiKeys.authenticate(valid.substring(0, ApiKeyFormat.PREFIX_LENGTH))).isEmpty();
		assertThat(apiKeys.authenticate(valid + " ")).isEmpty();
		assertThat(apiKeys.authenticate(tampered)).isEmpty();
	}

	@Test
	void revokedKeyIsRejectedAndRevocationUsesClock() {
		apiKeys.issue(tenantA, "spare");
		IssuedApiKey issued = apiKeys.issue(tenantA, "to revoke");
		Instant revokedAt = clock.advance(Duration.ofMinutes(5));

		ApiKey revoked = apiKeys.revoke(tenantA, issued.key().getId());

		assertThat(revoked.isActive()).isFalse();
		assertThat(revoked.getRevokedAt()).isEqualTo(revokedAt);
		assertThat(apiKeys.authenticate(issued.plaintext())).isEmpty();
		OffsetDateTime stored = jdbc.sql("select revoked_at from api_keys where id = :id")
			.param("id", issued.key().getId())
			.query(OffsetDateTime.class)
			.single();
		assertThat(stored.toInstant()).isEqualTo(revokedAt);
	}

	@Test
	void revokeIsIdempotentAndKeepsFirstRevocationTime() {
		apiKeys.issue(tenantA, "spare");
		IssuedApiKey issued = apiKeys.issue(tenantA, "twice");
		Instant first = clock.advance(Duration.ofSeconds(1));
		apiKeys.revoke(tenantA, issued.key().getId());
		clock.advance(Duration.ofHours(1));

		assertThat(apiKeys.revoke(tenantA, issued.key().getId()).getRevokedAt()).isEqualTo(first);
	}

	@Test
	void lastActiveKeyCannotBeRevokedAndNothingChanges() {
		IssuedApiKey only = apiKeys.issue(tenantA, "only");

		assertThatThrownBy(() -> apiKeys.revoke(tenantA, only.key().getId()))
			.isInstanceOf(LastActiveApiKeyException.class);

		assertThat(apiKeys.authenticate(only.plaintext())).isPresent();
		assertThat(revokedAt(only)).isNull();
	}

	@Test
	void revokedKeysDoNotCountAsActive() {
		IssuedApiKey first = apiKeys.issue(tenantA, "first");
		IssuedApiKey second = apiKeys.issue(tenantA, "second");
		IssuedApiKey third = apiKeys.issue(tenantA, "third");
		apiKeys.revoke(tenantA, first.key().getId());
		apiKeys.revoke(tenantA, second.key().getId());

		// Three keys exist, but only one is active.
		assertThatThrownBy(() -> apiKeys.revoke(tenantA, third.key().getId()))
			.isInstanceOf(LastActiveApiKeyException.class);
		assertThat(apiKeys.authenticate(third.plaintext())).isPresent();
	}

	@Test
	void alreadyRevokedKeyStaysIdempotentWhenOnlyOneActiveKeyRemains() {
		IssuedApiKey remaining = apiKeys.issue(tenantA, "remaining");
		IssuedApiKey revoked = apiKeys.issue(tenantA, "revoked");
		Instant first = clock.advance(Duration.ofSeconds(1));
		apiKeys.revoke(tenantA, revoked.key().getId());
		clock.advance(Duration.ofHours(1));

		// One active key left: revoking the already revoked key is still a no-op, not a conflict.
		assertThat(apiKeys.revoke(tenantA, revoked.key().getId()).getRevokedAt()).isEqualTo(first);
		assertThat(apiKeys.authenticate(remaining.plaintext())).isPresent();
	}

	@Test
	void unknownKeyOrTenantIsNotFound() {
		apiKeys.issue(tenantA, "a1");
		apiKeys.issue(tenantA, "a2");

		assertThatThrownBy(() -> apiKeys.revoke(tenantA, UUID.randomUUID())).isInstanceOf(ApiKeyNotFoundException.class);
		assertThatThrownBy(() -> apiKeys.revoke(UUID.randomUUID(), UUID.randomUUID()))
			.isInstanceOf(ApiKeyNotFoundException.class);
	}

	@Test
	void anotherTenantsOnlyKeyIsNotFoundNotConflict() {
		apiKeys.issue(tenantA, "a1");
		apiKeys.issue(tenantA, "a2");
		IssuedApiKey bOnly = apiKeys.issue(tenantB, "b only");

		// Tenant A must not learn that the id exists, nor that it is B's last key.
		assertThatThrownBy(() -> apiKeys.revoke(tenantA, bOnly.key().getId()))
			.isInstanceOf(ApiKeyNotFoundException.class);
		assertThat(revokedAt(bOnly)).isNull();
	}

	private OffsetDateTime revokedAt(IssuedApiKey issued) {
		return jdbc.sql("select revoked_at from api_keys where id = :id")
			.param("id", issued.key().getId())
			.query(OffsetDateTime.class)
			.list()
			.get(0); // the column may be null, so not single()
	}

	@Test
	void revokingOneKeyLeavesOtherKeysActive() {
		IssuedApiKey keep = apiKeys.issue(tenantA, "keep");
		IssuedApiKey drop = apiKeys.issue(tenantA, "drop");

		apiKeys.revoke(tenantA, drop.key().getId());

		assertThat(apiKeys.authenticate(keep.plaintext())).isPresent();
		assertThat(apiKeys.authenticate(drop.plaintext())).isEmpty();
	}

	@Test
	void tenantCannotReadOrRevokeAnotherTenantsKey() {
		IssuedApiKey bKey = apiKeys.issue(tenantB, "b secret");

		assertThatThrownBy(() -> apiKeys.get(tenantA, bKey.key().getId())).isInstanceOf(ApiKeyNotFoundException.class);
		assertThatThrownBy(() -> apiKeys.revoke(tenantA, bKey.key().getId())).isInstanceOf(ApiKeyNotFoundException.class);
		assertThat(apiKeys.authenticate(bKey.plaintext())).isPresent();
	}

	@Test
	void listingIsScopedToTheTenantAndOrderedByCreation() {
		IssuedApiKey a1 = apiKeys.issue(tenantA, "a1");
		clock.advance(Duration.ofSeconds(1));
		IssuedApiKey a2 = apiKeys.issue(tenantA, "a2");
		apiKeys.issue(tenantB, "b1");

		assertThat(apiKeys.list(tenantA)).extracting(ApiKey::getId).containsExactly(a1.key().getId(), a2.key().getId());
		assertThat(apiKeys.list(tenantB)).extracting(ApiKey::getLabel).containsExactly("b1");
	}

	@Test
	void issuingRequiresExistingTenantAndValidLabel() {
		assertThatThrownBy(() -> apiKeys.issue(UUID.randomUUID(), "x")).isInstanceOf(TenantNotFoundException.class);
		assertThatThrownBy(() -> apiKeys.issue(tenantA, " ")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> apiKeys.issue(tenantA, "x".repeat(101))).isInstanceOf(IllegalArgumentException.class);
	}

}
