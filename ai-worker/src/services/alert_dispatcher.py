import queue
import threading
from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Callable

RETRY_DELAYS_SECONDS = (0.5, 1.0, 1.0, 1.0, 2.0, 2.0, 5.0, 10.0, 15.0, 30.0, 30.0, 30.0)


@dataclass
class PendingAlert:
    label: str
    confidence: float
    image: bytes
    detected_at: datetime = field(default_factory=lambda: datetime.now(timezone.utc))
    reservation_token: str | None = None
    image_url: str | None = None


class AlertDispatcher:
    """
    Delivers alerts away from the inference thread, so a slow backend never blinds the other cameras,
    and keeps retrying for about two minutes, resuming at the step that failed.
    """

    def __init__(self, camera_id: int, backend, storage, on_sent: Callable[[], None]):
        self._camera_id = camera_id
        self._backend = backend
        self._storage = storage
        self._on_sent = on_sent
        self._queue: queue.Queue[PendingAlert | None] = queue.Queue(maxsize=8)
        self._stop_event = threading.Event()
        self._busy = threading.Event()
        self._thread = threading.Thread(target=self._run, daemon=True)

    def start(self):
        self._thread.start()

    def stop(self):
        self._stop_event.set()
        try:
            self._queue.put_nowait(None)
        except queue.Full:
            pass
        self._thread.join(timeout=5)

    @property
    def busy(self) -> bool:
        """True while an alert waits or is being delivered. A second one for the same fire adds nothing."""
        return self._busy.is_set()

    def submit(self, alert: PendingAlert) -> bool:
        try:
            self._queue.put_nowait(alert)
        except queue.Full:
            return False
        self._busy.set()
        return True

    def _run(self):
        while not self._stop_event.is_set():
            alert = self._queue.get()
            if alert is None:
                return
            self._deliver_with_retry(alert)
            if self._queue.empty():
                self._busy.clear()

    def _deliver_with_retry(self, alert: PendingAlert):
        for attempt, delay in enumerate((0.0, *RETRY_DELAYS_SECONDS), start=1):
            if delay and self._stop_event.wait(delay):
                return
            try:
                if self._deliver(alert):
                    self._on_sent()
                return
            except Exception as exc:
                print(f"camera={self._camera_id} alert attempt={attempt} failed: {exc}", flush=True)
        print(f"camera={self._camera_id} alert dropped after {len(RETRY_DELAYS_SECONDS) + 1} attempts", flush=True)

    def _deliver(self, alert: PendingAlert) -> bool:
        if alert.reservation_token is None:
            reservation = self._backend.reserve_alert(self._camera_id, alert.label)
            if not reservation.get("reserved"):
                return False
            alert.reservation_token = reservation["reservationToken"]
        if alert.image_url is None:
            alert.image_url = self._storage.upload(self._camera_id, alert.label, alert.image)
        self._backend.create_alert(
            self._camera_id, alert.label, alert.confidence, alert.image_url, alert.reservation_token, alert.detected_at
        )
        return True
