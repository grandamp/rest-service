package org.keysupport.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.keysupport.api.singletons.HTTPClientSingleton;

import com.sun.net.httpserver.HttpServer;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class HTTPClientUrlHandlerTest {

	private HttpServer server;
	private SimpleMeterRegistry registry;

	@AfterEach
	void tearDown() {
		if (null != registry) {
			HTTPClientSingleton.getInstance().unbind(registry);
		}
		if (null != server) {
			server.stop(0);
		}
	}

	@Test
	void routesGetConditionalGetAndOcspPostThroughHttpClientSingleton() throws Exception {
		HTTPClientSingleton.registerUrlStreamHandlerFactory();
		registry = new SimpleMeterRegistry();
		HTTPClientSingleton.getInstance().bindTo(registry);

		AtomicReference<String> seenUserAgent = new AtomicReference<>();
		AtomicReference<String> seenIfModifiedSince = new AtomicReference<>();

		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/test.crl", exchange -> {
			seenUserAgent.set(exchange.getRequestHeaders().getFirst("User-Agent"));
			String ims = exchange.getRequestHeaders().getFirst("If-Modified-Since");
			seenIfModifiedSince.set(ims);
			if (null != ims && !ims.isBlank()) {
				exchange.sendResponseHeaders(304, -1);
			} else {
				byte[] body = "crl-bytes".getBytes(StandardCharsets.UTF_8);
				exchange.sendResponseHeaders(200, body.length);
				try (OutputStream os = exchange.getResponseBody()) {
					os.write(body);
				}
			}
			exchange.close();
		});
		server.createContext("/ocsp", exchange -> {
			byte[] reqBody = exchange.getRequestBody().readAllBytes();
			byte[] respBody = ("ocsp-ok-" + reqBody.length).getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(200, respBody.length);
			try (OutputStream os = exchange.getResponseBody()) {
				os.write(respBody);
			}
			exchange.close();
		});
		server.start();

		int port = server.getAddress().getPort();

		// 1. CRL GET (verifies custom User-Agent + 200)
		HttpURLConnection crlConn = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/test.crl").toURL()
				.openConnection();
		assertEquals(200, crlConn.getResponseCode());
		assertEquals("crl-bytes", new String(crlConn.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
		assertNotNull(seenUserAgent.get());
		assertTrue(!seenUserAgent.get().startsWith("Java/"), "Expected custom User-Agent, got: " + seenUserAgent.get());

		// 2. Conditional GET (If-Modified-Since -> 304)
		HttpURLConnection condConn = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/test.crl").toURL()
				.openConnection();
		condConn.setIfModifiedSince(1_700_000_000_000L);
		assertEquals(304, condConn.getResponseCode());
		assertNotNull(seenIfModifiedSince.get());

		// 3. OCSP POST
		HttpURLConnection ocspConn = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/ocsp").toURL()
				.openConnection();
		ocspConn.setRequestMethod("POST");
		ocspConn.setDoOutput(true);
		ocspConn.setRequestProperty("Content-Type", "application/ocsp-request");
		try (OutputStream os = ocspConn.getOutputStream()) {
			os.write(new byte[] { 1, 2, 3, 4 });
		}
		assertEquals(200, ocspConn.getResponseCode());
		assertEquals("ocsp-ok-4", new String(ocspConn.getInputStream().readAllBytes(), StandardCharsets.UTF_8));

		// 4. OCSP GET (RFC 6960 / com.sun.security.ocsp.useget=true)
		HttpURLConnection ocspGetConn = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/ocsp/MFkw")
				.toURL().openConnection();
		ocspGetConn.setRequestProperty("Accept", "application/ocsp-response");
		assertEquals(200, ocspGetConn.getResponseCode());

		// 5. Verify Micrometer metrics recorded for CRL (200 + 304) and OCSP (POST + GET)
		assertEquals(1L, registry.get(HTTPClientSingleton.METRIC_HTTP_FETCH)
				.tag("type", "crl").tag("host", "127.0.0.1").tag("status", "200").timer().count());
		assertEquals(1L, registry.get(HTTPClientSingleton.METRIC_HTTP_FETCH)
				.tag("type", "crl").tag("status", "304").timer().count());
		assertEquals(1L, registry.get(HTTPClientSingleton.METRIC_HTTP_FETCH)
				.tag("type", "ocsp").tag("method", "POST").tag("status", "200").timer().count());
		assertEquals(1L, registry.get(HTTPClientSingleton.METRIC_HTTP_FETCH)
				.tag("type", "ocsp").tag("method", "GET").tag("status", "200").timer().count());
	}

	@Test
	void sendAndMeasureRetriesOnceOnConnectionReset() throws Exception {
		java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger(0);
		try (java.net.ServerSocket server = new java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress())) {
			Thread t = new Thread(() -> {
				try {
					try (java.net.Socket s1 = server.accept()) {
						attempts.incrementAndGet();
						s1.setSoLinger(true, 0);
					}
					try (java.net.Socket s2 = server.accept()) {
						attempts.incrementAndGet();
						java.io.BufferedReader br = new java.io.BufferedReader(
								new java.io.InputStreamReader(s2.getInputStream(), java.nio.charset.StandardCharsets.US_ASCII));
						String line;
						while (null != (line = br.readLine()) && !line.isEmpty()) {
						}
						byte[] body = "ok".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
						java.io.OutputStream out = s2.getOutputStream();
						out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n")
								.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
						out.write(body);
						out.flush();
					}
				} catch (Exception ignored) {
				}
			});
			t.setDaemon(true);
			t.start();
			java.net.URI uri = java.net.URI.create("http://127.0.0.1:" + server.getLocalPort() + "/crl/test.crl");
			byte[] data = HTTPClientSingleton.getInstance().getData(uri, "application/pkix-crl");
			assertNotNull(data);
			assertEquals("ok", new String(data, java.nio.charset.StandardCharsets.US_ASCII));
			assertEquals(2, attempts.get());
		}
	}

}
