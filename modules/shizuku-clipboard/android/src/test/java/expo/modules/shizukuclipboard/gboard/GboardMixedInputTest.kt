package expo.modules.shizukuclipboard.gboard

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.*
import org.junit.Test

class GboardMixedInputTest {
    @Test fun defaultOffAndRoundTrip() {
        assertFalse(GboardPolicy().mixedInput)
        assertFalse(GboardPolicy.from(emptyMap<String, Any>()).mixedInput)
        assertTrue(GboardPolicy.from(GboardPolicy(mixedInput = true).asMap()).mixedInput)
    }

    @Test fun literalKeysExcludeCommandsAndMulticharacterMacros() {
        assertEquals('@', MixedInputRules.key(-10009, "@"))
        assertEquals('@', MixedInputRules.key(-700005, "@"))
        assertEquals('A', MixedInputRules.key(29, "A"))
        assertEquals('8', MixedInputRules.key(15, "8"))
        assertNull(MixedInputRules.key(66, "@"))
        assertNull(MixedInputRules.key(-10009, "abc"))
        assertNull(MixedInputRules.key(-10009, "中"))
        assertNull(MixedInputRules.key(-10009, " "))
    }

    @Test fun nativeWorkerUsesOnlyActionOrCommitPayload() {
        assertEquals('@', ChineseMixedInputEvent.literal(4, '@', "ignored"))
        assertEquals('/', ChineseMixedInputEvent.literal(11, null, "/"))
        assertNull(ChineseMixedInputEvent.literal(5, null, "@"))
        assertNull(ChineseMixedInputEvent.literal(11, null, " "))
        assertNull(ChineseMixedInputEvent.literal(11, null, "你好"))
        assertNull(ChineseMixedInputEvent.literal(11, null, "ab"))
        assertNull(ChineseMixedInputEvent.literal(4, null, "@"))
        assertNull(ChineseMixedInputEvent.literal(2, '@', "@"))
    }

    @Test fun workerOriginDoesNotGuessFromTextOrKeyCode() {
        assertEquals(ChineseMixedInputEvent.Origin.PRESS, ChineseMixedInputEvent.origin(4, "PRESS"))
        assertEquals(ChineseMixedInputEvent.Origin.LONG_PRESS, ChineseMixedInputEvent.origin(4, "LONG_PRESS"))
        assertEquals(ChineseMixedInputEvent.Origin.SWIPE_UP, ChineseMixedInputEvent.origin(4, "SLIDE_UP"))
        assertEquals(ChineseMixedInputEvent.Origin.COMMIT, ChineseMixedInputEvent.origin(11, null))
        assertEquals(ChineseMixedInputEvent.Origin.UNKNOWN, ChineseMixedInputEvent.origin(4, "DOWN"))
    }

    @Test fun chineseWorkerMustBelongToCurrentEditor() {
        assertFalse(ChineseMixedInputEvent.sameSession(1L, 2L))
        assertFalse(ChineseMixedInputEvent.sameSession(null, 2L))
        assertTrue(ChineseMixedInputEvent.sameSession(2L, 2L))
    }

    @Test fun ordinaryProseIsNotAUsernameOrUrl() {
        assertTrue(MixedInputRules.starts("hello user", '@'))
        assertTrue(MixedInputRules.starts("user", '_'))
        assertTrue(MixedInputRules.starts("https", ':'))
        assertTrue(MixedInputRules.starts("www", '.'))
        assertFalse(MixedInputRules.starts("ordinary", '.'))
        assertFalse(MixedInputRules.starts("中文", '@'))
        assertFalse(MixedInputRules.starts("", '@'))
    }

    @Test fun structuredContinuationUsesActualCursorPrefix() {
        assertTrue(MixedInputRules.structured("example", '@'))
        assertTrue(MixedInputRules.structured("example@", 'g'))
        assertTrue(MixedInputRules.structured("example@gmail", '.'))
        assertTrue(MixedInputRules.structured("https:/", '/'))
        assertTrue(MixedInputRules.structured("www.example", '.'))
        assertTrue(MixedInputRules.structured("name_", '2'))
        assertFalse(MixedInputRules.structured("example@gmail.com ", 'h'))
        assertFalse(MixedInputRules.structured("ordinary", '.'))
        assertFalse(MixedInputRules.structured("中文", '@'))
        assertFalse(MixedInputRules.structured("name_", ' '))
    }

    @Test fun nativeUriModeChangesOnlyTextModeFlags() {
        val type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT or
            InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        val uri = MixedInputRules.structuredType(type, InputType.TYPE_TEXT_VARIATION_URI)
        assertEquals(InputType.TYPE_CLASS_TEXT, uri and InputType.TYPE_MASK_CLASS)
        assertEquals(InputType.TYPE_TEXT_VARIATION_URI, uri and InputType.TYPE_MASK_VARIATION)
        assertEquals(0, uri and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        assertEquals(0, uri and InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        assertTrue(uri and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0)
        assertTrue(MixedInputRules.nativeStructured(uri))
        assertEquals(InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, MixedInputRules.variation("example", '@'))
        assertEquals(InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, MixedInputRules.variation("example@", 'g'))
        assertEquals(InputType.TYPE_TEXT_VARIATION_URI, MixedInputRules.variation("https:/", '/'))
    }

    @Test fun excludeSensitiveEditors() {
        val text = InputType.TYPE_CLASS_TEXT
        assertTrue(MixedInputRules.eligible(text, 0))
        assertTrue(MixedInputRules.explicit(text or InputType.TYPE_TEXT_VARIATION_URI, null, null))
        assertTrue(MixedInputRules.explicit(text, null, "username"))
        assertFalse(MixedInputRules.explicit(text, null, "message"))
        assertFalse(MixedInputRules.eligible(text or InputType.TYPE_TEXT_VARIATION_PASSWORD, 0))
        assertFalse(MixedInputRules.eligible(text or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, 0))
        assertFalse(MixedInputRules.eligible(text, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING))
        assertFalse(MixedInputRules.eligible(InputType.TYPE_CLASS_NUMBER, 0))
    }
}
