package com.deekshith.logipulse.support.jsonb;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Test-only entity mapped to the jsonb_probe table (see db/testmigration). */
@Entity
@Table(name = "jsonb_probe")
public class JsonbProbe {

	@Id
	private UUID id;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(columnDefinition = "jsonb")
	private ProbeDocument doc;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(columnDefinition = "jsonb")
	private Map<String, Object> attributes;

	protected JsonbProbe() {
	}

	public JsonbProbe(UUID id, ProbeDocument doc, Map<String, Object> attributes) {
		this.id = id;
		this.doc = doc;
		this.attributes = attributes;
	}

	public UUID getId() {
		return id;
	}

	public ProbeDocument getDoc() {
		return doc;
	}

	public Map<String, Object> getAttributes() {
		return attributes;
	}

	public void replaceAttributes(Map<String, Object> attributes) {
		this.attributes = attributes;
	}

}
