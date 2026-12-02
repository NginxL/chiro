rootProject.name = "chiro"

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

include("core", "server", "cli")
include("tools:sample-vault-gen")
