package org.keysupport.api.singletons;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.Principal;
import java.security.cert.Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;

/**
 * {@link HttpURLConnection} and {@link HttpsURLConnection} adapters backed by
 * {@link HTTPClientSingleton}'s shared {@code java.net.http.HttpClient}.
 */
final class HTTPClientUrlConnection {

	private HTTPClientUrlConnection() {
	}

	static HttpURLConnection open(URL url) {
		if ("https".equalsIgnoreCase(url.getProtocol())) {
			return new AdapterHttps(url);
		}
		return new AdapterHttp(url);
	}

	private static final class TransportState {
		private final URL url;
		private final Map<String, List<String>> requestHeaders = new LinkedHashMap<>();
		private final ByteArrayOutputStream requestBody = new ByteArrayOutputStream();
		private boolean executed;
		private HttpResponse<byte[]> response;
		private IOException failure;
		private Map<String, List<String>> responseHeaders;
		private List<String> headerKeys;

		TransportState(URL url) {
			this.url = url;
		}

		void setRequestProperty(String key, String value) {
			if (null == key) {
				return;
			}
			List<String> list = new ArrayList<>();
			if (null != value) {
				list.add(value);
			}
			requestHeaders.put(key, list);
		}

		void addRequestProperty(String key, String value) {
			if (null == key || null == value) {
				return;
			}
			requestHeaders.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
		}

		Map<String, List<String>> getRequestProperties() {
			return Collections.unmodifiableMap(requestHeaders);
		}

		String getRequestProperty(String key) {
			if (null == key) {
				return null;
			}
			for (Map.Entry<String, List<String>> e : requestHeaders.entrySet()) {
				if (key.equalsIgnoreCase(e.getKey()) && !e.getValue().isEmpty()) {
					return e.getValue().get(0);
				}
			}
			return null;
		}

		OutputStream getOutputStream(boolean doOutput) throws IOException {
			if (!doOutput) {
				throw new IOException("doOutput is false");
			}
			return requestBody;
		}

		synchronized void execute(String method, int readTimeoutMs, long ifModifiedSince) throws IOException {
			if (executed) {
				if (null != failure) {
					throw failure;
				}
				return;
			}
			executed = true;

			URI uri;
			try {
				uri = url.toURI();
			} catch (URISyntaxException e) {
				failure = new IOException("Invalid URI: " + url, e);
				throw failure;
			}

			String effectiveMethod = null != method ? method.toUpperCase(Locale.ROOT) : "GET";
			HttpRequest.Builder builder = HttpRequest.newBuilder().uri(uri);
			if (readTimeoutMs > 0) {
				builder.timeout(Duration.ofMillis(readTimeoutMs));
			} else {
				builder.timeout(HTTPClientSingleton.DEFAULT_REQUEST_TIMEOUT);
			}

			boolean hasUserAgent = false;
			boolean hasIfModifiedSince = false;
			for (Map.Entry<String, List<String>> e : requestHeaders.entrySet()) {
				String name = e.getKey();
				if ("User-Agent".equalsIgnoreCase(name)) {
					hasUserAgent = true;
				} else if ("If-Modified-Since".equalsIgnoreCase(name)) {
					hasIfModifiedSince = true;
				}
				// java.net.http.HttpClient manages restricted headers (Host, Content-Length, Connection)
				if ("Host".equalsIgnoreCase(name) || "Content-Length".equalsIgnoreCase(name)
						|| "Connection".equalsIgnoreCase(name)) {
					continue;
				}
				for (String val : e.getValue()) {
					builder.header(name, val);
				}
			}
			if (!hasUserAgent) {
				builder.header("User-Agent", HTTPClientSingleton.USER_AGENT);
			}
			if (!hasIfModifiedSince && ifModifiedSince > 0) {
				String rfc1123 = DateTimeFormatter.RFC_1123_DATE_TIME
						.format(Instant.ofEpochMilli(ifModifiedSince).atOffset(ZoneOffset.UTC));
				builder.header("If-Modified-Since", rfc1123);
			}

			byte[] bodyBytes = requestBody.toByteArray();
			if ("POST".equals(effectiveMethod) || "PUT".equals(effectiveMethod) || bodyBytes.length > 0) {
				builder.method(effectiveMethod, HttpRequest.BodyPublishers.ofByteArray(bodyBytes));
			} else {
				builder.method(effectiveMethod, HttpRequest.BodyPublishers.noBody());
			}

			HttpRequest request = builder.build();
			try {
				response = HTTPClientSingleton.getInstance().sendAndMeasure(request, effectiveMethod, uri,
						getRequestProperty("Content-Type"), getRequestProperty("Accept"));
			} catch (IOException e) {
				failure = e;
				throw e;
			}
		}

		Map<String, List<String>> headers() {
			if (null == responseHeaders) {
				Map<String, List<String>> map = new LinkedHashMap<>();
				if (null != response) {
					map.put(null, List.of("HTTP/1.1 " + response.statusCode()));
					map.putAll(response.headers().map());
				}
				responseHeaders = Collections.unmodifiableMap(map);
				headerKeys = new ArrayList<>(responseHeaders.keySet());
			}
			return responseHeaders;
		}

		String getHeaderField(String name) {
			if (null == name) {
				List<String> statusLine = headers().get(null);
				return null != statusLine && !statusLine.isEmpty() ? statusLine.get(0) : null;
			}
			for (Map.Entry<String, List<String>> e : headers().entrySet()) {
				if (null != e.getKey() && name.equalsIgnoreCase(e.getKey()) && !e.getValue().isEmpty()) {
					return e.getValue().get(0);
				}
			}
			return null;
		}

		String getHeaderFieldKey(int n) {
			headers();
			if (n < 0 || n >= headerKeys.size()) {
				return null;
			}
			return headerKeys.get(n);
		}

		String getHeaderField(int n) {
			String key = getHeaderFieldKey(n);
			if (n == 0 && null == key) {
				return getHeaderField((String) null);
			}
			if (null == key) {
				return null;
			}
			List<String> vals = headers().get(key);
			return null != vals && !vals.isEmpty() ? vals.get(0) : null;
		}

		InputStream getInputStream(String method, int readTimeoutMs, long ifModifiedSince) throws IOException {
			execute(method, readTimeoutMs, ifModifiedSince);
			int code = response.statusCode();
			if (code >= 400) {
				throw new IOException("Server returned HTTP response code: " + code + " for URL: " + url);
			}
			byte[] body = response.body();
			return new ByteArrayInputStream(null != body ? body : new byte[0]);
		}

		InputStream getErrorStream() {
			if (!executed || null == response || response.statusCode() < 400) {
				return null;
			}
			byte[] body = response.body();
			return new ByteArrayInputStream(null != body ? body : new byte[0]);
		}

		Optional<SSLSession> sslSession() {
			return null != response ? response.sslSession() : Optional.empty();
		}
	}

	private static final class AdapterHttp extends HttpURLConnection {
		private final TransportState state;

		AdapterHttp(URL url) {
			super(url);
			this.state = new TransportState(url);
		}

		@Override
		public void connect() throws IOException {
			state.execute(method, getReadTimeout(), getIfModifiedSince());
			connected = true;
		}

		@Override
		public void disconnect() {
			// Managed by shared HttpClient pool
		}

		@Override
		public boolean usingProxy() {
			return false;
		}

		@Override
		public void setRequestProperty(String key, String value) {
			state.setRequestProperty(key, value);
		}

		@Override
		public void addRequestProperty(String key, String value) {
			state.addRequestProperty(key, value);
		}

		@Override
		public String getRequestProperty(String key) {
			return state.getRequestProperty(key);
		}

		@Override
		public Map<String, List<String>> getRequestProperties() {
			return state.getRequestProperties();
		}

		@Override
		public OutputStream getOutputStream() throws IOException {
			return state.getOutputStream(doOutput);
		}

		@Override
		public int getResponseCode() throws IOException {
			connect();
			return state.response.statusCode();
		}

		@Override
		public String getResponseMessage() throws IOException {
			connect();
			return String.valueOf(state.response.statusCode());
		}

		@Override
		public InputStream getInputStream() throws IOException {
			return state.getInputStream(method, getReadTimeout(), getIfModifiedSince());
		}

		@Override
		public InputStream getErrorStream() {
			return state.getErrorStream();
		}

		@Override
		public String getHeaderField(String name) {
			try {
				connect();
			} catch (IOException ignored) {
				return null;
			}
			return state.getHeaderField(name);
		}

		@Override
		public String getHeaderFieldKey(int n) {
			try {
				connect();
			} catch (IOException ignored) {
				return null;
			}
			return state.getHeaderFieldKey(n);
		}

		@Override
		public String getHeaderField(int n) {
			try {
				connect();
			} catch (IOException ignored) {
				return null;
			}
			return state.getHeaderField(n);
		}

		@Override
		public Map<String, List<String>> getHeaderFields() {
			try {
				connect();
			} catch (IOException ignored) {
				return Collections.emptyMap();
			}
			return state.headers();
		}
	}

	private static final class AdapterHttps extends HttpsURLConnection {
		private final TransportState state;

		AdapterHttps(URL url) {
			super(url);
			this.state = new TransportState(url);
		}

		@Override
		public void connect() throws IOException {
			state.execute(method, getReadTimeout(), getIfModifiedSince());
			connected = true;
		}

		@Override
		public void disconnect() {
			// Managed by shared HttpClient pool
		}

		@Override
		public boolean usingProxy() {
			return false;
		}

		@Override
		public void setRequestProperty(String key, String value) {
			state.setRequestProperty(key, value);
		}

		@Override
		public void addRequestProperty(String key, String value) {
			state.addRequestProperty(key, value);
		}

		@Override
		public String getRequestProperty(String key) {
			return state.getRequestProperty(key);
		}

		@Override
		public Map<String, List<String>> getRequestProperties() {
			return state.getRequestProperties();
		}

		@Override
		public OutputStream getOutputStream() throws IOException {
			return state.getOutputStream(doOutput);
		}

		@Override
		public int getResponseCode() throws IOException {
			connect();
			return state.response.statusCode();
		}

		@Override
		public String getResponseMessage() throws IOException {
			connect();
			return String.valueOf(state.response.statusCode());
		}

		@Override
		public InputStream getInputStream() throws IOException {
			return state.getInputStream(method, getReadTimeout(), getIfModifiedSince());
		}

		@Override
		public InputStream getErrorStream() {
			return state.getErrorStream();
		}

		@Override
		public String getHeaderField(String name) {
			try {
				connect();
			} catch (IOException ignored) {
				return null;
			}
			return state.getHeaderField(name);
		}

		@Override
		public String getHeaderFieldKey(int n) {
			try {
				connect();
			} catch (IOException ignored) {
				return null;
			}
			return state.getHeaderFieldKey(n);
		}

		@Override
		public String getHeaderField(int n) {
			try {
				connect();
			} catch (IOException ignored) {
				return null;
			}
			return state.getHeaderField(n);
		}

		@Override
		public Map<String, List<String>> getHeaderFields() {
			try {
				connect();
			} catch (IOException ignored) {
				return Collections.emptyMap();
			}
			return state.headers();
		}

		@Override
		public String getCipherSuite() {
			return state.sslSession().map(SSLSession::getCipherSuite).orElse("");
		}

		@Override
		public Certificate[] getLocalCertificates() {
			return state.sslSession().map(SSLSession::getLocalCertificates).orElse(null);
		}

		@Override
		public Certificate[] getServerCertificates() throws SSLPeerUnverifiedException {
			SSLSession s = state.sslSession()
					.orElseThrow(() -> new SSLPeerUnverifiedException("No SSLSession available"));
			return s.getPeerCertificates();
		}

		@Override
		public Principal getPeerPrincipal() throws SSLPeerUnverifiedException {
			SSLSession s = state.sslSession()
					.orElseThrow(() -> new SSLPeerUnverifiedException("No SSLSession available"));
			return s.getPeerPrincipal();
		}

		@Override
		public Principal getLocalPrincipal() {
			return state.sslSession().map(SSLSession::getLocalPrincipal).orElse(null);
		}
	}
}
