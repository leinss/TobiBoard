// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens

import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getAllSemanticsNodes
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@RunWith(RobolectricTestRunner::class)
class HfTokenDialogTest {
    @Test fun theKeyboardTreatsTheTokenAsAPassword() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { HfTokenDialog(initialValue = "", onDismiss = {}, onSave = {}, onClear = {}) }
        settle()
        val root = assertNotNull(ShadowDialog.getLatestDialog()?.window).decorView.composeRoot()
        val field = (root as RootForTest).semanticsOwner.getAllSemanticsNodes(mergingEnabled = true).single { SemanticsActions.SetText in it.config }
        assertNotNull(field.config[SemanticsActions.RequestFocus].action)()
        settle()

        val editorInfo = EditorInfo()
        assertNotNull(root.onCreateInputConnection(editorInfo), "the field has no focus")
        assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD, editorInfo.inputType and InputType.TYPE_MASK_VARIATION)
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))

    private fun View.composeRoot(): View? = if (this is RootForTest) this
        else (this as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { group.getChildAt(it).composeRoot() } }
}
