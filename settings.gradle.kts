pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
rootProject.name = "nozzle-it-all-android"
include(":environment-api", ":environment-core")
include(":app", ":domain", ":transport", ":printer-api", ":project-format", ":adapter-elegoo", ":test-grid")
// The phone companion (report/COMPANION_PLAN.md): a new app beside the old one. It uses the printer clients, not the old app's screens or slicer.
include(":companion")
