import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Hentai Tokyo"
    versionCode = 1
    contentWarning = ContentWarning.NSFW
    libVersion = "1.6"

    source {
        lang = "pt-BR"
        baseUrl = "https://hentaitokyo.net"
    }

    deeplink {
        host("hentaitokyo.net")
        host("www.hentaitokyo.net")
        path("/.*")
    }
}
