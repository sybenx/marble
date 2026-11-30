package cc.aaro.cosign.web

import org.junit.Assert.assertTrue
import org.junit.Test

/** Remove expires a site's cookies under every path its pages were on, not only Path=/. */
class ExpireCookiesTest {
    @Test fun everyPathAndSecure() {
        val jar = mapOf("https://app.example.com/" to "a=1", "https://app.example.com/x/y" to "a=1; b=2")
        val lines = expireCookies("https://app.example.com", listOf("https://app.example.com/", "https://app.example.com/x/y"), jar::get)
        for (n in listOf("a", "b")) for (p in listOf("/", "/x", "/x/", "/x/y")) {
            assertTrue("$n $p", "$n=; Max-Age=0; Path=$p; Secure" in lines)
            assertTrue("$n $p domain", "$n=; Max-Age=0; Path=$p; Domain=app.example.com; Secure" in lines)
        }
    }

    @Test fun nothingStoredNothingToDo() {
        assertTrue(expireCookies("https://app.example.com", listOf("https://app.example.com/"), { null }).isEmpty())
    }
}
