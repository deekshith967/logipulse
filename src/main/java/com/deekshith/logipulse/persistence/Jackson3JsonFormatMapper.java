package com.deekshith.logipulse.persistence;

import java.lang.reflect.Type;
import java.util.Objects;
import org.hibernate.type.format.AbstractJsonFormatMapper;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.json.JsonMapper;

/**
 * Hibernate JSON {@link org.hibernate.type.format.FormatMapper} backed by Jackson 3.
 * <p>
 * Hibernate 7.2 only ships a Jackson 2 mapper and would otherwise pick up the
 * {@code com.fasterxml} databind that Flyway drags onto the classpath. This adapter makes every
 * {@code @JdbcTypeCode(SqlTypes.JSON)} attribute go through the application's Jackson 3
 * {@link JsonMapper} instead.
 * <p>
 * Serialization uses the attribute's declared type (like Hibernate's own mapper), so a field
 * declared as an interface or supertype is written consistently.
 */
public final class Jackson3JsonFormatMapper extends AbstractJsonFormatMapper {

	private final JsonMapper jsonMapper;

	public Jackson3JsonFormatMapper(JsonMapper jsonMapper) {
		this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
	}

	@Override
	protected <T> T fromString(CharSequence json, Type type) {
		try {
			return jsonMapper.readValue(json.toString(), javaType(type));
		}
		catch (JacksonException e) {
			throw new IllegalArgumentException("Could not deserialize JSON to " + type.getTypeName(), e);
		}
	}

	@Override
	protected <T> String toString(T value, Type type) {
		try {
			return jsonMapper.writerFor(javaType(type)).writeValueAsString(value);
		}
		catch (JacksonException e) {
			throw new IllegalArgumentException("Could not serialize " + type.getTypeName() + " to JSON", e);
		}
	}

	private JavaType javaType(Type type) {
		return jsonMapper.getTypeFactory().constructType(type);
	}

}
