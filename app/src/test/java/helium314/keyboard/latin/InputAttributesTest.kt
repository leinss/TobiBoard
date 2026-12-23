// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class InputAttributesTest {
    @Test fun aFieldThatForbidsLearningIsNoSameInputType() {
        val field = InputAttributes(editorInfo(EditorInfo.IME_ACTION_DONE), false, "")
        assertTrue(field.isSameInputType(editorInfo(EditorInfo.IME_ACTION_SEND))) // the action changes no setting
        assertFalse(field.isSameInputType(editorInfo(EditorInfo.IME_FLAG_FORCE_ASCII)))
        assertFalse(field.isSameInputType(editorInfo(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)))
        assertTrue(InputAttributes(editorInfo(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING), false, "")
            .isSameInputType(editorInfo(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)))
    }

    private fun editorInfo(options: Int) = EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT
        imeOptions = options
    }
}
