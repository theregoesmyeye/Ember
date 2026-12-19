# LiteRT-LM JNI: R8 must not rename what native code looks up by name.
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.lilithivey.ember.ReminderReceiver { *; }
-keep class com.lilithivey.ember.BootReceiver { *; }
-dontwarn com.google.ai.edge.litertlm.**
