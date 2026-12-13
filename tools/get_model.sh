#!/usr/bin/env bash
# Pobiera modele detekcji do assets:
#  - detect.tflite – SSD MobileNet v1 COCO (kwantyzowany, ~4 MB) – „Szybki”
#  - efficientdet_lite0_int8/fp16.tflite – EfficientDet-Lite0 (MediaPipe) – „Dokładny” (CPU / GPU)
set -euo pipefail
cd "$(dirname "$0")/.."
A=app/src/main/assets
mkdir -p "$A"
TMP=$(mktemp -d)
curl -fsSL "https://storage.googleapis.com/download.tensorflow.org/models/tflite/coco_ssd_mobilenet_v1_1.0_quant_2018_06_29.zip" -o "$TMP/m.zip"
unzip -o -q "$TMP/m.zip" -d "$TMP"
cp "$TMP/detect.tflite" "$A/detect.tflite"
cp "$TMP/labelmap.txt" "$A/labelmap.txt"
MP=https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0
curl -fsSL "$MP/int8/latest/efficientdet_lite0.tflite" -o "$A/efficientdet_lite0_int8.tflite" || echo "UWAGA: brak EfficientDet int8"
curl -fsSL "$MP/float16/latest/efficientdet_lite0.tflite" -o "$A/efficientdet_lite0_fp16.tflite" || echo "UWAGA: brak EfficientDet fp16"
rm -rf "$TMP"
ls -la "$A"
