# Called from Rust through JNI, which R8 cannot see.
-keep, includedescriptorclasses class org.rustls.platformverifier.** { *; }

# JNI symbol names are derived from these class and method names.
-keep class com.prism.engine.NativeEngine { *; }
