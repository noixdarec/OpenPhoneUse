#!/bin/sh
# 下載 SenseVoice 內建模型、sherpa-onnx AAR 與 whisper.cpp 原生原始碼（檔案較大，未納入 git）
set -e
D=app/src/main/assets/sherpa-onnx/sense-voice
mkdir -p "$D" app/libs third_party
B=https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main
if [ ! -f "$D/model.int8.onnx" ]; then
  curl -L -o "$D/model.int8.onnx" "$B/model.int8.onnx"
fi
if [ ! -f app/libs/sherpa-onnx-2.0.4.aar ]; then
  curl -L -o app/libs/sherpa-onnx-2.0.4.aar https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar
fi
if [ ! -d third_party/whisper.cpp ]; then
  git clone --depth=1 https://github.com/ggml-org/whisper.cpp.git third_party/whisper.cpp
fi
