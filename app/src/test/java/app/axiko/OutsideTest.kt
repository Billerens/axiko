package app.axiko

import app.axiko.sense.Outside
import app.axiko.sense.ShareIn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OutsideTest {
    @Test
    fun mimePatternsMatchExactFamilyAndAny() {
        assertTrue(ShareIn.matches("text/plain", "text/plain"))
        assertTrue(ShareIn.matches("image/*", "image/png"))
        assertTrue(ShareIn.matches("*/*", "application/pdf"))
        assertTrue(ShareIn.matches("IMAGE/*", "image/jpeg"))
        assertFalse(ShareIn.matches("image/*", "text/plain"))
        assertFalse(ShareIn.matches("text/plain", "text/html"))
        assertFalse(ShareIn.matches("", "text/plain"))
    }

    @Test
    fun moduleMustTakeEveryPartOfAShare() {
        assertTrue(ShareIn.acceptsAll(listOf("image/*"), listOf("image/png", "image/jpeg")))
        assertFalse(ShareIn.acceptsAll(listOf("image/*"), listOf("image/png", "text/plain")))
        assertTrue(ShareIn.acceptsAll(listOf("image/*", "text/plain"), listOf("image/png", "text/plain")))
        assertFalse(ShareIn.acceptsAll(listOf("*/*"), emptyList()))
    }

    @Test
    fun linksOpenOnlyScreensOfModulesAndUi() {
        assertEquals("modules/notes/ui/index.html", Outside.screenPath("modules/notes/ui/index.html"))
        assertEquals("ui/settings/index.html#lan", Outside.screenPath("ui/settings/index.html#lan"))
        assertEquals("modules/a/ui/x.html?id=1", Outside.screenPath("modules/a/ui/x.html?id=1"))
        assertNull(Outside.screenPath("modules/../secrets/x.html"))
        assertNull(Outside.screenPath("modules/a/main.js"))
        assertNull(Outside.screenPath("data/x.html"))
        assertNull(Outside.screenPath("/modules/a/ui/x.html"))
        assertNull(Outside.screenPath("modules/a/ui/x.html/../../../y.js"))
    }
}
