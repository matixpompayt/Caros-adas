#!/usr/bin/env bash
# Pobiera model detekcji (SSD MobileNet v1 COCO, kwantyzowany, ~4 MB) do assets.
set -euo pipefail
cd "$(dirname "$0")/.."
URL="https://storage.googleapis.com/download.tensorflow.org/models/tflite/coco_ssd_mobilenet_v1_1.0_quant_2018_06_29.zip"
TMP=$(mktemp -d)
curl -fsSL "$URL" -o "$TMP/m.zip"
unzip -o -q "$TMP/m.zip" -d "$TMP"
cp "$TMP/detect.tflite" app/src/main/assets/detect.tflite
cp "$TMP/labelmap.txt" app/src/main/assets/labelmap.txt
rm -rf "$TMP"
ls -la app/src/main/assets
