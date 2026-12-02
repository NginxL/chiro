"""The PII service's HTTP side with stand-ins for its models: /health answers while a
model call runs, and the calls run one at a time, in the order they came. Needs Flask only:

    pip install flask==3.1.3   # as pii/requirements.txt pins it
    python -m unittest discover -s pii/tests -v
"""

import json
import sys
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "app"))

from api import BUSY, ModelQueue, create_app, server  # noqa: E402


class Model:
    """A model that holds each call until it is let go, and notes what ran and how many at once."""

    def __init__(self):
        self.go = threading.Event()
        self.started = threading.Semaphore(0)
        self.ran: list[str] = []
        self.running = 0
        self.most = 0
        self._lock = threading.Lock()

    def _call(self, name: str, text: str):
        with self._lock:
            self.running += 1
            self.most = max(self.most, self.running)
            self.ran.append(f"{name}:{text}")
        self.started.release()
        self.go.wait(10)
        with self._lock:
            self.running -= 1

    def analyze(self, text: str):
        self._call("analyze", text)
        return [SimpleNamespace(entity_type="PERSON", start=0, end=len(text), score=0.9)]

    def score(self, text: str) -> float:
        self._call("injection", text)
        return 0.01


class ApiTest(unittest.TestCase):
    def setUp(self):
        self.model = Model()
        self.queue = ModelQueue(limit=3)
        injection = SimpleNamespace(score=self.model.score, version="inj-test", threshold=0.5)
        app = create_app({"ready": True, "version": "l-test"}, self.model.analyze, injection, self.queue, 100)
        self.server = server(app, "127.0.0.1", 0)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.base = f"http://127.0.0.1:{self.server.socket.getsockname()[1]}"
        self.answers: dict[str, tuple[int, dict]] = {}

    def tearDown(self):
        self.model.go.set()
        self.server.shutdown()
        self.server.server_close()

    def request(self, path: str, text=None, timeout: float = 10, body: dict | None = None) -> tuple[int, dict]:
        """GET without a text or body, else POST."""
        if text is not None:
            body = {"text": text}
        data = None if body is None else json.dumps(body).encode()
        req = urllib.request.Request(self.base + path, data=data, headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return r.status, json.load(r)
        except urllib.error.HTTPError as e:
            return e.code, json.load(e)

    def send(self, path: str, text: str) -> threading.Thread:
        """POSTs in the background; the answer lands in self.answers[text]."""
        t = threading.Thread(target=lambda: self.answers.__setitem__(text, self.request(path, text)), daemon=True)
        t.start()
        return t

    def wait_queued(self, n: int):
        deadline = time.monotonic() + 5
        while self.queue.queued != n:
            self.assertLess(time.monotonic(), deadline, f"never {n} calls queued")
            time.sleep(0.01)

    def test_health_answers_while_a_model_call_runs(self):
        call = self.send("/analyze", "Erika")
        self.assertTrue(self.model.started.acquire(timeout=5), "the analysis never started")
        start = time.monotonic()
        status, health = self.request("/health", timeout=2)
        self.assertLess(time.monotonic() - start, 1)
        self.assertEqual(200, status)
        self.assertEqual({"ready": True, "version": "l-test", "queued": 1}, health)
        self.model.go.set()
        call.join(5)
        status, body = self.answers["Erika"]
        self.assertEqual(200, status)
        self.assertEqual("l-test", body["version"])
        self.assertEqual([{"type": "PERSON", "start": 0, "end": 5, "score": 0.9}], body["results"])

    def test_model_calls_run_one_at_a_time_in_the_order_they_came(self):
        calls = [self.send("/analyze", "a")]
        self.assertTrue(self.model.started.acquire(timeout=5))
        calls.append(self.send("/injection", "b"))
        self.wait_queued(2)
        calls.append(self.send("/analyze", "c"))
        self.wait_queued(3)
        self.assertEqual(["analyze:a"], self.model.ran)
        self.model.go.set()
        for c in calls:
            c.join(5)
        self.assertEqual(["analyze:a", "injection:b", "analyze:c"], self.model.ran)
        self.assertEqual(1, self.model.most)
        self.assertEqual({"a": 200, "b": 200, "c": 200}, {k: v[0] for k, v in self.answers.items()})
        self.assertEqual({"version": "inj-test", "score": 0.01, "attack": False},
                         {k: v for k, v in self.answers["b"][1].items() if k != "ms"})
        self.assertEqual(0, self.queue.queued)

    def test_a_full_queue_answers_busy_at_once(self):
        calls = [self.send("/analyze", "a")]
        self.assertTrue(self.model.started.acquire(timeout=5))
        calls.append(self.send("/analyze", "b"))
        self.wait_queued(2)
        calls.append(self.send("/analyze", "c"))
        self.wait_queued(3)
        with self.assertLogs("chiro-pii", "WARNING") as logged:
            status, body = self.request("/injection", "d", timeout=2)
        self.assertEqual(503, status)
        self.assertEqual({"error": BUSY}, body, "a fixed sentence, nothing from the exception")
        self.assertIn("/injection refused: busy: 3 calls", logged.output[0])
        self.model.go.set()
        for c in calls:
            c.join(5)
        self.assertEqual(["analyze:a", "analyze:b", "analyze:c"], self.model.ran)

    def test_bad_requests_never_reach_the_models(self):
        self.assertEqual(400, self.request("/analyze", body={})[0])
        self.assertEqual(400, self.request("/injection", body={"text": 5})[0])
        self.assertEqual(413, self.request("/analyze", "x" * 101)[0])
        self.assertEqual(413, self.request("/injection", "x" * 101)[0])
        self.assertEqual([], self.model.ran)


if __name__ == "__main__":
    unittest.main()
