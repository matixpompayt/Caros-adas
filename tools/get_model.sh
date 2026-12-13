#!/usr/bin/env bash
# Pobiera modele detekcji do assets:
#  - detect.tflite – SSD MobileNet v1 COCO (kwantyzowany, ~4 MB) – „Szybki”
#  - efficientdet_lite0.tflite – EfficientDet-Lite0 (TF Lite, z post-processingiem) – „Dokładny”
set -euo pipefail
cd "$(dirname "$0")/.."
A=app/src/main/assets
mkdir -p "$A"
TMP=$(mktemp -d)
curl -fsSL "https://storage.googleapis.com/download.tensorflow.org/models/tflite/coco_ssd_mobilenet_v1_1.0_quant_2018_06_29.zip" -o "$TMP/m.zip"
unzip -o -q "$TMP/m.zip" -d "$TMP"
cp "$TMP/detect.tflite" "$A/detect.tflite"
cp "$TMP/labelmap.txt" "$A/labelmap.txt"
# EfficientDet-Lite0 z post-processingiem (wyjścia jak SSD: ramki, klasy, wyniki, liczba)
ED=https://storage.googleapis.com/download.tensorflow.org/models/tflite/task_library/object_detection/android/lite-model_efficientdet_lite0_detection_metadata_1.tflite
ED_OUT="$A/efficientdet_lite0.tflite"
if ! curl -fsSL "$ED" -o "$ED_OUT"; then
  rm -f "$ED_OUT"
  if curl -fsSL "https://www.kaggle.com/api/v1/models/tensorflow/efficientdet/tfLite/lite0-detection-metadata/1/download" -o "$TMP/ed.tgz" \
     && tar -xzf "$TMP/ed.tgz" -C "$TMP"; then
    F=$(find "$TMP" -name '*.tflite' ! -name detect.tflite | head -1)
    [ -n "$F" ] && cp "$F" "$ED_OUT"
  fi
fi
[ -s "$ED_OUT" ] || { rm -f "$ED_OUT"; echo "UWAGA: brak EfficientDet-Lite0 – zostaje tylko SSD"; }
rm -rf "$TMP"
ls -la "$A"
