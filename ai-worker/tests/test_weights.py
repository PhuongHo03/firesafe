from pathlib import Path

import numpy as np

from src.configs.config import resolve_model_path
from src.main import parse_alert_labels
from src.services.detector import YoloDetector


def test_shipped_weights_load_and_use_the_alert_labels():
    path = resolve_model_path(None)
    detector = YoloDetector(path)

    assert set(detector.model.names.values()) == parse_alert_labels("fire,smoke")
    result = detector.predict_frame(np.zeros((480, 640, 3), np.uint8), conf=0.25)[0]
    assert len(result.boxes) == 0


def test_docker_and_env_point_to_the_shipped_weights():
    root = Path(__file__).resolve().parents[2]
    expected = f"/app/weights/{resolve_model_path(None).name}"

    for name in (".env.example", "docker-compose.yml", "ai-worker/Dockerfile"):
        assert expected in (root / name).read_text(encoding="utf-8"), name
