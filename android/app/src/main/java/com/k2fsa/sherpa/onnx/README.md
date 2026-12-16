# sherpa-onnx (vendored)

Kotlin API sources in this package and the native libraries in
`src/main/jniLibs/*/lib{sherpa-onnx-jni,onnxruntime}.so` are from
[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) v1.12.14
(Apache License 2.0), trimmed to the offline recogniser API.
Recognition models (SenseVoice / Whisper) are downloaded on first use
and are not bundled in the APK.
