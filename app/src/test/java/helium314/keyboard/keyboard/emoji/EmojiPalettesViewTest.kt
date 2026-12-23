// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.keyboard.emoji

import android.text.InputType
import android.view.inputmethod.EditorInfo
import helium314.keyboard.ShadowInputMethodManager2
import helium314.keyboard.ShadowLocaleManagerCompat
import helium314.keyboard.keyboard.Key
import helium314.keyboard.latin.InputAttributes
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.settings.Settings
import org.junit.runner.RunWith
import org.mockito.Mockito.CALLS_REAL_METHODS
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.Test

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ShadowLocaleManagerCompat::class, ShadowInputMethodManager2::class])
class EmojiPalettesViewTest {
    @Test fun anEmojiFromAFieldThatAsksForNoSuggestionsIsNotARecentOne() {
        val latinIME = Robolectric.setupService(LatinIME::class.java)
        val recentEmojis = mock(DynamicGridKeyboard::class.java)
        val category = mock(EmojiCategory::class.java)
        `when`(category.getKeyboard(EmojiCategory.ID_RECENTS, 0)).thenReturn(recentEmojis)
        val view = mock(EmojiPalettesView::class.java, CALLS_REAL_METHODS)
        EmojiPalettesView::class.java.getDeclaredField("mEmojiCategory").apply { isAccessible = true }.set(view, category)
        val key = mock(Key::class.java)

        fun pickIn(inputType: Int, options: Int = 0) {
            val editorInfo = EditorInfo().apply {
                this.inputType = inputType
                imeOptions = options
            }
            Settings.getInstance().loadSettings(latinIME, Locale.ENGLISH, InputAttributes(editorInfo, false, ""))
            view.addRecentKey(key)
        }

        pickIn(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        pickIn(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        verify(recentEmojis, never()).addKeyFirst(key)
        pickIn(InputType.TYPE_CLASS_TEXT)
        verify(recentEmojis).addKeyFirst(key)
    }
}
