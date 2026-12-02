# Source code and third-party notices for Axiko

The APK bundles the components below. Each directory contains the upstream terms and notices for that component.

## Corresponding sources

[Download axiko-dependency-sources.zip with the v0.3.3 release](https://github.com/Billerens/axiko/releases/download/v0.3.3/axiko-dependency-sources.zip). The archive contains the upstream Java sources of Rhino 1.9.2, Jakarta Mail for Android 1.6.7 and Jakarta Activation for Android 1.6.7, plus the Public Suffix List source used by OkHttp 4.12.0. It includes the original download addresses. The components are distributed without Axiko-specific source modifications.

| Component and version | Supplier's source or release |
| --- | --- |
| Mozilla Rhino 1.9.2 | [Tagged source](https://github.com/mozilla/rhino/tree/Rhino1_9_2_Release) |
| Jakarta Mail and Jakarta Activation for Android 1.6.7 | [Build source](https://github.com/eclipse-ee4j/mail/tree/1.6.7), [Mail source JAR](https://repo.maven.apache.org/maven2/com/sun/mail/android-mail/1.6.7/android-mail-1.6.7-sources.jar), [Activation source JAR](https://repo.maven.apache.org/maven2/com/sun/mail/android-activation/1.6.7/android-activation-1.6.7-sources.jar) |
| OkHttp 4.12.0 | [Tagged source, including Public Suffix List input and generator](https://github.com/square/okhttp/tree/parent-4.12.0/okhttp/src/test) |
| Dexmaker 2.28.6 | [Tagged source](https://github.com/linkedin/dexmaker/tree/2.28.6) |
| AndroidX WebKit 1.14.0 | [Source JAR](https://dl.google.com/dl/android/maven2/androidx/webkit/webkit/1.14.0/webkit-1.14.0-sources.jar) |
| Apache Commons Compress 1.21 | [Source JAR](https://repo.maven.apache.org/maven2/org/apache/commons/commons-compress/1.21/commons-compress-1.21-sources.jar) |
| jsoup 1.17.2 | [Source JAR](https://repo.maven.apache.org/maven2/org/jsoup/jsoup/1.17.2/jsoup-1.17.2-sources.jar) |
| AndroidSVG 1.4 | [Tagged source](https://github.com/BigBadaboom/androidsvg/tree/Release_1.4) |
| Shizuku API and Provider 13.1.5 | [API source JAR](https://repo.maven.apache.org/maven2/dev/rikka/shizuku/api/13.1.5/api-13.1.5-sources.jar), [Provider source JAR](https://repo.maven.apache.org/maven2/dev/rikka/shizuku/provider/13.1.5/provider-13.1.5-sources.jar) |
| sherpa-onnx 2.0.1 | [Tagged source and build scripts](https://github.com/k2-fsa/sherpa-onnx/tree/v2.0.1) |
| ONNX Runtime 1.28.2 | [Microsoft source](https://github.com/microsoft/onnxruntime/tree/v1.28.2), [Android build selected by sherpa-onnx](https://github.com/csukuangfj/onnxruntime-libs/releases/tag/v1.28.2) |
| Google AI Edge LiteRT-LM 0.19.1 | [Tagged source](https://github.com/google-ai-edge/LiteRT-LM/tree/v0.19.1). The LICENSE and full THIRD_PARTY_NOTICE.txt come from the distributed Android AAR. |
| Google ML Kit Translate 17.0.3 | [Android SDK and attribution terms](https://developers.google.com/ml-kit/language/translation/translation-terms) |
| DuckDuckGo Translate Kit 0.5.0 | [Tagged source](https://github.com/duckduckgo/translate-kit/tree/v0.5.0), [license](Translate-Kit.txt), [notice](Translate-Kit-Notice.txt), [third-party notices](Translate-Kit-ThirdParty.md) |
| Java llama.cpp 6.0.0 | [Source and Android build](https://github.com/bernardladenthin/java-llama.cpp), [license](Java-llama-cpp.txt) |
| ONNX Runtime Android 1.23.2 | [Maven Android package](https://central.sonatype.com/artifact/com.microsoft.onnxruntime/onnxruntime-android/1.23.2), [Microsoft source](https://github.com/microsoft/onnxruntime), [license](onnxruntime-1.23.2/LICENSE), [third-party notices](onnxruntime-1.23.2/ThirdPartyNotices.txt). The Axiko build gives its native library a separate SONAME so it can coexist with the version used by sherpa-onnx. |
| OPUS-MT | [On-device model sources and attribution](specialized-opus.md) |
| xterm.js 6.0.0 and its fit addon 0.11.0 | [Tagged source](https://github.com/xtermjs/xterm.js/tree/6.0.0). The browser files and their MIT license are in the workspace's `ui/terminal/vendor/`. |
| noVNC 1.7.0 with pako | [Tagged source](https://github.com/novnc/noVNC/tree/v1.7.0). The unminified source files, its MPL-2.0 license and the authors list are in the workspace's `ui/desktop/novnc/`; pako's MIT license is in `ui/desktop/novnc/vendor/pako/`. |
| E5, MiniLM, and BGE | [On-device semantic model sources and attribution](specialized-embeddings.md) |
