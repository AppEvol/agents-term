# Project-specific R8 / ProGuard rules for AgentsTerm.
#
# Applied to the `release` build type and inherited by `benchmark` via
# `initWith(buildTypes.getByName("release"))` in app/build.gradle.kts.

# Preserve source file names and line numbers for readable crash traces and
# `agents_term_app_cli crash` / `logcat` diagnostics.
-keepattributes SourceFile,LineNumberTable

# ==============================================================================
# libghostty-vt JNI bindings
# ==============================================================================
# `android/feature/terminal/src/main/jni/ghostty_vt_jni.c` exports static JNI symbol names
# `Java_com_appevol_agentsterm_terminal_GhosttyVtNative_*` and
# `Java_com_appevol_agentsterm_terminal_GhosttyVtSelectionNative_*`.
# Keep both class names and all native method signatures intact.
-keep,includedescriptorclasses class com.appevol.agentsterm.terminal.GhosttyVtNative {
    native <methods>;
}
-keep,includedescriptorclasses class com.appevol.agentsterm.terminal.GhosttyVtSelectionNative {
    native <methods>;
}

# ==============================================================================
# Moshi (KSP codegen + moshi-adapters)
# ==============================================================================
# KSP (`moshi-kotlin-codegen`) emits per-model keep rules into
# `META-INF/proguard/moshi-*.pro` (merged by AGP via
# `merge*GeneratedProguardFiles`) covering `@JsonClass` model names, generated
# `*JsonAdapter(Moshi)` constructors, and synthetic default-argument
# constructors (`kotlin.jvm.internal.DefaultConstructorMarker`), including every
# sealed wire envelope subtype (`WsServerEvent.*`, `WsClientMessage.*`,
# `PtyServerControl.*`, `PtyClientCommand.*`).
# `moshi.pro` is merged automatically from the `moshi` JAR and keeps `@JsonClass`
# enum fields (with their `@Json(name = ...)` runtime annotations) and `values()`.
# `moshi-adapters` (`PolymorphicJsonAdapterFactory`) uses explicit `Class<T>`
# references without reflection and delegates to the KSP-generated adapters.

# ==============================================================================
# JSch (com.github.mwiede:jsch) — SSH VM bootstrap client
# ==============================================================================
# mwiede/jsch ships no consumer ProGuard rules and instantiates all SSH key
# exchange, cipher, MAC, signature, hash, PBKDF, userauth, channel, and
# compression implementations via `Class.forName(...)` from `JSch.config`.
# Keep the core, JCE, jbcrypt, jzlib, and juz packages; unused optional
# BouncyCastle (`bc`) and Kerberos (`jgss`) packages can be stripped.
-keep class com.jcraft.jsch.* { *; }
-keep class com.jcraft.jsch.jce.* { *; }
-keep class com.jcraft.jsch.jbcrypt.* { *; }
-keep class com.jcraft.jsch.jzlib.* { *; }
-keep class com.jcraft.jsch.juz.* { *; }
# Optional desktop SSH-agent and logging integrations referenced by JSch classes
# above (PageantConnector, JUnixSocketFactory, Log4j2Logger, Slf4jLogger).
-dontwarn com.sun.jna.**
-dontwarn org.newsclub.net.unix.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.slf4j.**

# ==============================================================================
# OkHttp — optional JVM TLS providers not bundled on Android
# ==============================================================================
# `okhttp3.pro` is merged from the JAR (keeping PublicSuffixDatabase), but
# OkHttp 4.10.0's BouncyCastlePlatform / ConscryptPlatform / OpenJSSEPlatform
# reference optional JVM TLS libraries absent from Android's runtime classpath.
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
