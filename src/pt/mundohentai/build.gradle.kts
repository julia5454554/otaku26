import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Mundo Hentai"
    versionCode = 11
    contentWarning = ContentWarning.NSFW
    libVersion = "1.6"
    source {
        lang = "pt-BR"
        baseUrl = "https://mundohentaioficial.com"
    }
    deeplink {
        host("mundohentaioficial.com")
        path("/.*")
    }
}
