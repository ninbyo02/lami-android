package io.github.ninbyo02.lami.api

import io.github.ninbyo02.lami.db.entity.BaseUrl
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class RetrofitClientBaseUrlInitializationTest {
    private val saved = BaseUrl(id = 7, url = "http://server.local:11434/", isActive = true)

    @Test
    fun `empty server list does not create default localhost`() = runTest {
        val state = RetrofitClient.initialize({ emptyList() })

        assertEquals("", state.baseUrl)
        assertNull(state.errorMessage)
        assertNull(RetrofitClient.approvedBaseUrl("http://localhost:11434"))
    }

    @Test
    fun `valid selected server works even when an inactive entry is invalid`() = runTest {
        val state = RetrofitClient.initialize({ listOf(BaseUrl(1, "http://", false), saved) })

        assertEquals(saved.url, state.baseUrl)
        assertNull(state.errorMessage)
        assertEquals(saved.url, RetrofitClient.approvedBaseUrl(saved.url.trimEnd('/')))
        assertNull(RetrofitClient.approvedBaseUrl("http://other.local:11434"))
    }

    @Test
    fun `invalid active server clears the client and leaves alternatives unapproved`() = runTest {
        RetrofitClient.initialize({ listOf(saved) })
        val alternative = BaseUrl(id = 8, url = "http://other.local:11434/")
        val invalid = saved.copy(url = "https:/incomplete")

        val state = RetrofitClient.refreshBaseUrl({ listOf(invalid, alternative) })

        assertEquals("", state.baseUrl)
        assertEquals(SERVER_SELECTION_REQUIRED_MESSAGE, state.errorMessage)
        assertNull(RetrofitClient.approvedBaseUrl(saved.url))
        assertNull(RetrofitClient.approvedBaseUrl(alternative.url))
        assertThrows(IllegalStateException::class.java) { RetrofitClient.instance }
    }

    @Test
    fun `no active selection and ambiguous active selections both require confirmation`() = runTest {
        val second = BaseUrl(id = 8, url = "http://other.local:11434/", isActive = true)
        val withoutSelection = RetrofitClient.initialize({ listOf(saved.copy(isActive = false)) })
        val ambiguousSelection = RetrofitClient.initialize({ listOf(saved, second) })

        for (state in listOf(withoutSelection, ambiguousSelection)) {
            assertEquals("", state.baseUrl)
            assertEquals(SERVER_SELECTION_REQUIRED_MESSAGE, state.errorMessage)
        }
        assertNull(RetrofitClient.approvedBaseUrl(second.url))
    }

    @Test
    fun `a settings read failure clears an existing connection`() = runTest {
        RetrofitClient.initialize({ listOf(saved) })

        val state = RetrofitClient.refreshBaseUrl({ throw IOException("fixture read failure") })

        assertEquals("", state.baseUrl)
        assertEquals("サーバー設定を読み込めませんでした", state.errorMessage)
        assertNull(RetrofitClient.approvedBaseUrl(saved.url))
    }
}
