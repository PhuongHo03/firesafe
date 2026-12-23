import threading
import time
from types import SimpleNamespace

import numpy as np
import pytest

from src.services import alert_dispatcher, camera_worker
from src.services.alert_dispatcher import AlertDispatcher, PendingAlert
from src.services.camera_worker import CameraWorker, rtsp_url_variants
from src.services.inference_scheduler import InferenceResult, InferenceScheduler
from src.services.sustained_detection import SustainedDetection


class FakeBackend:
    def __init__(self, failures=0, reserved=True):
        self.failures, self.reserved, self.alerts, self.reservations = failures, reserved, [], 0

    def reserve_alert(self, camera_id, label):
        self.reservations += 1
        return {"reserved": self.reserved, "reservationToken": "r"}

    def create_alert(self, *args):
        if self.failures:
            self.failures -= 1
            raise ConnectionError("backend is down")
        self.alerts.append(args)


class FakeStorage:
    def __init__(self, failures=0):
        self.failures, self.uploads = failures, 0

    def upload(self, camera_id, label, image):
        if self.failures:
            self.failures -= 1
            raise ConnectionError("storage is down")
        self.uploads += 1
        return "http://img"


@pytest.fixture(autouse=True)
def short_retries(monkeypatch):
    monkeypatch.setattr(alert_dispatcher, "RETRY_DELAYS_SECONDS", (0.01,) * 5)


def _wait(condition, seconds=3.0):
    deadline = time.time() + seconds
    while not condition() and time.time() < deadline:
        time.sleep(0.005)
    assert condition()


@pytest.mark.parametrize("backend, storage", [(FakeBackend(failures=2), FakeStorage()), (FakeBackend(), FakeStorage(failures=3))])
def test_alert_survives_a_short_outage_without_reserving_twice(backend, storage):
    sent = []
    dispatcher = AlertDispatcher(1, backend, storage, lambda: sent.append(1))
    dispatcher.start()
    dispatcher.submit(PendingAlert("fire", 0.9, b"png"))

    _wait(lambda: sent)
    assert (backend.reservations, storage.uploads, len(backend.alerts)) == (1, 1, 1)
    _wait(lambda: not dispatcher.busy)
    dispatcher.stop()


def test_gives_up_after_the_last_retry_and_stays_usable():
    backend = FakeBackend(failures=6)
    dispatcher = AlertDispatcher(1, backend, FakeStorage(), lambda: None)
    dispatcher.start()
    dispatcher.submit(PendingAlert("fire", 0.9, b"png"))
    _wait(lambda: not dispatcher.busy)
    assert not backend.alerts

    dispatcher.submit(PendingAlert("fire", 0.9, b"png"))
    _wait(lambda: backend.alerts)
    dispatcher.stop()


def test_sustained_detection_tolerates_missed_frames_but_not_isolated_ones():
    def alert_at(pattern):
        rule = SustainedDetection(3.0, 1.0)
        return next((t for t, seen in enumerate(pattern) if rule.observe(float(t), seen == "x")), None)

    assert alert_at("xxxx") == 3
    assert alert_at("xx.xx") == 4
    assert alert_at("x.x.x.x") == 6
    assert alert_at("xxx") is None
    assert alert_at("x..x..x..x..x") is None


def _worker(backend, **overrides):
    config = SimpleNamespace(
        camera_id=1, conf=0.25, detection_interval_seconds=1.0, sustained_detection_seconds=3.0,
        alert_cooldown_seconds=30.0, overlay_ttl_seconds=2.0, alert_labels=frozenset({"fire", "smoke"}), **overrides,
    )
    worker = CameraWorker(config, SimpleNamespace(), SimpleNamespace(unregister=lambda camera_id: None))
    worker._dispatcher = AlertDispatcher(1, backend, FakeStorage(), worker._mark_alert_sent)
    worker._dispatcher.start()
    worker._running = True
    return worker


def _result(seq, label=None):
    if label is None:
        boxes = []
    else:
        class Boxes:
            cls, conf, xyxy = np.array([0.0]), np.array([0.8]), np.array([[1.0, 1.0, 9.0, 9.0]])

            def __len__(self):
                return 1

        boxes = Boxes()
    detection = SimpleNamespace(boxes=boxes, names={0: label or ""})
    return InferenceResult(1, np.zeros((16, 16, 3), np.uint8), seq, 0.0, 5.0, detection)


def test_worker_alerts_once_per_cooldown_and_ignores_other_labels(monkeypatch):
    clock = SimpleNamespace(now=5.0)
    monkeypatch.setattr(camera_worker.time, "monotonic", lambda: clock.now)
    backend = FakeBackend()
    worker = _worker(backend)

    for seq in range(1, 6):
        clock.now += 1
        worker.handle_inference_result(_result(seq, "person"))
    assert backend.reservations == 0

    for seq in range(6, 26):
        clock.now += 1
        worker.handle_inference_result(_result(seq, "Fire"))
        time.sleep(0.005)
    monkeypatch.undo()
    _wait(lambda: backend.alerts)
    worker.stop()
    assert len(backend.alerts) == 1


def test_a_slow_backend_does_not_hold_up_inference():
    release = threading.Event()
    backend = FakeBackend()
    backend.reserve_alert = lambda *args: release.wait(5) or {"reserved": False}
    worker = _worker(backend)
    worker._sustained_detection = SustainedDetection(0.0, 1.0)

    started = time.perf_counter()
    worker.handle_inference_result(_result(1, "smoke"))
    assert time.perf_counter() - started < 0.5
    release.set()
    worker.stop()


def test_scheduler_batches_frames_from_different_cameras(monkeypatch):
    monkeypatch.setattr(
        "src.services.inference_scheduler.YoloDetector",
        lambda path: SimpleNamespace(predict_batch=lambda frames, conf: [f"r{len(frames)}"] * len(frames)),
    )
    scheduler = InferenceScheduler(None, batch_max_size=4, batch_max_wait_ms=0, idle_sleep_ms=1)
    seen = {}

    def camera(camera_id):
        pending = [SimpleNamespace(camera_id=camera_id, frame=camera_id, frame_seq=1, captured_at=0.0, conf=0.25)]
        return SimpleNamespace(
            config=SimpleNamespace(camera_id=camera_id),
            inference_candidate=lambda now: pending[0] if pending else None,
            mark_inference_submitted=lambda seq, now: pending.clear(),
            handle_inference_result=lambda result: seen.update({camera_id: result.result}),
        )

    for camera_id in (1, 2, 3):
        scheduler.register(camera(camera_id))
    scheduler.start()
    _wait(lambda: len(seen) == 3)
    scheduler.unregister(1)
    status = scheduler.status()
    scheduler.stop()

    assert set(seen.values()) == {"r3"}
    assert (status["registeredCameras"], status["batchesTotal"], status["framesInferredTotal"]) == (2, 1, 3)


def test_falls_back_to_the_camera_substream():
    assert rtsp_url_variants("rtsp://cam/Streaming/Channels/101") == [
        "rtsp://cam/Streaming/Channels/101", "rtsp://cam/Streaming/Channels/102",
    ]
    assert rtsp_url_variants("rtsp://cam/live") == ["rtsp://cam/live"]
