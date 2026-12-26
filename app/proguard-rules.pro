# Правила R8 для release. Файл намеренно содержит только комментарии —
# сюда добавляют keep-правила, когда они понадобятся.
#
# ВАЖНО, про минификацию. Раньше здесь стоял комментарий «no minify in
# release for now», и он был неверным: в app/build.gradle.kts стоит
# isMinifyEnabled = true и isShrinkResources = true. Минификация включена.
#
# Почему JNI при этом не ломается. Мы вызываем native-методы по имени из C:
# extern "C" JNIEXPORT ... Java_com_whispercpp_whisper_NcnnWhisperLib_nativeInit.
# Обфускация переименовала бы класс NcnnWhisperLib, и JNI перестал бы находить
# символ. Спасает правило из подключённого по умолчанию
# proguard-android-optimize.txt:
#
#     -keepclasseswithmembernames,includedescriptorclasses class * {
#         native <methods>;
#     }
#
# Оно сохраняет имя класса и имена его native-методов. Проверено на собранном
# app-release.aab: в classes.dex дескриптор
# Lcom/whispercpp/whisper/NcnnWhisperLib; присутствует, а
# Lcom/whispercpp/whisper/NcnnWhisperContext; обфусцирован — так и должно быть,
# нативной привязки у него нет.
#
# СЛЕДСТВИЕ: этот файл НЕЛЬЗЯ считать «место, где отключают минификацию».
# Если добавить сюда класс с native-методами и он перестанет работать в release,
# сначала проверь, что default-файл действительно подключён в build.gradle.kts
# через getDefaultProguardFile("proguard-android-optimize.txt").

# Keep для sherpa-onnx (com.k2fsa.sherpa.onnx). Здесь отличие от whispercpp выше:
# ломается не имя класса, а ПОЛЯ конфигов. JNI (sherpa-onnx-jni) собирает конфиг
# из Kotlin-объекта через GetFieldID по именам полей
# (modelConfig.transducer.encoder, tokens, numThreads, debug, provider, modelType…).
# Правило для native <methods> поля не защищает, а R8 вырезает поля, которые не
# читает Kotlin-код: у OfflineModelConfig это paraformer, whisper, senseVoice,
# nemo, fireRedAsr, qwen3Asr и прочие подконфиги, нужные только нативу. После
# вырезания GetFieldID вернёт NULL, JNI кинет исключение и приложение упадёт
# (std::terminate → SIGABRT). Касается и TTS (sherpa_Tts.kt, sherpa_WaveReader.kt
# — тот же пакет), и offline-распознавания (sherpa_OfflineRecognizer.kt).
-keep class com.k2fsa.sherpa.onnx.** { *; }

# Keep для onnxruntime-android (com.microsoft.onnxruntime:onnxruntime-android).
# Тот же класс бага, что у sherpa выше, только вырезаются не поля конфигов, а
# сами классы: JNI-обвязка (libonnxruntime4j_jni.so, convertToTensorInfo →
# convertOrtValueToONNXValue) достаёт типы Java-тензоров через FindClass и
# GetMethodID — то есть по именам, которые Java-код не упоминает. R8 их не
# видит ни одним обращением и вычищает.
#
# Проверено на установленном dist-APK 189: `OnnxTensorInfo` и `OnnxJavaType`
# в classes.dex отсутствуют (0 вхождений), `OnnxTensor`/`OrtSession` остались.
# Следствие на телефоне — не тихий фолбэк, а SIGABRT в потоке `tts-synth`
# («JNI DETECTED ERROR IN APPLICATION: java_class == null»): RUAccent-препроцессор
# (ударения, ё) зовёт OrtSession.run, и приложение закрывается при озвучивании
# русского текста. Debug-сборка не воспроизводит: там нет минификации.
-keep class ai.onnxruntime.** { *; }

# Keep для PyTorch Lite + ExecuTorch (org.pytorch:pytorch_android_lite:2.1.0 +
# org.pytorch:executorch-android). Тот же класс бага, что у sherpa/onnxruntime
# выше: JNI-натив (libpytorch_jni_lite.so) регистрирует методы LiteNativePeer
# (initHybridAndroidAsset → HybridData) через fbjni по точным Java-именам,
# которые Kotlin-код не упоминает. R8 их вычищает → при загрузке библиотеки
# NoSuchMethodError «no method initHybridAndroidAsset … HybridData» и краш
# процесса при вызове синтеза (поймано живьём на apk-242, 26.12:
# crash-лог app-install-rpc, LitePyTorchAndroid.<clinit>).
-keep class org.pytorch.** { *; }
-keep class com.facebook.jni.** { *; }
