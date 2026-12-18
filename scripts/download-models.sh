#!/bin/sh
# 下載 SenseVoice 內建模型與 sherpa-onnx AAR(檔案過大,未納入 git)
set -e
D=app/src/main/assets/sherpa-onnx/sense-voice
mkdir -p "$D" app/libs
B=https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main
curl -L -o "$D/model.int8.onnx" "$B/model.int8.onnx"
curl -L -o app/libs/sherpa-onnx-2.0.4.aar https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar
