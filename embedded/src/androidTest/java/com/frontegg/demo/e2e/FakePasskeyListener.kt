package com.frontegg.demo.e2e

import android.net.Uri
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** Stands in for the SDK's passkey listener, which needs HTTPS and a credential on the device. */
class FakePasskeyListener(private val enrolledCredentialId: String) : WebViewCompat.WebMessageListener {

    val requestedCredentialIds = CopyOnWriteArrayList<String>()

    override fun onPostMessage(
        view: WebView,
        message: WebMessageCompat,
        sourceOrigin: Uri,
        isMainFrame: Boolean,
        replyProxy: JavaScriptReplyProxy,
    ) {
        val request = JSONObject(message.data.orEmpty()).getJSONObject("request")
        val allowedCredentials = request.getJSONArray("allowCredentials")
        val credentialIds = (0 until allowedCredentials.length()).map { index ->
            allowedCredentials.getJSONObject(index).getString("id")
        }
        requestedCredentialIds.addAll(credentialIds)

        val reply = if (enrolledCredentialId in credentialIds) {
            listOf("success", assertion(), "get")
        } else {
            listOf("error", "No matching credential", "get")
        }
        replyProxy.postMessage(JSONArray(reply).toString())
    }

    private fun assertion(): JSONObject {
        val response = JSONObject()
            .put("clientDataJSON", "AAAA")
            .put("authenticatorData", "AAAA")
            .put("signature", "AAAA")
        return JSONObject()
            .put("id", enrolledCredentialId)
            .put("rawId", enrolledCredentialId)
            .put("type", "public-key")
            .put("response", response)
    }
}
