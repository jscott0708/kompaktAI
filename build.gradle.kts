// Versions verified against Google's docs (Nov 2026): AGP 8.13.2 needs Gradle 8.13+ and JDK 17+, supports API 36, and is
// documented alongside Kotlin 2.2.21. (AGP 9.x is newer but changes the build DSL; not used here on purpose.)
plugins {
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
}
