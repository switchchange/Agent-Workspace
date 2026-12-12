# Agent Workspace — ProGuard / R8 Hardening Rules (Phase 5)
# Preserves Room entities, domain/network DTOs, and Hilt EntryPoints while
# stripping verbose/debug Log calls in release builds when minify is enabled.
-keep class com.bubu.agentworkspace.domain.model.** { *; }
-keep class com.bubu.agentworkspace.data.local.entity.** { *; }
-keep class com.bubu.agentworkspace.data.remote.** { *; }
-keep @dagger.hilt.EntryPoint interface * { *; }
-dontwarn androidx.work.**

# Strip verbose and debug logs in minified release builds so no sensitive context leaks.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
