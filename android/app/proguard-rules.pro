# Telemetry OEM/AOSP protected build rules
#
# Goal: allow R8 to shrink and obfuscate application code as much as possible.
# AndroidX, CameraX, Room, WorkManager and ML Kit ship consumer ProGuard/R8 rules;
# do not broadly -keep the whole application package, because that would defeat
# the purpose of this protected OEM test build.

# Preserve metadata commonly needed by Kotlin/serialization/reflection-based libraries.
-keepattributes *Annotation*
-keepattributes Signature
-keepattributes InnerClasses,EnclosingMethod

# Keep native method declarations. ML Kit face detection includes JNI/native code.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Keep enum valueOf()/values() members when optimizers inspect them reflectively.
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Keep Parcelable creators when present.
-keepclassmembers class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator CREATOR;
}

# Keep Kotlin serialization-generated serializer entry points if referenced reflectively.
-keepclassmembers class **$$serializer {
    public static ** INSTANCE;
}

# Preserve source file/line info only in the mapping file, not readable original source names
# inside stack traces shipped to the OEM.
-renamesourcefileattribute SourceFile

# --- ML Kit / Google component discovery ---
-keep class com.google.mlkit.** { *; }
-keep interface com.google.mlkit.** { *; }

-keep class com.google.firebase.components.** { *; }
-keep interface com.google.firebase.components.** { *; }

-keep class com.google.android.gms.common.internal.** { *; }

# Keep component registrars instantiated through reflection
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}

-keep class com.google.mlkit.vision.face.internal.FaceRegistrar {
    public <init>();
}
