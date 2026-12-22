// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * A connection that answers [status] with [body] and never opens a socket. It checks header values
 * like the HTTP stack on a device does, including the message that quotes the rejected value.
 */
internal class FakeHttpConnection(
    url: String,
    private val status: Int = 200,
    private val body: (FakeHttpConnection) -> String = { "" },
    private val onConnect: (FakeHttpConnection) -> Unit = {},
) : HttpURLConnection(URL(url)) {
    val headers = linkedMapOf<String, String>()
    private val sent = ByteArrayOutputStream()

    override fun setRequestProperty(key: String, value: String) {
        value.forEachIndexed { i, c ->
            require(c == '\t' || c in ' '..'~') {
                "Unexpected char 0x%02x at %d in %s value: %s".format(c.code, i, key, value)
            }
        }
        headers[key] = value
    }

    override fun getOutputStream(): ByteArrayOutputStream = sent
    override fun getResponseCode(): Int { onConnect(this); return status }
    override fun getHeaderField(name: String?): String? = null
    override fun getInputStream(): InputStream = ByteArrayInputStream(body(this).toByteArray())
    override fun getErrorStream(): InputStream = getInputStream()
    override fun connect() = Unit
    override fun disconnect() = Unit
    override fun usingProxy(): Boolean = false
}
