import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Universo Hentai"
    versionCode = 2
    contentWarning = ContentWarning.NSFW
    libVersion = "1.6"
    source {
        lang = "pt-BR"
        baseUrl = "https://universohentai.com"
    }
    deeplink {
        host("universohentai.com")
        path("/.*")
    }
}
