# Preserve @Structure.FieldOrder and related JNA runtime annotations independently of app rules.
-keepattributes RuntimeVisibleAnnotations

# Keep JNA runtime classes, Structure subclasses, Callbacks, and native bindings accessed via JNI/reflection.
-dontwarn java.awt.**
-dontwarn org.w3c.dom.**
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.Structure {
    public <fields>;
    public <init>(...);
}
-keepclassmembers class * implements com.sun.jna.Callback {
    public *;
}
-keepclassmembers interface * extends com.sun.jna.Library {
    public *;
}

# Keep UniFFI generated JNA direct-mapped classes, native methods, Structures, and error types.
-keep class uniffi.roche_core.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class uniffi.roche_core.** {
    native <methods>;
}
-keep class uniffi.roche_core_ffi.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class uniffi.roche_core_ffi.** {
    native <methods>;
}
