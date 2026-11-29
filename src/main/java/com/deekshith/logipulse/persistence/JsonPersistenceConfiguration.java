package com.deekshith.logipulse.persistence;

import org.hibernate.cfg.MappingSettings;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Routes Hibernate's JSON (jsonb) mapping through Spring Boot's Jackson 3 {@link JsonMapper}, so
 * persisted JSON and HTTP JSON share one configured mapper and Jackson 2 is never used.
 */
@Configuration(proxyBeanMethods = false)
class JsonPersistenceConfiguration {

	@Bean
	HibernatePropertiesCustomizer jackson3JsonFormatMapper(JsonMapper jsonMapper) {
		return properties -> properties.put(MappingSettings.JSON_FORMAT_MAPPER, new Jackson3JsonFormatMapper(jsonMapper));
	}

}
