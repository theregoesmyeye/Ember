# LiteRT-LM JNI: R8 must not rename what native code looks up by name.
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.lilithivey.ember.ReminderReceiver { *; }
-keep class com.lilithivey.ember.BootReceiver { *; }
-dontwarn com.google.ai.edge.litertlm.**
# sherpa-onnx JNI (Whisper): same rule, different native lib.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class com.lilithivey.ember.EmberNotificationListener { *; }
-dontwarn com.k2fsa.sherpa.onnx.**
-keep class com.lilithivey.ember.DownloadService { *; }
