package org.keysupport.api.singletons;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertPath;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;

import org.keysupport.api.LoggingUtil;
import org.keysupport.api.config.ConfigurationSwagger;
import org.keysupport.api.jetty.JettyCustomizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * This class uses an efficient initialization-on-demand holder singleton
 * pattern to manage shared HTTP/HTTPS client connections with low latency,
 * JSSE TLS session reuse, Micrometer instrumentation, and detailed
 * TLS/protocol error reporting.
 */
public class HTTPClientSingleton {

	private static final Logger LOG = LoggerFactory.getLogger(HTTPClientSingleton.class);

	public static final String METRIC_HTTP_FETCH = "vss.http.fetch";
	public static final String METRIC_HTTP_BYTES = "vss.http.bytes";
	public static final String METRIC_JSSE_HANDSHAKE = "vss.jsse.handshake";

	static final String USER_AGENT = ConfigurationSwagger.resolveVersion();
	private static final String ACCEPT_HEADER = HttpHeaders.ACCEPT;
	private static final String MIME_CMS = "application/pkcs7-mime";
	private static final String MIME_TEXT_PLAIN_UTF8 = "text/plain; charset=utf-8";
	private static final int MAX_ENTITY_SIZE = 1_000_000;
	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
	static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(15);
	private static final int MAX_TRACKED_SSL_SESSIONS = 4096;

	private static final AtomicBoolean URL_FACTORY_REGISTERED = new AtomicBoolean(false);

	private final HttpClient client;
	private final Map<MeterRegistry, Boolean> boundRegistries = new ConcurrentHashMap<>();
	private final Set<String> seenSslSessionIds = ConcurrentHashMap.newKeySet();

	private HTTPClientSingleton() {
		JettyCustomizer.configureGlobalTlsProperties();
		if (null == System.getProperty("jdk.httpclient.keepalive.timeout")) {
			System.setProperty("jdk.httpclient.keepalive.timeout", "10");
		}
		this.client = HttpClient.newBuilder()
				.connectTimeout(CONNECT_TIMEOUT)
				.followRedirects(HttpClient.Redirect.NORMAL)
				.build();
	}

	private static class SingletonHelper {
		private static final HTTPClientSingleton INSTANCE = new HTTPClientSingleton();
	}

	public static HTTPClientSingleton getInstance() {
		return SingletonHelper.INSTANCE;
	}

	public HttpClient getClient() {
		return client;
	}

	/**
	 * Registers a JVM-wide {@link java.net.URLStreamHandlerFactory} for {@code http}
	 * and {@code https} so JDK {@code SUN} PKIX (AIA, CRL, and OCSP) requests route
	 * through {@link HTTPClientSingleton}'s shared {@link HttpClient}.
	 */
	public static void registerUrlStreamHandlerFactory() {
		if (!URL_FACTORY_REGISTERED.compareAndSet(false, true)) {
			return;
		}
		try {
			URL.setURLStreamHandlerFactory(protocol -> {
				if ("http".equalsIgnoreCase(protocol) || "https".equalsIgnoreCase(protocol)) {
					return new URLStreamHandler() {
						@Override
						protected URLConnection openConnection(URL u) {
							return HTTPClientUrlConnection.open(u);
						}
					};
				}
				return null;
			});
			LOG.info(LoggingUtil.pojoToJson(Map.of(
					"event", "URL_STREAM_HANDLER_REGISTERED",
					"protocols", List.of("http", "https"),
					"userAgent", USER_AGENT)));
		} catch (Error e) {
			LOG.warn(LoggingUtil.pojoToJson(Map.of(
					"warn", "Unable to register URLStreamHandlerFactory (already set in JVM)",
					"message", null != e.getMessage() ? e.getMessage() : e.getClass().getName())));
		}
	}

	public void bindTo(MeterRegistry registry) {
		if (null != registry) {
			boundRegistries.putIfAbsent(registry, Boolean.TRUE);
		}
	}

	public void unbind(MeterRegistry registry) {
		if (null != registry) {
			boundRegistries.remove(registry);
		}
	}

	HttpResponse<byte[]> sendAndMeasure(HttpRequest request, String method, URI uri, String contentType,
			String acceptHeader) throws IOException {
		long startNanos = System.nanoTime();
		String type = classifyFetchType(uri, method, contentType, acceptHeader);
		String scheme = null != uri && null != uri.getScheme() ? uri.getScheme().toLowerCase(Locale.ROOT) : "unknown";
		String host = null != uri && null != uri.getHost() ? uri.getHost().toLowerCase(Locale.ROOT) : "unknown";
		String effectiveMethod = null != method ? method.toUpperCase(Locale.ROOT) : "GET";
		String statusTag = "error";
		long bytes = 0L;
		try {
			HttpResponse<byte[]> response = sendWithResetRetry(request, effectiveMethod, uri);
			int code = response.statusCode();
			statusTag = classifyStatus(code);
			if (null != response.body()) {
				bytes = response.body().length;
			}
			recordJsseSession(response);
			return response;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			reportTransportError(uri, e);
			throw new IOException("Interrupted during HTTP request to " + uri, e);
		} catch (IOException | IllegalArgumentException | SecurityException e) {
			reportTransportError(uri, e);
			if (e instanceof IOException ioe) {
				throw ioe;
			}
			throw new IOException("HTTP request failed for " + uri, e);
		} finally {
			long elapsedNanos = System.nanoTime() - startNanos;
			recordFetchMetrics(type, scheme, host, effectiveMethod, statusTag, elapsedNanos, bytes);
		}
	}

	private HttpResponse<byte[]> sendWithResetRetry(HttpRequest request, String method, URI uri)
			throws IOException, InterruptedException {
		try {
			return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
		} catch (IOException e) {
			if (("GET".equals(method) || "HEAD".equals(method)) && isTransientSocketReset(e)) {
				Throwable root = rootCause(e);
				LOG.warn(LoggingUtil.pojoToJson(Map.of(
						"event", "HTTP_RETRY_ON_RESET",
						"uri", null != uri ? uri.toASCIIString() : "",
						"reason", null != root.getMessage() ? root.getMessage() : root.getClass().getName())));
				return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
			}
			throw e;
		}
	}

	static boolean isTransientSocketReset(Throwable error) {
		Throwable current = error;
		while (null != current) {
			String msg = current.getMessage();
			if (null != msg) {
				String lower = msg.toLowerCase(Locale.ROOT);
				if (lower.contains("connection reset")
						|| lower.contains("eof reached while reading")
						|| lower.contains("broken pipe")) {
					return true;
				}
			}
			current = current.getCause();
		}
		return false;
	}

	private void recordJsseSession(HttpResponse<byte[]> response) {
		if (response.sslSession().isEmpty()) {
			return;
		}
		SSLSession session = response.sslSession().get();
		byte[] idBytes = session.getId();
		boolean resumed = false;
		if (null != idBytes && idBytes.length > 0) {
			String idKey = Base64.getEncoder().encodeToString(idBytes);
			if (seenSslSessionIds.size() >= MAX_TRACKED_SSL_SESSIONS) {
				seenSslSessionIds.clear();
			}
			resumed = !seenSslSessionIds.add(idKey);
		}
		String protocol = null != session.getProtocol() ? session.getProtocol() : "unknown";
		String cipher = null != session.getCipherSuite() ? session.getCipherSuite() : "unknown";
		for (MeterRegistry registry : boundRegistries.keySet()) {
			Counter.builder(METRIC_JSSE_HANDSHAKE)
					.tag("protocol", protocol)
					.tag("cipher", cipher)
					.tag("resumed", String.valueOf(resumed))
					.description("Outbound JSSE TLS sessions observed by HTTPClientSingleton")
					.register(registry)
					.increment();
		}
	}

	private void recordFetchMetrics(String type, String scheme, String host, String method, String status,
			long elapsedNanos, long bytes) {
		for (MeterRegistry registry : boundRegistries.keySet()) {
			Timer.builder(METRIC_HTTP_FETCH)
					.tag("type", type)
					.tag("scheme", scheme)
					.tag("host", host)
					.tag("method", method)
					.tag("status", status)
					.description("Outbound HTTP/HTTPS fetch duration (AIA, CRL, OCSP, bundle, policy)")
					.publishPercentiles(0.5, 0.95, 0.99)
					.distributionStatisticExpiry(Duration.ofMinutes(5))
					.register(registry)
					.record(elapsedNanos, TimeUnit.NANOSECONDS);
			if (bytes > 0) {
				Counter.builder(METRIC_HTTP_BYTES)
						.tag("type", type)
						.tag("host", host)
						.description("Outbound HTTP/HTTPS payload bytes received")
						.register(registry)
						.increment(bytes);
			}
		}
	}

	static String classifyFetchType(URI uri, String method, String contentType, String acceptHeader) {
		String host = null != uri && null != uri.getHost() ? uri.getHost().toLowerCase(Locale.ROOT) : "";
		String path = null != uri && null != uri.getPath() ? uri.getPath().toLowerCase(Locale.ROOT) : "";
		if ("POST".equalsIgnoreCase(method)
				|| (null != contentType && contentType.toLowerCase(Locale.ROOT).contains("ocsp-request"))
				|| (null != acceptHeader && acceptHeader.toLowerCase(Locale.ROOT).contains("ocsp-response"))
				|| host.contains("ocsp")
				|| path.contains("/ocsp")) {
			return "ocsp";
		}
		if (path.endsWith(".crl") || path.contains("/crl")) {
			return "crl";
		}
		if (path.endsWith(".p7b") || path.endsWith(".p7c")) {
			return "bundle";
		}
		if (path.endsWith("policies.json")) {
			return "policy";
		}
		if (path.endsWith(".cer") || path.endsWith(".crt") || path.endsWith(".der")) {
			return "aia";
		}
		return "other";
	}

	private static String classifyStatus(int code) {
		if (code == 200 || code == 304) {
			return String.valueOf(code);
		}
		if (code >= 200 && code < 300) {
			return "2xx";
		}
		if (code >= 300 && code < 400) {
			return "3xx";
		}
		if (code >= 400 && code < 500) {
			return "4xx";
		}
		if (code >= 500) {
			return "5xx";
		}
		return "other";
	}

	public byte[] getData(URI uri, String mimeType) {
		if (null == uri) {
			LOG.error(LoggingUtil.pojoToJson(Map.of("error", "URI must not be null")));
			return null;
		}
		HttpRequest request = HttpRequest.newBuilder()
				.uri(uri)
				.timeout(DEFAULT_REQUEST_TIMEOUT)
				.setHeader("User-Agent", USER_AGENT)
				.setHeader(ACCEPT_HEADER, mimeType)
				.build();
		HttpResponse<byte[]> response;
		try {
			response = sendAndMeasure(request, "GET", uri, null, mimeType);
		} catch (IOException e) {
			return null;
		}

		Map<String, List<String>> headers = response.headers().map();
		LOG.info(LoggingUtil.pojoToJson(headers));
		if (LOG.isDebugEnabled() && response.sslSession().isPresent()) {
			SSLSession session = response.sslSession().get();
			LOG.debug(LoggingUtil.pojoToJson(Map.of(
					"uri", uri.toASCIIString(),
					"tlsProtocol", session.getProtocol(),
					"tlsCipherSuite", session.getCipherSuite())));
		}

		if (response.statusCode() == HttpStatus.OK.value()) {
			byte[] responseBody = response.body();
			if (null == responseBody) {
				LOG.error(LoggingUtil.pojoToJson(Map.of("error", "Received null entity from " + uri.toASCIIString())));
				return null;
			} else if (responseBody.length >= MAX_ENTITY_SIZE) {
				LOG.error(LoggingUtil.pojoToJson(
						Map.of("error", "Entity from " + uri.toASCIIString() + " exceeds " + MAX_ENTITY_SIZE + " bytes")));
				return null;
			} else {
				return responseBody;
			}
		} else {
			LOG.error(LoggingUtil.pojoToJson(
					Map.of("error", "Received HTTP " + response.statusCode() + " status from " + uri.toASCIIString())));
			return null;
		}
	}

	public CertPath getCms(URI uri) {
		byte[] cmsBytes = getData(uri, MIME_CMS);
		if (null == cmsBytes) {
			LOG.error(LoggingUtil.pojoToJson(Map.of("error", "CMS not received", "uri", uri.toASCIIString())));
			return null;
		}
		try {
			CertificateFactory cf = CertificateFactory.getInstance("X.509");
			return cf.generateCertPath(new ByteArrayInputStream(cmsBytes), "PKCS7");
		} catch (CertificateException e) {
			LOG.error(LoggingUtil.pojoToJson(Map.of(
					"error", "Failed to parse CMS object",
					"uri", uri.toASCIIString(),
					"stacktrace", LoggingUtil.stackTraceToString(e))));
			return null;
		}
	}

	public String getText(URI uri) {
		byte[] textBytes = getData(uri, MIME_TEXT_PLAIN_UTF8);
		if (null != textBytes) {
			return new String(textBytes, StandardCharsets.UTF_8);
		}
		LOG.error(LoggingUtil.pojoToJson(Map.of("error", "Unexpected null response", "uri", uri.toASCIIString())));
		return null;
	}

	private static void reportTransportError(URI uri, Throwable error) {
		SSLException tlsError = findCause(error, SSLException.class);
		Throwable root = rootCause(error);
		String message = null != root.getMessage() ? root.getMessage() : root.getClass().getName();
		Map<String, Object> logPayload = new LinkedHashMap<>();
		logPayload.put("error", message);
		logPayload.put("exception", error.getClass().getName());
		if (null != tlsError) {
			logPayload.put("tlsError", tlsError.getClass().getName()
					+ (null != tlsError.getMessage() ? ": " + tlsError.getMessage() : ""));
		}
		logPayload.put("uri", null != uri ? uri.toASCIIString() : "");
		if (null == tlsError && (isTransientSocketReset(error) || error instanceof java.net.http.HttpTimeoutException)) {
			LOG.warn(LoggingUtil.pojoToJson(logPayload));
		} else {
			logPayload.put("stacktrace", LoggingUtil.stackTraceToString(error));
			LOG.error(LoggingUtil.pojoToJson(logPayload));
		}
	}

	private static <T extends Throwable> T findCause(Throwable error, Class<T> targetType) {
		Throwable current = error;
		while (null != current) {
			if (targetType.isInstance(current)) {
				return targetType.cast(current);
			}
			current = current.getCause();
		}
		return null;
	}

	private static Throwable rootCause(Throwable error) {
		Throwable current = error;
		while (null != current.getCause()) {
			current = current.getCause();
		}
		return current;
	}

}
