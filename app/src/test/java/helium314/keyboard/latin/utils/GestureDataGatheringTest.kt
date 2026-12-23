// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.utils

import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.test.core.app.ApplicationProvider
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.keyboard.KeyboardId
import helium314.keyboard.keyboard.KeyboardLayoutSet
import helium314.keyboard.keyboard.internal.KeyboardParams
import helium314.keyboard.latin.App
import helium314.keyboard.latin.NgramContext
import helium314.keyboard.latin.SuggestedWords
import helium314.keyboard.latin.SuggestedWords.SuggestedWordInfo
import helium314.keyboard.latin.common.ComposedData
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.settings.Settings
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class GestureDataGatheringTest {
    private val context = ApplicationProvider.getApplicationContext<App>()

    @BeforeTest fun loadSettings() {
        Settings.init(context)
        Settings.getInstance().loadSettings(context)
    }

    @Test fun aGlidedWordIsNotSavedInAFieldThatAsksForNoSuggestions() {
        assertTrue(isSaved(InputType.TYPE_CLASS_TEXT))
        assertFalse(isSaved(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS))
        assertFalse(isSaved(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS))
    }

    private fun isSaved(type: Int): Boolean {
        val params = KeyboardParams()
        params.GRID_HEIGHT = 1
        params.GRID_WIDTH = 1
        params.mId = KeyboardLayoutSet.getFakeKeyboardId(KeyboardId.ELEMENT_ALPHABET)
        params.mId.mEditorInfo.apply {
            inputType = type
            packageName = "org.example"
        }
        val suggestions = SuggestionResults(1, false, false)
        suggestions.add(SuggestedWordInfo("hello", "", 1, 0, Dictionary.DICTIONARY_HARDCODED, 0, 0))
        val word = WordData("hello", suggestions, ComposedData.createForWord("hello"), NgramContext.EMPTY_PREV_WORDS_INFO,
            Keyboard(params), SuggestedWords.INPUT_STYLE_TAIL_BATCH, false)
        return WordData::class.java.getDeclaredMethod("isSavingOk", android.content.Context::class.java)
            .apply { isAccessible = true }.invoke(word, context) as Boolean
    }
}
