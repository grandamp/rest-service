package org.keysupport.api;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import ch.qos.logback.classic.pattern.Abbreviator;
import ch.qos.logback.classic.pattern.TargetLengthBasedClassNameAbbreviator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.encoder.EncoderBase;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Logback encoder that guarantees every log line is emitted as a single-line,
 * valid JSON object.
 *
 * <p>When a logger emits a pre-serialized JSON object or array (such as via
 * {@link LoggingUtil#pojoToJson(Object)}), it is embedded directly as a native
 * JSON value under {@code "message"} with no string escaping. Plain-text
 * messages from third-party libraries (e.g. Hibernate Validator) are emitted as
 * JSON-quoted strings, and any attached {@link Throwable} is serialized under
 * {@code "exception"} so multi-line stack traces never break JSON ingestion.
 */
public class JsonLogEncoder extends EncoderBase<ILoggingEvent> {

	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter
			.ofPattern("yyyy-MM-dd HH:mm:ss,SSS")
			.withZone(ZoneId.systemDefault());
	private static final Abbreviator LOGGER_ABBREVIATOR = new TargetLengthBasedClassNameAbbreviator(63);
	private static final byte[] EMPTY_BYTES = new byte[0];

	@Override
	public byte[] headerBytes() {
		return EMPTY_BYTES;
	}

	@Override
	public byte[] encode(ILoggingEvent event) {
		ObjectNode root = MAPPER.createObjectNode();
		root.put("time", TIME_FORMATTER.format(Instant.ofEpochMilli(event.getTimeStamp())));
		root.put("level", event.getLevel() != null ? event.getLevel().toString() : "INFO");
		String loggerName = event.getLoggerName();
		root.put("class", loggerName != null ? LOGGER_ABBREVIATOR.abbreviate(loggerName) : "");

		String msg = event.getFormattedMessage();
		if (msg == null) {
			root.putNull("message");
		} else {
			String trimmed = msg.trim();
			if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
					|| (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
				try {
					JsonNode parsed = MAPPER.readTree(trimmed);
					if (parsed != null && (parsed.isObject() || parsed.isArray())) {
						root.set("message", parsed);
					} else {
						root.put("message", msg);
					}
				} catch (JacksonException e) {
					root.put("message", msg);
				}
			} else {
				root.put("message", msg);
			}
		}

		IThrowableProxy throwable = event.getThrowableProxy();
		if (throwable != null) {
			root.put("exception", ThrowableProxyUtil.asString(throwable));
		}

		String jsonLine = MAPPER.writeValueAsString(root) + "\n";
		return jsonLine.getBytes(StandardCharsets.UTF_8);
	}

	@Override
	public byte[] footerBytes() {
		return EMPTY_BYTES;
	}
}
