pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
rootProject.name = "nozzle-it-all-android"
include(":environment-api", ":environment-core")
include(":app", ":domain", ":transport", ":printer-api", ":project-format", ":adapter-elegoo", ":test-grid")
