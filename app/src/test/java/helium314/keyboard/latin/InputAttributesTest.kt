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

    @Test fun aFieldThatIsNotForTextCanForbidLearningToo() {
        for (type in listOf(InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE, InputType.TYPE_CLASS_DATETIME, InputType.TYPE_NULL)) {
            assertTrue(InputAttributes(editorInfo(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING, type), false, "").mNoLearning)
            assertFalse(InputAttributes(editorInfo(EditorInfo.IME_ACTION_DONE, type), false, "").mNoLearning)
        }
        assertFalse(InputAttributes(null, false, "").mNoLearning)
    }

    private fun editorInfo(options: Int, type: Int = InputType.TYPE_CLASS_TEXT) = EditorInfo().apply {
        inputType = type
        imeOptions = options
    }
}
