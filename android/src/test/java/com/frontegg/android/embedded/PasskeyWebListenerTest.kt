package com.frontegg.android.embedded

import android.net.Uri
import android.widget.Toast
import androidx.credentials.GetCredentialResponse
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import com.frontegg.android.services.FronteggInnerStorage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class PasskeyWebListenerTest {

    private val credentialManagerHandler = mockk<CredentialManagerHandler>()
    private val origin = mockk<Uri>()
    private lateinit var listener: PasskeyWebListener

    @Before
    fun setUp() {
        mockkConstructor(FronteggInnerStorage::class)
        every { anyConstructed<FronteggInnerStorage>().baseUrl } returns BASE_URL
        every { origin.scheme } returns "https"
        every { origin.host } returns "auth.example.com"
        mockkStatic(Uri::class, Toast::class)
        every { Uri.parse(BASE_URL) } returns origin
        every { Toast.makeText(any(), any<CharSequence>(), any()) } returns mockk(relaxed = true)
        listener = PasskeyWebListener(
            mockk(relaxed = true),
            CoroutineScope(Dispatchers.Unconfined),
            credentialManagerHandler
        )
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `overlapping request is rejected and the first one still gets its own reply`() {
        val credential = CompletableDeferred<GetCredentialResponse>()
        coEvery { credentialManagerHandler.getPasskey(any()) } coAnswers { credential.await() }

        val firstReplies = requestPasskey()
        val secondReplies = requestPasskey()
        credential.complete(GetCredentialResponse(PublicKeyCredential("{\"id\":\"passkey\"}")))

        assertEquals(listOf("success"), firstReplies)
        assertEquals(listOf("error"), secondReplies)
        coVerify(exactly = 1) { credentialManagerHandler.getPasskey(any()) }
    }

    @Test
    fun `new request is accepted after the previous one is cancelled`() {
        coEvery { credentialManagerHandler.getPasskey(any()) } throws
            GetCredentialCancellationException("cancelled")

        assertEquals(listOf("error"), requestPasskey())
        assertEquals(listOf("error"), requestPasskey())

        coVerify(exactly = 2) { credentialManagerHandler.getPasskey(any()) }
    }

    @Test
    fun `navigation cancels the open request so the new page can start one`() {
        val credential = CompletableDeferred<GetCredentialResponse>()
        coEvery { credentialManagerHandler.getPasskey(any()) } coAnswers { credential.await() }

        val oldPageReplies = requestPasskey()
        listener.onPageStarted()
        val newPageReplies = requestPasskey()
        credential.complete(GetCredentialResponse(PublicKeyCredential("{\"id\":\"passkey\"}")))

        assertEquals(emptyList<String>(), oldPageReplies)
        assertEquals(listOf("success"), newPageReplies)
    }

    private fun requestPasskey(): List<String> {
        val replyStatuses = mutableListOf<String>()
        val replyProxy = mockk<JavaScriptReplyProxy>()
        every { replyProxy.postMessage(any<String>()) } answers {
            replyStatuses.add(JSONArray(firstArg<String>()).getString(0))
        }
        listener.onPostMessage(
            mockk(),
            WebMessageCompat("{\"type\":\"get\",\"request\":\"{}\"}"),
            origin,
            true,
            replyProxy
        )
        return replyStatuses
    }

    private companion object {
        const val BASE_URL = "https://auth.example.com"
    }
}
