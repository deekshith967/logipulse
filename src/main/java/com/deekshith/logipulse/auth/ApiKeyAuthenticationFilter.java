package com.deekshith.logipulse.auth;

import com.deekshith.logipulse.apikey.ApiKey;
import com.deekshith.logipulse.apikey.ApiKeyService;
import com.deekshith.logipulse.tenancy.AuthenticatedTenant;
import com.deekshith.logipulse.tenancy.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates every request it is registered for (see {@link AuthConfiguration}) by the
 * {@value #HEADER} header.
 * <ul>
 * <li>Exactly one header value is required; it is hashed and matched against stored hashes.</li>
 * <li>Missing, duplicated, malformed, unknown and revoked keys all get the same 401 response, so
 * the response never reveals which check failed.</li>
 * <li>On success the tenant context is open for the rest of the chain and always cleared
 * afterwards.</li>
 * </ul>
 * Never logs the presented value.
 */
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

	public static final String HEADER = "X-API-Key";

	static final String CHALLENGE = "ApiKey header=\"" + HEADER + "\"";

	private static final byte[] UNAUTHORIZED_BODY = ("{\"type\":\"about:blank\",\"title\":\"Unauthorized\",\"status\":401,"
			+ "\"detail\":\"A valid API key is required in the " + HEADER + " header.\"}")
		.getBytes(StandardCharsets.UTF_8);

	private final ApiKeyService apiKeys;

	public ApiKeyAuthenticationFilter(ApiKeyService apiKeys) {
		this.apiKeys = apiKeys;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		Optional<ApiKey> key = singleHeaderValue(request).flatMap(apiKeys::authenticate);
		if (key.isEmpty()) {
			reject(response);
			return;
		}
		ApiKey k = key.get();
		try (TenantContext.Scope ignored = TenantContext.open(new AuthenticatedTenant(k.getTenantId(), k.getId(), k.getKeyPrefix()))) {
			chain.doFilter(request, response);
		}
	}

	private static Optional<String> singleHeaderValue(HttpServletRequest request) {
		List<String> values = Collections.list(request.getHeaders(HEADER));
		return values.size() == 1 ? Optional.of(values.get(0)) : Optional.empty();
	}

	private static void reject(HttpServletResponse response) throws IOException {
		response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
		response.setHeader(HttpHeaders.WWW_AUTHENTICATE, CHALLENGE);
		response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
		response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		response.setContentLength(UNAUTHORIZED_BODY.length);
		response.getOutputStream().write(UNAUTHORIZED_BODY);
	}

}
