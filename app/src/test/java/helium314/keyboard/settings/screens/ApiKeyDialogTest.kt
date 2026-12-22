// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import helium314.keyboard.latin.R
import helium314.keyboard.latin.voice.AiProvider
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The dialog that stores, replaces and removes an API key, driven through its accessibility tree. */
@RunWith(RobolectricTestRunner::class)
class ApiKeyDialogTest {

    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val saved = mutableListOf<String>()
    private var dismissed = 0

    @Test
    fun aStoredKeyCanBeRemoved() {
        show(hasStoredKey = true)

        click(R.string.voice_api_key_remove)

        assertEquals(listOf(""), saved, "an empty text removes the key, see SecretStoreTest")
        assertEquals(1, dismissed)
    }

    @Test
    fun withoutAStoredKeyThereIsNothingToRemove() {
        show(hasStoredKey = false)

        assertNull(node(R.string.voice_api_key_remove))
        assertNull(node(R.string.voice_api_key_replace_hint))
    }

    @Test
    fun aStoredKeyIsNotPutIntoTheFieldAndOkStaysOff() {
        show(hasStoredKey = true)

        assertNotNull(node(R.string.voice_api_key_replace_hint))
        assertEquals("", textField().config.getOrNull(SemanticsProperties.EditableText)?.text)
        assertTrue(isDisabled(android.R.string.ok), "an untouched dialog must not remove a working key")
    }

    @Test
    fun aNewKeyIsTrimmedAndSaved() {
        show(hasStoredKey = true)

        type(" not-a-real-key ")
        assertFalse(isDisabled(android.R.string.ok))
        click(android.R.string.ok)

        assertEquals(listOf("not-a-real-key"), saved)
        assertEquals(1, dismissed)
    }

    @Test
    fun aFailedRemovalIsReportedAndDoesNotCrash() {
        // Robolectric has no AndroidKeyStore, so the encrypted store cannot be opened here.
        assertFalse(saveApiKey(context, AiProvider.OPENROUTER, ""))
        assertEquals(
            context.getString(R.string.voice_error_secure_storage_unavailable),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    private fun show(hasStoredKey: Boolean) {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            ApiKeyDialog(
                title = "Key",
                hasStoredKey = hasStoredKey,
                onDismissRequest = { dismissed++ },
                onSave = { saved += it },
            )
        }
        settle()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))

    private fun nodes(): List<SemanticsNode> {
        val dialog = assertNotNull(ShadowDialog.getLatestDialog(), "no dialog is open")
        return assertNotNull(dialog.window).decorView.composeRoots()
            .flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }
    }

    private fun View.composeRoots(): List<RootForTest> =
        listOfNotNull(this as? RootForTest) +
            ((this as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { group.getChildAt(it).composeRoots() } }.orEmpty())

    private fun node(textRes: Int): SemanticsNode? = nodes().firstOrNull { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == context.getString(textRes) }
    }

    private fun textField(): SemanticsNode = nodes().single { SemanticsActions.SetText in it.config }

    private fun isDisabled(textRes: Int): Boolean =
        SemanticsProperties.Disabled in assertNotNull(node(textRes)).config

    private fun click(textRes: Int) {
        val onClick = assertNotNull(node(textRes)?.config?.getOrNull(SemanticsActions.OnClick)?.action)
        onClick()
        settle()
    }

    private fun type(text: String) {
        assertNotNull(textField().config[SemanticsActions.SetText].action)(AnnotatedString(text))
        settle()
    }
}
