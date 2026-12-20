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
        assertEquals('A', MixedInputRules.key(29, "A"))
        assertEquals('8', MixedInputRules.key(15, "8"))
        assertNull(MixedInputRules.key(66, "@"))
        assertNull(MixedInputRules.key(-10009, "abc"))
        assertNull(MixedInputRules.key(-10009, "中"))
        assertNull(MixedInputRules.key(-10009, " "))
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
