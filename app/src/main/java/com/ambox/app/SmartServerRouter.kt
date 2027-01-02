package com.ambox.app

/**
 * Backwards-compatible facade delegating all multi-provider VOD routing
 * to the unified ProviderManager (Oscar, MyCima, Akwam, 3isk, Asia2TV, Anime4Up).
 */
class SmartServerRouter(oscarEngine: OscarEngine) {

    val providerManager = ProviderManager(oscarEngine)

    fun cancelActiveSearch() = providerManager.cancelActiveSearch()

    fun getRegisteredProvidersJson(): String = providerManager.getRegisteredProvidersJson()

    suspend fun resolveSmartServersProgressive(
        title: String,
        origTitle: String,
        isTv: Boolean,
        season: Int,
        episode: Int,
        categoryHint: String,
        origLang: String,
        forceRefresh: Boolean = false,
        onBatch: (String) -> Unit
    ) {
        val query = TitleQuery(
            title = title,
            origTitle = origTitle,
            isTv = isTv,
            season = season,
            episode = episode,
            categoryHint = categoryHint,
            origLang = origLang,
            forceRefresh = forceRefresh
        )
        providerManager.resolveProgressive(query, onBatch)
    }

    suspend fun resolveSmartServersJson(
        title: String,
        origTitle: String,
        isTv: Boolean,
        season: Int,
        episode: Int,
        categoryHint: String,
        origLang: String,
        forceBackupOnly: Boolean = false
    ): String {
        val query = TitleQuery(
            title = title,
            origTitle = origTitle,
            isTv = isTv,
            season = season,
            episode = episode,
            categoryHint = categoryHint,
            origLang = origLang,
            forceRefresh = forceBackupOnly
        )
        return providerManager.resolveAllJson(query)
    }
}
