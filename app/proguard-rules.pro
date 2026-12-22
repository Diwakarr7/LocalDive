# Required by LiteRT-LM transitive Room/WorkManager classes on R8 release builds
-keep class * extends androidx.room.RoomDatabase { void <init>(); }

# Preserve Rust JNI entry points
-keep class com.localdive.app.core.NativeCore { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# LiteRT-LM Kotlin API reflective metadata
-keep class com.google.ai.edge.litertlm.** { *; }
