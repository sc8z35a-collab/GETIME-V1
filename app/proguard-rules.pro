# Keep code readable without obfuscation (shrink & optimize only for ultra-light APK)
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# OS-64: Explicitly preserve persisted enum names/values used by SettingsStore, StateCheckpointStore & HistoryDatabase
-keep enum com.getime.v1.model.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum com.getime.v1.model.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
