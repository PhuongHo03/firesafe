# Fire and smoke weights

`fire-smoke-dfire.pt` is the model the AI worker and `video-detect/` load by default. It is a YOLO26-S detector with two labels, `fire` and `smoke`, fine-tuned on the D-Fire images.

## Results

Both models were scored on the same 4,306 D-Fire test images at 640 px, on a Tesla T4, on 24 December 2026. The test images were not used for training or for picking the best epoch, and no file appears in more than one split.

| Measure | Previous model | This model |
|---|---|---|
| mAP50 | 15.3% | 78.0% |
| mAP50-95 | 5.8% | 45.1% |
| Precision | 28.3% | 79.0% |
| Recall | 21.9% | 72.8% |
| Images with fire or smoke that were missed, threshold 0.25 | 42.5% (95% CI 40.5 to 44.7) | 2.8% (2.1 to 3.5) |
| Clean images that raised a detection, threshold 0.25 | 15.1% (13.6 to 16.7) | 1.8% (1.2 to 2.4) |
| Time per image, median | 17.3 ms | 17.1 ms |

The per-image rows count 2,301 images with fire or smoke and 2,005 clean images.

Training and test images come from the same dataset, and the previous model was trained on a different one, so part of the gap is the change of dataset. Expect lower numbers on your own cameras, and check with your own footage before relying on the alerts. This is not a certified fire alarm.

## Images from outside D-Fire

On 25 December 2026 both models also scored images from two other datasets, at threshold 0.25. The rows show the share of images with at least one detection, with 95% confidence intervals.

| Images | Previous model | This model |
|---|---|---|
| Everyday photos, [COCO](https://cocodataset.org) val2017, 5,000 images (lower is better) | 8.8% (8.1 to 9.7) | 8.3% (7.6 to 9.1) |
| Scenes without fire, [FIRE Dataset](https://www.kaggle.com/datasets/phylake1337/fire-dataset), 244 images (lower is better) | 8.6% (5.7 to 12.8) | 8.6% (5.7 to 12.8) |
| Fire photos, FIRE Dataset, 740 images (higher is better) | 98.9% (97.9 to 99.5) | 99.3% (98.4 to 99.7) |

So the gain on D-Fire does not carry over to everyday photos: there, both models raise about the same number of false detections, and most of the ones from this model are `smoke`. A single image is not an alert, because the worker waits for detections that last 3 seconds. Raising `AI_WORKER_CONF` to 0.5 brings the COCO rate down to 3.9% and still finds 94.3% of the fire photos.

15 fire photos that looked almost the same as D-Fire training images were left out. Whether the previous model saw any of these images in training was not checked. A few COCO photos may really show fire or smoke.

## How it was trained

- **Starting point:** [SalahALHaismawi/yolov26-fire-detection](https://huggingface.co/SalahALHaismawi/yolov26-fire-detection), the model this project used before.
- **Images:** the 14,122 training images of the [Kaggle copy of D-Fire](https://www.kaggle.com/datasets/sayedgamal99/smoke-fire-detection-yolo), with labels mapped to 0 = `fire`, 1 = `smoke`. The best epoch was picked on 3,099 validation images.
- **Run:** 46 epochs in 3 hours on one Tesla T4, Ultralytics 8.4.254, PyTorch 2.11.0.

```python
from ultralytics import YOLO

YOLO("best.pt").train(data="data.yaml", imgsz=640, batch=16, seed=0, close_mosaic=3, time=3.0)
```

## License and credits

The weights file is shared under AGPL-3.0 (see `LICENSE` in this folder), because [Ultralytics licenses models trained with its code that way](https://www.ultralytics.com/license). The MIT license at the root of the repository does not cover this file.

- **D-Fire:** [gaiasd/DFireDataset](https://github.com/gaiasd/DFireDataset). de Venâncio, Lisboa and Barbosa, "An automatic fire detection system based on deep convolutional neural networks for low-power, resource-constrained devices", Neural Computing and Applications, 2022. Some of its images come from HPWREN, the Center for Wildfire Research at FESB (University of Split) and FireNet, and keep their original terms. No images are included here.
- **Starting model:** Salah AL-Haismawi, "YOLOv26 Fire Detection", Hugging Face, 2026, published under MIT and trained on a [Roboflow Universe dataset](https://universe.roboflow.com/personal-bodxv/fire-detection-sejra-fognw/dataset/1) licensed CC BY 4.0.
