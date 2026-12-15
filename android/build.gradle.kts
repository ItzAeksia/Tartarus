plugins {
    // AGP 9 compiles Kotlin itself (built-in Kotlin), so there's no
    // separate org.jetbrains.kotlin.android plugin.
    id("com.android.application") version "9.2.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.10" apply false
}
