# Entry points named in the manifest.
-keep class com.prism.engine.MainActivity { <init>(); }
-keep class com.prism.engine.DownloadService { <init>(); }
-keep class com.prism.engine.FilesProvider { <init>(); }
# The UI's other classes are reached from these by ordinary calls, so R8 follows them.

# JNI symbol names are derived from these class and method names.
-keep class com.prism.engine.NativeEngine { *; }

# Called from Rust through JNI, which R8 cannot see.
-keep, includedescriptorclasses class org.rustls.platformverifier.** { *; }
