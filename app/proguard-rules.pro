# JNI entry points are looked up by name from the Rust library.
-keep class com.suhareb.rustyexplorer.core.filesystem.RustEngine { *; }

# Shizuku runs this class by name in another process.
-keep class com.suhareb.rustyexplorer.shizuku.** { *; }
