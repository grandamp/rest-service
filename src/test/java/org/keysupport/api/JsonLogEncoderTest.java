package org.keysupport.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class JsonLogEncoderTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private String encodeEvent(String loggerName, Level level, String message, Throwable throwable) {
		LoggerContext ctx = new LoggerContext();
		Logger logger = ctx.getLogger(loggerName);
		LoggingEvent event = new LoggingEvent("org.slf4j.Logger", logger, level, message, throwable, null);
		JsonLogEncoder encoder = new JsonLogEncoder();
		encoder.setContext(ctx);
		encoder.start();
		byte[] bytes = encoder.encode(event);
		return new String(bytes, StandardCharsets.UTF_8);
	}

	@Test
	void embedsPreSerializedJsonObjectWithoutEscaping() {
		String payload = "{\"event\":\"SOFT_FAIL\",\"validationPolicyId\":\"1.3.6.1.5.5.7.19.1\"}";
		String line = encodeEvent("org.keysupport.api.singletons.IntermediateCacheSingleton", Level.WARN, payload, null);

		assertTrue(line.endsWith("\n"));
		assertEquals(1, line.trim().split("\n").length);

		JsonNode root = MAPPER.readTree(line);
		assertEquals("WARN", root.get("level").asString());
		assertTrue(root.get("message").isObject());
		assertEquals("SOFT_FAIL", root.get("message").get("event").asString());
		assertEquals("1.3.6.1.5.5.7.19.1", root.get("message").get("validationPolicyId").asString());
		assertFalse(line.contains("\"{\\\"event"));
	}

	@Test
	void quotesPlainTextMessageFromThirdPartyLogger() {
		String line = encodeEvent(
				"org.hibernate.validator.internal.util.Version",
				Level.INFO,
				"HV000001: Hibernate Validator 9.1.6.Final",
				null);

		JsonNode root = MAPPER.readTree(line);
		assertEquals("INFO", root.get("level").asString());
		assertEquals("org.hibernate.validator.internal.util.Version", root.get("class").asString());
		assertTrue(root.get("message").isString());
		assertEquals("HV000001: Hibernate Validator 9.1.6.Final", root.get("message").asString());
	}

	@Test
	void serializesThrowableInsideJsonExceptionFieldOnSingleLine() {
		RuntimeException boom = new RuntimeException("bad cert");
		String line = encodeEvent("org.keysupport.api.pkix.ValidatePKIX", Level.ERROR, "Validation error", boom);

		assertEquals(1, line.trim().split("\n").length);
		JsonNode root = MAPPER.readTree(line);
		assertEquals("ERROR", root.get("level").asString());
		assertEquals("Validation error", root.get("message").asString());
		assertTrue(root.get("exception").asString().contains("RuntimeException: bad cert"));
	}
}
