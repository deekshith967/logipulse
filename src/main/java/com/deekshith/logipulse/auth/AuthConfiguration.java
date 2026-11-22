package com.deekshith.logipulse.auth;

import com.deekshith.logipulse.apikey.ApiKeyService;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Protects the whole public API surface: every path under {@value #PROTECTED_PATTERN}. Paths outside
 * it (e.g. /actuator/health) are not authenticated.
 * <p>
 * The filter is registered here, not as a {@code @Component}, so Spring Boot does not also map it
 * to every URL.
 */
@Configuration(proxyBeanMethods = false)
class AuthConfiguration {

	static final String PROTECTED_PATTERN = "/v1/*";

	@Bean
	FilterRegistrationBean<ApiKeyAuthenticationFilter> apiKeyAuthenticationFilter(ApiKeyService apiKeys) {
		FilterRegistrationBean<ApiKeyAuthenticationFilter> registration = new FilterRegistrationBean<>(
				new ApiKeyAuthenticationFilter(apiKeys));
		registration.addUrlPatterns(PROTECTED_PATTERN);
		registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 100);
		return registration;
	}

}
