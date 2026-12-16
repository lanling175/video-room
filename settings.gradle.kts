pluginManagement {
    repositories {
        google {
            content { includeGroupByRegex("com[.]android.*"); includeGroupByRegex("com[.]google.*"); includeGroupByRegex("androidx.*") }
        }
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google {
            content { includeGroupByRegex("com[.]android.*"); includeGroupByRegex("com[.]google.*"); includeGroupByRegex("androidx.*") }
        }
        mavenCentral()
    }
}

rootProject.name = "video-room"
include(":app", ":room-core")
