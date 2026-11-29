package com.deekshith.logipulse.exceptions;

import com.deekshith.logipulse.exceptions.rules.ExceptionThresholds;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ExceptionProperties.class)
class ExceptionConfiguration {

	/** Built (and validated) once at startup: an invalid threshold fails the application. */
	@Bean
	ExceptionThresholds exceptionThresholds(ExceptionProperties properties) {
		return properties.thresholds();
	}

}
