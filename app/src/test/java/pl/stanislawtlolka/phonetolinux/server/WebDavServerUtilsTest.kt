package pl.stanislawtlolka.phonetolinux.server

import org.junit.Assert.assertEquals
import org.junit.Test

class WebDavServerUtilsTest {

    @Test
    fun escapeXml_escapesSpecialCharacters() {
        assertEquals(
            "A &amp; B &lt;tag&gt; &quot;quoted&quot; &apos;single&apos;",
            WebDavServer.escapeXml("A & B <tag> \"quoted\" 'single'")
        )
    }

    @Test
    fun encodeHrefPath_encodesSpacesAndPreservesSlashes() {
        assertEquals(
            "/DCIM/My%20Photos/IMG%20001.jpg",
            WebDavServer.encodeHrefPath("/DCIM/My Photos/IMG 001.jpg")
        )
    }
}
