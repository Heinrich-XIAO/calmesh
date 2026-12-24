pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "calmesh"
include(":app")
include(":testaccount")  // Emulator-only helper for tools/emulator-test.py
