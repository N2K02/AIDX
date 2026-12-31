pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

val packagesToken: String? = providers.environmentVariable("N2K02_PACKAGES_TOKEN").orNull

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        if (!packagesToken.isNullOrBlank()) {
            listOf("n2k02theme" to "theme", "n2k02updater" to "updater", "n2k02NetworkCore" to "networkcore").forEach { (repo, artifact) ->
                maven {
                    name = "N2K02_$artifact"
                    url = uri("https://maven.pkg.github.com/N2K02/$repo")
                    credentials {
                        username = "N2K02"
                        password = packagesToken
                    }
                    content { includeModule("dev.n2k02", artifact) }
                }
            }
        }
    }
}

rootProject.name = "AIDX"
include(":engine")
// The app needs the shared theme and updater packages. Without the token only the engine is built.
if (packagesToken.isNullOrBlank()) logger.warn("N2K02_PACKAGES_TOKEN is not set: building :engine only") else include(":app")
