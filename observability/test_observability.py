import json
import threading
import unittest
import urllib.request
from http.server import BaseHTTPRequestHandler, HTTPServer, ThreadingHTTPServer

import server as obs_server


class MockVssHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        routes = {
            "/actuator/health/liveness": {"status": "UP"},
            "/actuator/health/readiness": {"status": "UP"},
            "/actuator/metrics/vss.policies.loaded": {"measurements": [{"value": 3.0}]},
            "/actuator/metrics/vss.intermediates.cached": {"measurements": [{"value": 141.0}]},
            "/actuator/metrics/vss.validation.cache.entries": {"measurements": [{"value": 12.0}]},
            "/actuator/metrics/vss.validation.cache.hits": {"measurements": [{"value": 100.0}]},
            "/actuator/metrics/vss.validation.cache.misses": {"measurements": [{"value": 5.0}]},
            "/actuator/metrics/vss.pkix.path.discovery": {
                "measurements": [
                    {"statistic": "COUNT", "value": 10.0},
                    {"statistic": "TOTAL_TIME", "value": 0.900},
                    {"statistic": "MAX", "value": 0.250},
                ]
            },
            "/actuator/metrics/vss.pkix.path.discovery?tag=outcome:success": {
                "measurements": [
                    {"statistic": "COUNT", "value": 8.0},
                    {"statistic": "TOTAL_TIME", "value": 0.720},
                    {"statistic": "MAX", "value": 0.250},
                ]
            },
            "/actuator/metrics/vss.pkix.path.discovery?tag=outcome:fail": {
                "measurements": [
                    {"statistic": "COUNT", "value": 2.0},
                    {"statistic": "TOTAL_TIME", "value": 0.180},
                    {"statistic": "MAX", "value": 0.120},
                ]
            },
            "/actuator/metrics/vss.pkix.path.discovery.percentile?tag=outcome:success&tag=phi:0.5": {
                "measurements": [{"value": 0.080}]
            },
            "/actuator/metrics/vss.pkix.path.discovery.percentile?tag=outcome:success&tag=phi:0.95": {
                "measurements": [{"value": 0.210}]
            },
            "/actuator/metrics/vss.pkix.path.discovery.percentile?tag=outcome:success&tag=phi:0.99": {
                "measurements": [{"value": 0.245}]
            },
            "/actuator/metrics/vss.pkix.path.discovery.percentile?tag=outcome:fail&tag=phi:0.95": {
                "measurements": [{"value": 0.115}]
            },
            "/actuator/metrics/vss.pkix.path.validation": {
                "measurements": [
                    {"statistic": "COUNT", "value": 8.0},
                    {"statistic": "TOTAL_TIME", "value": 0.100},
                    {"statistic": "MAX", "value": 0.025},
                ]
            },
            "/actuator/metrics/vss.pkix.path.validation?tag=outcome:success": {
                "measurements": [
                    {"statistic": "COUNT", "value": 8.0},
                    {"statistic": "TOTAL_TIME", "value": 0.100},
                    {"statistic": "MAX", "value": 0.025},
                ]
            },
            "/actuator/metrics/vss.pkix.path.validation?tag=outcome:fail": {
                "measurements": [
                    {"statistic": "COUNT", "value": 0.0},
                    {"statistic": "TOTAL_TIME", "value": 0.0},
                    {"statistic": "MAX", "value": 0.0},
                ]
            },
            "/actuator/metrics/vss.pkix.path.validation.percentile?tag=outcome:success&tag=phi:0.5": {
                "measurements": [{"value": 0.010}]
            },
            "/actuator/metrics/vss.pkix.path.validation.percentile?tag=outcome:success&tag=phi:0.95": {
                "measurements": [{"value": 0.022}]
            },
            "/actuator/metrics/vss.pkix.path.validation.percentile?tag=outcome:success&tag=phi:0.99": {
                "measurements": [{"value": 0.025}]
            },
            "/actuator/metrics/vss.pkix.indeterminate.failures": {
                "availableTags": [
                    {"tag": "category", "values": ["no_trust_path_ee", "no_trust_path_ca"]}
                ],
                "measurements": [{"statistic": "COUNT", "value": 11.0}],
            },
            "/actuator/metrics/vss.pkix.indeterminate.failures?tag=category:no_trust_path_ee": {
                "measurements": [{"statistic": "COUNT", "value": 6.0}]
            },
            "/actuator/metrics/vss.pkix.indeterminate.failures?tag=category:no_trust_path_ca": {
                "measurements": [{"statistic": "COUNT", "value": 5.0}]
            },
            "/actuator/vssgraph": {
                "nodeCount": 2,
                "edgeCount": 1,
                "nodes": {"root": {"label": "COMMON"}, "ca1": {"label": "Test CA"}},
                "edges": [{"source": "root", "target": "ca1"}],
                "policies": [],
                "excludedFromBundle": [],
            },
        }
        payload = routes.get(self.path)
        if payload is None:
            self.send_response(404)
            self.end_headers()
            return
        body = json.dumps(payload).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, format, *args):
        pass


class ObservabilityServerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.mock_vss = HTTPServer(("127.0.0.1", 0), MockVssHandler)
        cls.mock_thread = threading.Thread(target=cls.mock_vss.serve_forever, daemon=True)
        cls.mock_thread.start()

        obs_server.VSS_BASE_URL = f"http://127.0.0.1:{cls.mock_vss.server_port}"
        obs_server._GRAPH_CACHE["data"] = None
        obs_server._STATUS_CACHE["data"] = None
        obs_server._PKIX_PREV.clear()

        cls.ui_server = ThreadingHTTPServer(("127.0.0.1", 0), obs_server.Handler)
        cls.ui_thread = threading.Thread(target=cls.ui_server.serve_forever, daemon=True)
        cls.ui_thread.start()
        cls.base = f"http://127.0.0.1:{cls.ui_server.server_port}"

    @classmethod
    def tearDownClass(cls):
        cls.ui_server.shutdown()
        cls.ui_server.server_close()
        cls.mock_vss.shutdown()
        cls.mock_vss.server_close()

    def test_healthz_and_html(self):
        with urllib.request.urlopen(f"{self.base}/healthz") as r:
            self.assertEqual(200, r.status)
            self.assertEqual({"status": "UP"}, json.loads(r.read().decode()))
        with urllib.request.urlopen(f"{self.base}/") as r:
            self.assertEqual(200, r.status)
            html_body = r.read().decode()
            self.assertIn("./api/status", html_body)
            self.assertIn("./api/graph", html_body)
            self.assertIn("PKIX Path Discovery vs. Path Validation", html_body)
            self.assertIn("class=\"vss-policy-bar\"", html_body)
            self.assertIn("id=\"anchorBar\"", html_body)
            self.assertIn("selectAnchor", html_body)

    def test_status_and_graph_subpath_endpoints(self):
        with urllib.request.urlopen(f"{self.base}/observability/api/status") as r:
            status = json.loads(r.read().decode())
            self.assertEqual("UP", status["readiness"])
            self.assertEqual("UP", status["liveness"])
            self.assertEqual(141.0, status["metrics"]["vss.intermediates.cached"])
            pkix = status["pkix"]
            self.assertTrue(pkix["available"])
            self.assertEqual(10, pkix["discovery"]["count"])
            self.assertEqual(90.0, pkix["discovery"]["avgMs"])
            self.assertEqual(90.0, pkix["discovery"]["sharePct"])
            self.assertEqual(210.0, pkix["discovery"]["success"]["p95Ms"])
            self.assertEqual(8, pkix["validation"]["count"])
            self.assertEqual(12.5, pkix["validation"]["avgMs"])
            self.assertEqual(10.0, pkix["validation"]["sharePct"])
            self.assertEqual(22.0, pkix["validation"]["success"]["p95Ms"])
            self.assertTrue(pkix["indeterminate"]["available"])
            self.assertEqual(11, pkix["indeterminate"]["total"])
            self.assertEqual(6, pkix["indeterminate"]["categories"]["no_trust_path_ee"])
            self.assertEqual(5, pkix["indeterminate"]["categories"]["no_trust_path_ca"])

        with urllib.request.urlopen(f"{self.base}/observability/api/graph") as r:
            graph = json.loads(r.read().decode())
            self.assertEqual("actuator/vssgraph", graph["telemetrySource"])
            self.assertEqual(2, graph["nodeCount"])


    def test_collect_status_skips_missing_metrics_and_collects_http_repos(self):
        class RepoMockHandler(BaseHTTPRequestHandler):
            seen_paths = []
            def do_GET(self):
                RepoMockHandler.seen_paths.append(self.path)
                routes = {
                    "/actuator/health/liveness": {"status": "UP"},
                    "/actuator/health/readiness": {"status": "UP"},
                    "/actuator/metrics": {
                        "names": [
                            "vss.policies.loaded",
                            "vss.intermediates.cached",
                            "vss.http.fetch",
                            "vss.http.bytes",
                        ]
                    },
                    "/actuator/metrics/vss.policies.loaded": {"measurements": [{"value": 3.0}]},
                    "/actuator/metrics/vss.intermediates.cached": {"measurements": [{"value": 232.0}]},
                    "/actuator/metrics/vss.http.fetch": {
                        "availableTags": [
                            {"tag": "host", "values": ["repo.fpki.gov"]},
                            {"tag": "status", "values": ["200", "4xx"]},
                        ],
                        "measurements": [{"statistic": "COUNT", "value": 5.0}],
                    },
                    "/actuator/metrics/vss.http.fetch?tag=host:repo.fpki.gov": {
                        "measurements": [
                            {"statistic": "COUNT", "value": 5.0},
                            {"statistic": "TOTAL_TIME", "value": 0.250},
                            {"statistic": "MAX", "value": 0.100},
                        ]
                    },
                    "/actuator/metrics/vss.http.bytes?tag=host:repo.fpki.gov": {
                        "measurements": [{"value": 18649.0}]
                    },
                    "/actuator/metrics/vss.http.fetch?tag=host:repo.fpki.gov&tag=status:4xx": {
                        "measurements": [{"statistic": "COUNT", "value": 1.0}]
                    },
                }
                body = routes.get(self.path)
                if body is None:
                    self.send_response(404)
                    self.end_headers()
                    return
                raw = json.dumps(body).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)
            def log_message(self, format, *args):
                return

        srv = ThreadingHTTPServer(("127.0.0.1", 0), RepoMockHandler)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            url = f"http://127.0.0.1:{srv.server_address[1]}"
            status = obs_server.collect_status(base_url=url, force=True)
            self.assertIn("repo.fpki.gov", status["httpRepos"])
            repo = status["httpRepos"]["repo.fpki.gov"]
            self.assertEqual(repo["count"], 5)
            self.assertEqual(repo["bytes"], 18649)
            self.assertEqual(repo["errors"], 1)
            # Verify missing meters were skipped without hitting Actuator
            self.assertNotIn("/actuator/metrics/vss.pkix.path.discovery", RepoMockHandler.seen_paths)
        finally:
            srv.shutdown()
            srv.server_close()


if __name__ == "__main__":
    unittest.main()
