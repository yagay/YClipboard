package expo.modules.shizukuclipboard.gboard
import org.junit.Assert.*
import org.junit.Test

class GboardSpaceSwipeTest {
    @Test fun quickSwipeOnly() {
        assertTrue(SpaceSwipeRules.fast(-60f, 5f, 130, 45f, 180))
        assertTrue(SpaceSwipeRules.fast(60f, 5f, 130, 45f, 180))
        assertFalse(SpaceSwipeRules.fast(60f, 5f, 181, 45f, 180))
        assertFalse(SpaceSwipeRules.fast(10f, 0f, 20, 45f, 180))
        assertFalse(SpaceSwipeRules.fast(60f, 50f, 100, 45f, 180))
        assertFalse(SpaceSwipeRules.fast(60f, 0f, 0, 45f, 180))
    }
    @Test fun directionalAndToggle() {
        assertEquals("zh", SpaceSwipeRules.target("direction", "en", -60f))
        assertEquals("en", SpaceSwipeRules.target("direction", "zh", 60f))
        assertEquals("en", SpaceSwipeRules.target("reverse", "zh", -60f))
        assertEquals("zh", SpaceSwipeRules.target("toggle", "en", 60f))
        assertEquals("en", SpaceSwipeRules.target("toggle", "zh", -60f))
        assertNull(SpaceSwipeRules.target("toggle", "fr", 60f))
    }
    @Test fun independentAndValidatedSettings() {
        val p = GboardPolicy.from(mapOf("spaceSwipe" to true, "spaceSwipeDistance" to -1,
            "spaceSwipeMode" to "unknown", "spaceSwipeDuration" to 999))
        assertTrue(p.spaceSwipe)
        assertFalse(p.enabled)
        assertEquals(45, p.spaceSwipeDistance)
        assertEquals(180, p.spaceSwipeDuration)
        assertEquals("direction", p.spaceSwipeMode)
        assertFalse(GboardPolicy().spaceSwipe)
    }
}
