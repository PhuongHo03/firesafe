from datetime import datetime
from zoneinfo import ZoneInfo

import requests

LOCAL_TIMEZONE = ZoneInfo("Asia/Ho_Chi_Minh")


class BackendClient:
    def __init__(self, base_url: str, username: str, password: str):
        self.base_url = base_url.rstrip("/")
        self.email = username
        self.password = password
        self.token: str | None = None

    def login(self) -> str:
        response = requests.post(
            f"{self.base_url}/api/v1/auth/login",
            json={"email": self.email, "password": self.password},
            timeout=10,
        )
        response.raise_for_status()
        self.token = response.json()["token"]
        return self.token

    def reserve_alert(self, camera_id: int, label: str) -> dict:
        return self._post("/api/v1/alerts/reservations", {"cameraId": camera_id, "label": label})

    def create_alert(
        self,
        camera_id: int,
        label: str,
        confidence: float,
        image_url: str,
        reservation_token: str,
        detected_at: datetime | None = None,
    ) -> dict:
        detected_at = (detected_at or datetime.now(LOCAL_TIMEZONE)).astimezone(LOCAL_TIMEZONE)
        payload = {
            "cameraId": camera_id,
            "confidence": confidence,
            "label": label,
            "imageUrl": image_url,
            "reservationToken": reservation_token,
            "detectedAt": detected_at.replace(tzinfo=None).isoformat(timespec="seconds"),
        }
        return self._post("/api/v1/alerts", payload)

    def _post(self, path: str, payload: dict) -> dict:
        if self.token is None:
            self.login()
        response = self._send(path, payload)
        if response.status_code in (401, 403):
            # The token expires after a day while a camera runs for months: log in again and repeat once.
            self.login()
            response = self._send(path, payload)
        response.raise_for_status()
        return response.json()

    def _send(self, path: str, payload: dict) -> requests.Response:
        return requests.post(
            f"{self.base_url}{path}",
            json=payload,
            headers={"Authorization": f"Bearer {self.token}"},
            timeout=10,
        )
