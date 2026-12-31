pluginManagement {
  repositories {
    google()
    mavenCentral()
    gradlePluginPortal()
  }
}

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google()
    mavenCentral()
  }
}

rootProject.name = "nuxie-android-sdk"

include(":nuxie-android")
include(":nuxie-compose")
include(":example-app")
include(":example-revenuecat")
include(":example-superwall")
include(":example-adapty")
include(":nuxie-lint")

// Task-only lifecycle project for the operator-facing runtime:fetch and
// runtime:boundary paths. It applies no plugin and produces no artifact; the
// SDK remains a single published runtime artifact (lint is embedded in its AAR).
include(":runtime")
