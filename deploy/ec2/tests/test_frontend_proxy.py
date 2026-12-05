"""Check the production Nginx image against an isolated HTTP upstream."""

import base64
import http.client
import json
import os
import pathlib
import shutil
import ssl
import subprocess
import tempfile
import time
import unittest
import uuid


IMAGE = os.environ.get("HOPS_FRONTEND_TEST_IMAGE")
LIMIT = 7 * 1024 * 1024
UPSTREAM = r'''
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json

class Handler(BaseHTTPRequestHandler):
    uploads = 0

    def log_message(self, *args):
        pass

    def do_GET(self):
        if self.path == '/api/v2/proxy-fixture/uploads':
            self.respond(200, {'uploads': Handler.uploads})
        elif self.path == '/api/v2/auth/me':
            self.respond(401, {'code': 'UNAUTHENTICATED'})
        elif self.path.startswith('/v3/api-docs'):
            self.respond(200, {'openapi': '3.1.0'})
        else:
            self.respond(404, {'code': 'NOT_FOUND'})

    def do_POST(self):
        size = len(self.rfile.read(int(self.headers.get('Content-Length', 0))))
        if self.path.startswith('/api/v2/image-attachments'):
            Handler.uploads += 1
        if 'reject=1' in self.path:
            self.respond(413, {'code': 'UPSTREAM_TOO_LARGE'})
        else:
            self.respond(200, {'size': size, 'method': self.command, 'path': self.path})

    def respond(self, status, body):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        self.send_header('X-Upstream', 'fixture')
        self.end_headers()
        self.wfile.write(data)

ThreadingHTTPServer(('0.0.0.0', 8080), Handler).serve_forever()
'''


@unittest.skipUnless(IMAGE, "Set HOPS_FRONTEND_TEST_IMAGE to a locally built production frontend image")
class FrontendProxyTest(unittest.TestCase):
    @classmethod
    def docker(cls, *args):
        result = subprocess.run(["docker", *args], capture_output=True, text=True, check=True)
        return result.stdout.strip()

    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory(prefix="hops-proxy-test-")
        cls.addClassCleanup(cls.tmp.cleanup)
        cls.root = pathlib.Path(cls.tmp.name)
        cls.network = "hops-proxy-test-" + uuid.uuid4().hex[:12]
        cls.web = cls.network + "-web"
        cls.upstream = cls.network + "-upstream"
        cls.docker("network", "create", cls.network)
        cls.addClassCleanup(cls.clean_docker)

        openssl = os.environ.get("HOPS_TEST_OPENSSL") or shutil.which("openssl")
        if not openssl and os.name == "nt":
            openssl = r"C:\Program Files\Git\usr\bin\openssl.exe"
        if not openssl:
            raise RuntimeError("OpenSSL is required to generate a temporary test certificate")
        subprocess.run([
            openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
            "-subj", "/CN=example.test", "-keyout", str(cls.root / "privkey.pem"),
            "-out", str(cls.root / "fullchain.pem"),
        ], capture_output=True, check=True)
        (cls.root / "upstream.py").write_text(UPSTREAM, encoding="utf-8")
        cls.docker(
            "run", "-d", "--name", cls.upstream, "--network", cls.network,
            "--network-alias", "hops-spring", "--mount",
            f"type=bind,source={cls.root.as_posix()},target=/qa,readonly",
            os.environ.get("HOPS_PROXY_PYTHON_IMAGE", "python:3.13-alpine"), "python", "/qa/upstream.py",
        )
        cls.docker(
            "run", "-d", "--name", cls.web, "--network", cls.network,
            "-p", "127.0.0.1::443", "-p", "127.0.0.1::80",
            "-e", "HOPS_PUBLIC_HOST=example.test", "-e", "NGINX_ENVSUBST_FILTER=^HOPS_PUBLIC_HOST$",
            "--mount", f"type=bind,source={cls.root.as_posix()},target=/etc/letsencrypt/live/example.test,readonly",
            IMAGE,
        )
        cls.port = int(cls.docker("port", cls.web, "443/tcp").rsplit(":", 1)[1])
        cls.http_port = int(cls.docker("port", cls.web, "80/tcp").rsplit(":", 1)[1])
        cls.context = ssl._create_unverified_context()  # Only the temporary, loopback test certificate.
        cls.docker("exec", cls.web, "nginx", "-t")
        for _ in range(50):
            try:
                if cls.request("GET", "/api/v2/auth/me")[0] == 401:
                    break
            except (OSError, http.client.HTTPException):
                pass
            time.sleep(0.1)
        else:
            raise RuntimeError("The isolated proxy fixture did not become ready")

    @classmethod
    def clean_docker(cls):
        subprocess.run(["docker", "rm", "-f", cls.web, cls.upstream], capture_output=True)
        subprocess.run(["docker", "network", "rm", cls.network], capture_output=True)

    @classmethod
    def request(cls, method, path, body=None, *, chunked=False, headers=None):
        connection = http.client.HTTPSConnection("127.0.0.1", cls.port, context=cls.context, timeout=20)
        try:
            connection.request(method, path, body=body, headers={"Host": "example.test", **(headers or {})},
                               encode_chunked=chunked)
            response = connection.getresponse()
            return response.status, dict(response.getheaders()), response.read()
        finally:
            connection.close()

    def upload_count(self):
        status, _, data = self.request("GET", "/api/v2/proxy-fixture/uploads")
        self.assertEqual(status, 200)
        return json.loads(data)["uploads"]

    def assert_edge_rejection(self, body, *, chunked=False, path="/api/v2/image-attachments"):
        before = self.upload_count()
        status, headers, data = self.request("POST", path, body, chunked=chunked,
                                             headers={"X-Request-Id": "not-a-uuid"})
        self.assertEqual(status, 413)
        self.assertTrue(headers["Content-Type"].startswith("application/json"))
        error = json.loads(data)
        self.assertEqual(error["code"], "PAYLOAD_TOO_LARGE")
        self.assertFalse(error["retryable"])
        self.assertEqual(error["fieldErrors"], [])
        self.assertEqual(str(uuid.UUID(error["requestId"])), error["requestId"])
        self.assertEqual(headers["X-Request-Id"], error["requestId"])
        self.assertEqual(headers["Cache-Control"], "no-store")
        self.assertEqual(headers["X-Content-Type-Options"], "nosniff")
        self.assertNotIn("X-Upstream", headers)
        self.assertEqual(self.upload_count(), before)
        return error["requestId"]

    def test_five_mib_base64_json_reaches_upstream(self):
        encoded = base64.b64encode(b"x" * (5 * 1024 * 1024)).decode()
        body = json.dumps({"requestId": str(uuid.uuid4()), "mediaType": "image/png", "dataBase64": encoded}).encode()
        status, headers, data = self.request("POST", "/api/v2/image-attachments", body,
                                             headers={"Content-Type": "application/json"})
        self.assertLess(len(body), LIMIT)
        self.assertEqual(status, 200)
        self.assertEqual(headers["X-Upstream"], "fixture")
        self.assertEqual(json.loads(data)["size"], len(body))

    def test_exact_request_limit_reaches_upstream(self):
        status, _, data = self.request("POST", "/api/v2/image-attachments", b"x" * LIMIT)
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(data)["size"], LIMIT)

    def test_one_byte_over_limit_is_json_413_before_upstream(self):
        self.assert_edge_rejection(b"x" * (LIMIT + 1))

    def test_chunked_body_over_limit_is_rejected_before_upstream(self):
        body = (part for part in [b"x" * (1024 * 1024)] * 7 + [b"x"])
        self.assert_edge_rejection(body, chunked=True)

    def test_chunked_body_within_limit_is_buffered_and_forwarded(self):
        body = (part for part in [b"x" * (1024 * 1024)] * 2)
        status, _, data = self.request("POST", "/api/v2/image-attachments", body, chunked=True)
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(data)["size"], 2 * 1024 * 1024)

    def test_query_string_keeps_upload_route_and_limit(self):
        self.assert_edge_rejection(b"x" * (LIMIT + 1), path="/api/v2/image-attachments?test=1")

    def test_edge_request_ids_are_distinct(self):
        first = self.assert_edge_rejection(b"x" * (LIMIT + 1))
        second = self.assert_edge_rejection(b"x" * (LIMIT + 1))
        self.assertNotEqual(first, second)

    def test_upstream_413_is_not_replaced(self):
        status, headers, data = self.request("POST", "/api/v2/image-attachments?reject=1", b"{}")
        self.assertEqual(status, 413)
        self.assertEqual(headers["X-Upstream"], "fixture")
        self.assertEqual(json.loads(data)["code"], "UPSTREAM_TOO_LARGE")

    def test_other_api_routes_keep_the_smaller_default_limit(self):
        before = self.upload_count()
        status, _, _ = self.request("POST", "/api/v2/inquiries", b"x" * (2 * 1024 * 1024))
        self.assertEqual(status, 413)
        self.assertEqual(self.upload_count(), before)

    def test_auth_and_openapi_still_reach_upstream(self):
        for path, expected in [("/api/v2/auth/me", 401), ("/v3/api-docs/swagger-config", 200)]:
            with self.subTest(path=path):
                status, headers, _ = self.request("GET", path)
                self.assertEqual(status, expected)
                self.assertEqual(headers["X-Upstream"], "fixture")

    def test_frontend_routes_still_serve_the_application(self):
        for path in ["/", "/inquiries/example/chat"]:
            with self.subTest(path=path):
                status, headers, data = self.request("GET", path)
                self.assertEqual(status, 200)
                self.assertTrue(headers["Content-Type"].startswith("text/html"))
                self.assertIn(b'<div id="root">', data)

    def test_http_still_redirects_to_https(self):
        connection = http.client.HTTPConnection("127.0.0.1", self.http_port, timeout=10)
        try:
            connection.request("GET", "/api/v2/auth/me", headers={"Host": "example.test"})
            response = connection.getresponse()
            self.assertEqual(response.status, 301)
            self.assertEqual(response.getheader("Location"), "https://example.test/api/v2/auth/me")
        finally:
            connection.close()


if __name__ == "__main__":
    unittest.main()
