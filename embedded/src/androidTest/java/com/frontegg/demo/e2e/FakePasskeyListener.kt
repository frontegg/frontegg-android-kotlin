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

    val requests = CopyOnWriteArrayList<JSONObject>()

    override fun onPostMessage(
        view: WebView,
        message: WebMessageCompat,
        sourceOrigin: Uri,
        isMainFrame: Boolean,
        replyProxy: JavaScriptReplyProxy,
    ) {
        val messageData = JSONObject(message.data.orEmpty())
        val requestType = messageData.getString("type")
        val request = messageData.getJSONObject("request")
        requests.add(request)

        val credentialIds = allowedCredentialIds(request)
        val reply = if (credentialIds == null || enrolledCredentialId in credentialIds) {
            listOf("success", credential(requestType), requestType)
        } else {
            listOf("error", "No matching credential", requestType)
        }
        replyProxy.postMessage(JSONArray(reply).toString())
    }

    /** Null when the request allows any credential. */
    fun allowedCredentialIds(request: JSONObject): List<String>? {
        val allowedCredentials = request.optJSONArray("allowCredentials") ?: return null
        return (0 until allowedCredentials.length()).map { index ->
            allowedCredentials.getJSONObject(index).getString("id")
        }
    }

    private fun credential(requestType: String): JSONObject {
        val response = JSONObject().put("clientDataJSON", "AAAA")
        if (requestType == "create") {
            response.put("attestationObject", "AAAA")
        } else {
            response.put("authenticatorData", "AAAA").put("signature", "AAAA")
        }
        return JSONObject()
            .put("id", enrolledCredentialId)
            .put("rawId", enrolledCredentialId)
            .put("type", "public-key")
            .put("response", response)
    }
}
