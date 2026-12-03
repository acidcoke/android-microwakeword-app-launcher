# Native methods are registered by name from JNI_OnLoad.
-keep class io.github.acidcoke.wwlauncher.wakeword.engine.NativeEngine { *; }

# Vosk uses JNA, which looks up classes and methods by reflection.
-keep class com.sun.jna.** { *; }
-keep class org.vosk.** { *; }
-dontwarn java.awt.**

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class **$$serializer { *; }
-keepclasseswithmembers class io.github.acidcoke.wwlauncher.** { kotlinx.serialization.KSerializer serializer(...); }
