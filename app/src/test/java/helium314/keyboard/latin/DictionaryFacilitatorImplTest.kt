// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import helium314.keyboard.TestUserDictionary
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.dictionary.ExpandableBinaryDictionary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
class DictionaryFacilitatorImplTest {
    @Test fun anAddressIsNotCopiedToTheDictionaryThatOtherAppsRead() {
        TestUserDictionary.install(emptyList())
        val facilitator = DictionaryFacilitatorImpl()
        val group = Class.forName("helium314.keyboard.latin.DictionaryGroup").declaredConstructors
            .single { it.parameterCount == 4 }.apply { isAccessible = true }
            .newInstance(Locale.ENGLISH, null, mapOf(Dictionary.TYPE_USER to dictionary(), Dictionary.TYPE_USER_HISTORY to dictionary()), null)
        field(DictionaryFacilitatorImpl::class.java, "dictionaryGroups").set(facilitator, listOf(group))
        val add = DictionaryFacilitatorImpl::class.java.getDeclaredMethod("addToPersonalDictionaryIfInvalidButInHistory", String::class.java)
            .apply { isAccessible = true }

        for (word in listOf("max@example.com", "www.example.com", "example.com", "Leinss")) add.invoke(facilitator, word)

        val scope = field(DictionaryFacilitatorImpl::class.java, "scope").get(facilitator) as CoroutineScope
        runBlocking { scope.coroutineContext.job.children.forEach { it.join() } }
        assertEquals(listOf("Leinss"), TestUserDictionary.words)
    }

    /** a dictionary that has every word often enough */
    private fun dictionary() = mock(ExpandableBinaryDictionary::class.java).also {
        `when`(it.getFrequency(anyString())).thenReturn(200)
        field(ExpandableBinaryDictionary::class.java, "mContext").set(it, ApplicationProvider.getApplicationContext<Context>())
    }

    private fun field(owner: Class<*>, name: String) = owner.getDeclaredField(name).apply { isAccessible = true }
}
