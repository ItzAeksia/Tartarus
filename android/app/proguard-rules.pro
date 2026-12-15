# JNI entry points are looked up by name from native code.
-keep class io.github.itzaeksia.tartarus.core.Native { *; }
# GeckoView ships its own consumer rules; keep its delegates intact.
-keep class org.mozilla.geckoview.** { *; }
-dontwarn org.mozilla.**
