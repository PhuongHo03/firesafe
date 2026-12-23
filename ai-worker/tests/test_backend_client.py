import json
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest
import requests

from src.repositories.backend_client import BackendClient


@pytest.fixture
def backend():
    """A backend whose tokens can be expired by the test."""
    state = {"logins": 0, "valid": None, "calls": [], "fail": 0}

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            if self.path.endswith("/auth/login"):
                state["logins"] += 1
                state["valid"] = f"token-{state['logins']}"
                return self._reply(200, {"token": state["valid"]})
            if self.headers["Authorization"] != f"Bearer {state['valid']}":
                return self._reply(403, {})
            if state["fail"]:
                state["fail"] -= 1
                return self._reply(500, {})
            state["calls"].append((self.path, body))
            return self._reply(200, {"reserved": True, "reservationToken": "r"})

        def _reply(self, status, body):
            data = json.dumps(body).encode()
            self.send_response(status)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *args):
            pass

    server = HTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    state["client"] = BackendClient(f"http://127.0.0.1:{server.server_port}", "worker@test", "pw")
    yield state
    server.shutdown()


def test_logs_in_again_when_the_token_has_expired(backend):
    client = backend["client"]
    client.reserve_alert(1, "fire")
    backend["valid"] = "expired-on-the-server"

    assert client.reserve_alert(1, "fire")["reserved"]
    assert backend["logins"] == 2


def test_sends_the_time_of_detection_in_vietnam_time(backend):
    from datetime import datetime, timezone

    backend["client"].create_alert(1, "fire", 0.9, "http://img", "r", datetime(2026, 1, 1, 0, 0, 5, tzinfo=timezone.utc))

    path, body = backend["calls"][-1]
    assert path == "/api/v1/alerts"
    assert body["detectedAt"] == "2026-01-01T07:00:05"


def test_other_errors_reach_the_caller(backend):
    backend["fail"] = 1
    with pytest.raises(requests.HTTPError):
        backend["client"].reserve_alert(1, "fire")
