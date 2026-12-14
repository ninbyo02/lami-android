package io.github.ninbyo02.lami.db.repository

import io.github.ninbyo02.lami.db.dao.BaseUrlDao
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.util.normalizeServerBaseUrl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

fun interface BaseUrlProvider {
    suspend fun getAll(): List<BaseUrl>
}

internal fun List<BaseUrl>.selectedServerBaseUrl(): String? =
    singleOrNull { it.isActive }?.let { normalizeServerBaseUrl(it.url, authenticated = !it.apiKey.isNullOrBlank()) }

class BaseUrlRepository(private val baseUrlDao: BaseUrlDao) : BaseUrlProvider {
    val activeBaseUrl: StateFlow<String> = activeBaseUrlFlow

    override suspend fun getAll(): List<BaseUrl> = baseUrlDao.getAll()

    suspend fun replaceAll(baseUrls: List<BaseUrl>, refreshActive: Boolean = true) {
        baseUrlDao.replaceBaseUrls(baseUrls)
        if (refreshActive) {
            refreshActiveBaseUrl()
        }
    }

    suspend fun setActive(id: Int) {
        baseUrlDao.setActive(id)
        refreshActiveBaseUrl()
    }

    suspend fun refreshActiveBaseUrl() {
        updateActiveBaseUrl(getAll().selectedServerBaseUrl().orEmpty())
    }

    fun updateActiveBaseUrl(baseUrl: String) {
        activeBaseUrlState.update { baseUrl.trimEnd('/') }
    }

    private companion object {
        val activeBaseUrlState = MutableStateFlow("")
        val activeBaseUrlFlow: StateFlow<String> = activeBaseUrlState.asStateFlow()
    }
}
