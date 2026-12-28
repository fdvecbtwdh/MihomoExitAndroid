# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

-dontobfuscate

-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    public static void checkNotNull(...);
    public static void checkExpressionValueIsNotNull(...);
    public static void checkNotNullExpressionValue(...);
    public static void checkReturnedValueIsNotNull(...);
    public static void checkFieldIsNotNull(...);
    public static void checkParameterIsNotNull(...);
    public static void checkNotNullParameter(...);
}

# Kotlin Coroutine
# Allow R8 to optimize away the FastServiceLoader.
# Together with ServiceLoader optimization in R8
# this results in direct instantiation when loading Dispatchers.Main
-assumenosideeffects class kotlinx.coroutines.internal.MainDispatcherLoader {
    boolean FAST_SERVICE_LOADER_ENABLED return false;
}

-assumenosideeffects class kotlinx.coroutines.internal.FastServiceLoaderKt {
    boolean ANDROID_DETECTED return true;
}

-keep class kotlinx.coroutines.android.AndroidDispatcherFactory {*;}

# Disable support for "Missing Main Dispatcher", since we always have Android main dispatcher
-assumenosideeffects class kotlinx.coroutines.internal.MainDispatchersKt {
    boolean SUPPORT_MISSING return false;
}

# Statically turn off all debugging facilities and assertions
-assumenosideeffects class kotlinx.coroutines.DebugKt {
    boolean getASSERTIONS_ENABLED() return false;
    boolean getDEBUG() return false;
    boolean getRECOVER_STACK_TRACES() return false;
}

# ---------------------------------------------------------------------------
# MihomoExit: kotlinx.serialization (latest-android.json / exit-ip models)
#
# R8 minus resource shrinking strips the `Signature` attribute and the generated
# serializers / companion `serializer()` methods of @Serializable classes unless
# they are kept. Reified `Json.decodeFromString<T>(...)` resolves the serializer
# from `typeOf<T>()` (generic Signature), so without these rules the lookup fails
# with "Serializer for class <some unrelated class> is not found" (seen in the
# release build: exit-ip configMeta decode failed with AppCompatHintHelper).
# ---------------------------------------------------------------------------
-keepattributes Signature, *Annotation*, InnerClasses, EnclosingMethod
-dontnote kotlinx.serialization.**

# Keep our @Serializable data classes (fields/constructors are used reflectively by
# the generated serializers) and the generated `$$serializer` / Companion objects.
-keep @kotlinx.serialization.Serializable class com.github.kr328.clash.** { *; }
-keep,includedescriptorclasses class com.github.kr328.clash.**$$serializer { *; }
-keepclassmembers class com.github.kr328.clash.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class com.github.kr328.clash.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Official kotlinx.serialization R8 rules (serializable objects / companion companions).
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class ** {
    public static ** INSTANCE;
}
-keepclassmembers class <1> {
    public static <1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}

# ---------------------------------------------------------------------------
# MihomoExit: JNI bridge (core/src/main/cpp/main.c looks classes and methods up by name:
# TunInterface.markSocket / querySocketUid, FetchCallback.report / complete,
# LogcatInterface.received, ClashException.<init>, Content.open, plus the native methods
# on Bridge). -dontobfuscate keeps the names, these rules keep the members from being
# inlined/removed or the classes from being merged away.
# ---------------------------------------------------------------------------
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class com.github.kr328.clash.core.bridge.** { *; }

# Readable stack traces for the release variant (R8 keeps real names via -dontobfuscate).
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile