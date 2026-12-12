package app.iduanju.core.plugin

import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class PluginImageHttpTest {
    @Test fun `selects compatibility TLS by scheme and port for each URL`() {
        val first = "https://covers.example.test/".toHttpUrl()
        val tls = PluginImageHttp.clientForAuthorizedUrl(first)
        val system = PluginImageHttp.clientForAuthorizedUrl(first.resolve("http://other.example.test:443/")!!)

        assertNotSame(system.sslSocketFactory, tls.sslSocketFactory)
        assertNotSame(system.connectionPool, tls.connectionPool)
        assertSame(tls, PluginImageHttp.clientForAuthorizedUrl(first.resolve("https://cdn.example.test:443/")!!))
        assertSame(system, PluginImageHttp.clientForAuthorizedUrl(first.resolve("https://cdn.example.test:8443/")!!))
    }

    @Test fun `image clients keep redirects manual and do not store cookies`() {
        val system = PluginImageHttp.clientForAuthorizedUrl("http://covers.example.test/".toHttpUrl())
        val tls = PluginImageHttp.clientForAuthorizedUrl("https://covers.example.test/".toHttpUrl())
        for (client in listOf(system, tls)) {
            assertFalse(client.followRedirects)
            assertFalse(client.followSslRedirects)
            assertSame(CookieJar.NO_COOKIES, client.cookieJar)
        }
        assertSame(system.hostnameVerifier, tls.hostnameVerifier)
    }
}
