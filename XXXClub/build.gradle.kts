version = 7

cloudstream {
    description = "Stream adult torrents from XXXClub via TorrServer & BitTorrent"
    authors = listOf("deepu2135")
    status = 1
    tvTypes = listOf("NSFW", "Torrent")
    requiresResources = false
    language = "en"
    iconUrl = "https://xxxclub.to/assets/icons/apple-touch-icon.png"
}

android {
    namespace = "com.xxxclub"
    defaultConfig {
        consumerProguardFiles("proguard-rules.pro")
    }
}
