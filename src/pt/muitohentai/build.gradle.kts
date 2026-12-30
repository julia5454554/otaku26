import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Muito Hentai"
    versionCode = 5
    contentWarning = ContentWarning.NSFW
    libVersion = "1.6"
    source {
        lang = "pt-BR"
        baseUrl = "https://www.muitohentai.com"
    }
    deeplink {
        host("muitohentai.com")
        path("/.*")
    }
}
