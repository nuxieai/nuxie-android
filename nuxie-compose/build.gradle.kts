import groovy.json.JsonSlurper
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven
import org.gradle.plugins.signing.Sign

plugins {
  alias(libs.plugins.android.library)
  alias(libs.plugins.kotlin.android)
  alias(libs.plugins.kotlin.compose)
  `maven-publish`
  signing
}

@Suppress("UNCHECKED_CAST")
val nuxiePublication = JsonSlurper().parse(rootProject.file("scripts/bazel/publication.json")) as Map<String, Any>
fun publicationFields(name: String): Map<String, String> {
  @Suppress("UNCHECKED_CAST")
  return nuxiePublication[name] as Map<String, String>
}

android {
  namespace = "ai.nuxie.nux.compose"
  publishing {
    singleVariant("release") {
      withSourcesJar()
      withJavadocJar()
    }
  }
  compileSdk = 36
  buildToolsVersion = rootProject.extra["nuxieBuildToolsVersion"] as String

  defaultConfig {
    minSdk = 23
    consumerProguardFiles("consumer-rules.pro")
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  kotlinOptions {
    jvmTarget = "17"
    freeCompilerArgs += "-Xjvm-default=all"
  }

  buildFeatures {
    compose = true
  }

  testOptions {
    targetSdk = 36
    unitTests.isReturnDefaultValues = true
    unitTests.isIncludeAndroidResources = true
    unitTests.all { it.maxHeapSize = "1g" }
  }
}

publishing {
  publications {
    register<MavenPublication>("release") {
      artifactId = "nuxie-compose"
      afterEvaluate { from(components["release"]) }
      pom {
        name.set("Nuxie Android Compose SDK")
        description.set("Optional Jetpack Compose integration providing NuxView over NuxSurfaceView for standalone Nux Experiences.")
        url.set(nuxiePublication["url"] as String)
        licenses {
          license {
            name.set(publicationFields("license")["name"])
            url.set(publicationFields("license")["url"])
          }
        }
        developers {
          developer {
            id.set(publicationFields("developer")["id"])
            name.set(publicationFields("developer")["name"])
            url.set(publicationFields("developer")["url"])
          }
        }
        scm {
          connection.set(publicationFields("scm")["connection"])
          developerConnection.set(publicationFields("scm")["developerConnection"])
          url.set(publicationFields("scm")["url"])
        }
      }
    }
  }
  repositories {
    maven {
      name = "staging"
      url = uri(rootProject.layout.buildDirectory.dir("maven-repository"))
    }
  }
}

val releaseSigningKey = providers.environmentVariable("NUXIE_SIGNING_KEY")
fun requirePublishedRuntime() {
  check(providers.environmentVariable("NUX_RUNTIME_USE_LOCAL").orNull == "0") {
    "Release publishing requires NUX_RUNTIME_USE_LOCAL=0 for the pinned runtime."
  }
  val machineLocal = providers.environmentVariable("NUX_MACHINE_USE_LOCAL").orNull.orEmpty()
  check(machineLocal == "" || machineLocal == "0") {
    "Release publishing cannot use NUX_MACHINE_USE_LOCAL=$machineLocal; unset NUX_MACHINE_USE_LOCAL or set NUX_MACHINE_USE_LOCAL=0."
  }
}
tasks.withType<AbstractPublishToMaven>().configureEach {
  doFirst { requirePublishedRuntime() }
}
tasks.withType<Sign>().configureEach {
  doFirst { requirePublishedRuntime() }
}
if (releaseSigningKey.isPresent) {
  signing {
    useInMemoryPgpKeys(releaseSigningKey.get(), providers.environmentVariable("NUXIE_SIGNING_PASSWORD").orNull)
    sign(publishing.publications["release"])
  }
}

dependencies {
  api(project(":nuxie-android"))
  api(libs.androidx.compose.runtime)
  api(libs.androidx.compose.ui)
  implementation(libs.androidx.lifecycle.runtime.compose)

  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  testImplementation(libs.androidx.activity)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.compose.ui.test.manifest)
}
