pluginManagement {
    buildscript {
        repositories {
            google()
            mavenCentral()
            maven {
                url = uri("https://storage.googleapis.com/r8-releases/raw")
            }
        }
        dependencies {
            // R8 9.2.30 contains Google's fix for VerifyError caused by
            // outlining instructions across an exception-handler region.
            classpath("com.android.tools:r8:9.2.30")
        }
    }
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
rootProject.name = "HabibStorage"
include(":app")
