# Keep code readable without obfuscation (shrink & optimize only for ultra-light APK)
-dontobfuscate
-keepattributes SourceFile,LineNumberTable
-keep class com.getime.v1.system.** { *; }
-keep class com.getime.v1.ui.MainActivity { *; }
-keep class com.getime.v1.GetimeApp { *; }
