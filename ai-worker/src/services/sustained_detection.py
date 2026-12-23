import math
from collections import deque


class SustainedDetection:
    """
    Decides when repeated detections are a real fire.

    It asks for as many positive frames as a detection held for `seconds` would give, but lets them be
    spread over twice that time. Flames flicker and models miss frames, and asking for an unbroken run
    means one missed frame restarts the wait.
    """

    def __init__(self, seconds: float, interval_seconds: float):
        self._seconds = max(0.0, seconds)
        self._window_seconds = self._seconds * 2
        self._needed = math.floor(self._seconds / interval_seconds) + 1 if interval_seconds > 0 else 1
        self._positives: deque[float] = deque()

    def observe(self, now: float, positive: bool) -> bool:
        while self._positives and now - self._positives[0] > self._window_seconds:
            self._positives.popleft()
        if not positive:
            return False
        self._positives.append(now)
        # Inference can run a little faster than its interval, so the time spanned is checked as well.
        return len(self._positives) >= self._needed and now - self._positives[0] >= self._seconds * 0.95
