// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens

import android.Manifest
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.core.content.edit
import helium314.keyboard.keyboard.KeyboardSwitcher
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import helium314.keyboard.latin.R
import helium314.keyboard.latin.permissions.PermissionsUtil
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.Theme
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.latin.utils.previewDark
import helium314.keyboard.latin.voice.AiProvider
import helium314.keyboard.latin.voice.ApiKeyProbe
import helium314.keyboard.latin.voice.ApiKeyProbeOutcome
import helium314.keyboard.latin.voice.ConsentCopy
import helium314.keyboard.latin.voice.ZdrSupport
import helium314.keyboard.latin.voice.ModelCatalog
import helium314.keyboard.latin.voice.OpenRouterClient
import helium314.keyboard.latin.voice.PolishLevel
import helium314.keyboard.latin.voice.parseVoiceDictionaryTerms
import helium314.keyboard.latin.voice.parseExpectedLanguages
import helium314.keyboard.latin.voice.resolveVoiceModel
import helium314.keyboard.latin.voice.SecretStore
import helium314.keyboard.latin.voice.apiKeyPrefKey
import helium314.keyboard.latin.voice.defaultApiKey
import helium314.keyboard.latin.voice.isValidCustomModelSlug
import helium314.keyboard.latin.voice.openHttpConnection
import helium314.keyboard.latin.voice.resetUnsupportedModels
import helium314.keyboard.latin.voice.UsageTracker
import helium314.keyboard.latin.voice.local.ModelStorage
import helium314.keyboard.latin.voice.local.SttModelInfo
import helium314.keyboard.settings.SearchSettingsScreen
import helium314.keyboard.settings.Setting
import helium314.keyboard.settings.SettingsDestination
import helium314.keyboard.settings.dialogs.ConfirmationDialog
import helium314.keyboard.settings.dialogs.ListPickerDialog
import helium314.keyboard.settings.dialogs.TextInputDialog
import helium314.keyboard.settings.initPreview
import helium314.keyboard.settings.preferences.ListPreference
import helium314.keyboard.settings.preferences.ModelListPreference
import helium314.keyboard.settings.preferences.Preference
import helium314.keyboard.settings.preferences.SliderPreference
import helium314.keyboard.settings.preferences.SwitchPreference
import helium314.keyboard.settings.preferences.TextInputPreference
import helium314.keyboard.settings.preferences.rememberBooleanPreferenceState
import helium314.keyboard.settings.preferences.rememberStringPreferenceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
fun VoiceScreen(
    onClickBack: () -> Unit,
) {
    val voiceInputEnabled by rememberBooleanPreferenceState(
        Settings.PREF_VOICE_INPUT_ENABLED,
        Defaults.PREF_VOICE_INPUT_ENABLED
    )
    val voiceModel by rememberStringPreferenceState(Settings.PREF_VOICE_MODEL, Defaults.PREF_VOICE_MODEL)
    val sttModel by rememberStringPreferenceState(Settings.PREF_VOICE_STT_MODEL, Defaults.PREF_VOICE_STT_MODEL)
    val providerPref by rememberStringPreferenceState(Settings.PREF_AI_PROVIDER, Defaults.PREF_AI_PROVIDER)
    val traditionalEnabled by rememberBooleanPreferenceState(
        Settings.PREF_VOICE_TRADITIONAL_BUTTON_ENABLED,
        Defaults.PREF_VOICE_TRADITIONAL_BUTTON_ENABLED
    )
    val sttEnabled by rememberBooleanPreferenceState(Settings.PREF_VOICE_STT_ENABLED, Defaults.PREF_VOICE_STT_ENABLED)
    val voiceAutoStop by rememberBooleanPreferenceState(
        Settings.PREF_VOICE_AUTO_STOP_SILENCE,
        Defaults.PREF_VOICE_AUTO_STOP_SILENCE
    )
    val autoPolishEnabled by rememberBooleanPreferenceState(
        Settings.PREF_VOICE_AUTO_POLISH_ENABLED,
        Defaults.PREF_VOICE_AUTO_POLISH_ENABLED
    )
    val polishModel by rememberStringPreferenceState(
        Settings.PREF_VOICE_POLISH_MODEL,
        Defaults.PREF_VOICE_POLISH_MODEL
    )

    SearchSettingsScreen(
        onClickBack = onClickBack,
        title = stringResource(R.string.settings_screen_voice),
        settings = buildVoiceScreenItems(
            voiceInputEnabled = voiceInputEnabled,
            voiceModel = voiceModel,
            sttModel = sttModel,
            provider = AiProvider.fromPref(providerPref),
            traditionalEnabled = traditionalEnabled,
            sttEnabled = sttEnabled,
            voiceAutoStop = voiceAutoStop,
            autoPolishEnabled = autoPolishEnabled,
            polishModel = polishModel,
        )
    )
}

internal fun buildVoiceScreenItems(
    voiceInputEnabled: Boolean,
    voiceModel: String,
    sttModel: String = Defaults.PREF_VOICE_STT_MODEL,
    provider: AiProvider = AiProvider.OPENROUTER,
    traditionalEnabled: Boolean = Defaults.PREF_VOICE_TRADITIONAL_BUTTON_ENABLED,
    sttEnabled: Boolean = Defaults.PREF_VOICE_STT_ENABLED,
    voiceAutoStop: Boolean = Defaults.PREF_VOICE_AUTO_STOP_SILENCE,
    autoPolishEnabled: Boolean = Defaults.PREF_VOICE_AUTO_POLISH_ENABLED,
    polishModel: String = Defaults.PREF_VOICE_POLISH_MODEL,
): List<Any?> {
    val cloud = provider.isCloud
    return listOf(
    Settings.PREF_VOICE_INPUT_ENABLED,
    if (voiceInputEnabled) Settings.PREF_AI_PROVIDER else null,
    if (voiceInputEnabled && !cloud) Settings.PREF_VOICE_ACTION_LOCAL_MODEL else null,
    if (voiceInputEnabled && cloud) provider.apiKeyPrefKey() else null,
    if (voiceInputEnabled && provider == AiProvider.OPENROUTER) Settings.PREF_OPENROUTER_ZDR_ENABLED else null,
    if (voiceInputEnabled && cloud) Settings.PREF_VOICE_ACTION_TEST_KEY else null,
    // Traditional voice (chat-audio) subsection. The "Show voice button" toggle stays
    // visible for LOCAL too — it controls whether the mic appears in the long-press-Enter
    // popup, which is the only voice trigger for either cloud or on-device. Only the
    // cloud-specific knobs (model picker, prompt, dictionary, expected languages) hide
    // for LOCAL; Parakeet has nothing to do with any of them.
    if (voiceInputEnabled) R.string.voice_traditional_category else null,
    if (voiceInputEnabled) Settings.PREF_VOICE_TRADITIONAL_BUTTON_ENABLED else null,
    if (voiceInputEnabled && cloud && traditionalEnabled) Settings.PREF_VOICE_MODEL else null,
    if (voiceInputEnabled && cloud && traditionalEnabled && voiceModel == "custom") Settings.PREF_VOICE_MODEL_CUSTOM else null,
    if (voiceInputEnabled && cloud && traditionalEnabled) Settings.PREF_VOICE_ACTION_PROMPT_PRESET else null,
    if (voiceInputEnabled && cloud && traditionalEnabled) Settings.PREF_VOICE_TRANSCRIPTION_PROMPT else null,
    if (voiceInputEnabled && cloud && traditionalEnabled) Settings.PREF_VOICE_TRANSCRIPTION_DICTIONARY else null,
    if (voiceInputEnabled && cloud && traditionalEnabled) Settings.PREF_VOICE_EXPECTED_LANGUAGES else null,
    // Dedicated STT subsection — fully independent toggle and settings.
    if (voiceInputEnabled && provider == AiProvider.OPENROUTER) R.string.voice_stt_category else null,
    if (voiceInputEnabled && provider == AiProvider.OPENROUTER) Settings.PREF_VOICE_STT_ENABLED else null,
    if (voiceInputEnabled && provider == AiProvider.OPENROUTER && sttEnabled) Settings.PREF_VOICE_STT_MODEL else null,
    if (voiceInputEnabled && provider == AiProvider.OPENROUTER && sttEnabled && sttModel == "custom") Settings.PREF_VOICE_STT_MODEL_CUSTOM else null,
    if (voiceInputEnabled && provider == AiProvider.OPENROUTER && sttEnabled) Settings.PREF_VOICE_STT_PROMPT else null,
    if (voiceInputEnabled && provider == AiProvider.OPENROUTER && sttEnabled) Settings.PREF_VOICE_STT_DICTIONARY else null,
    if (voiceInputEnabled && provider == AiProvider.OPENROUTER && sttEnabled) Settings.PREF_VOICE_STT_EXPECTED_LANGUAGES else null,
    // Auto-polish is a cloud-only pass: needs a second model loaded alongside on-device STT,
    // which we don't ship today.
    if (voiceInputEnabled && cloud) R.string.voice_polish_category else null,
    if (voiceInputEnabled && cloud) Settings.PREF_VOICE_AUTO_POLISH_ENABLED else null,
    if (voiceInputEnabled && cloud && autoPolishEnabled) Settings.PREF_VOICE_POLISH_LEVEL else null,
    if (voiceInputEnabled && cloud && autoPolishEnabled) Settings.PREF_VOICE_POLISH_MODEL else null,
    if (voiceInputEnabled && cloud && autoPolishEnabled && polishModel == "custom") Settings.PREF_VOICE_POLISH_MODEL_CUSTOM else null,
    // Shared playback / capture options apply to both flows.
    if (voiceInputEnabled) R.string.voice_shared_category else null,
    // Language hint only feeds cloud STT — Parakeet v3-int8 detects the language itself.
    if (voiceInputEnabled && cloud) Settings.PREF_VOICE_LANGUAGE_HINT else null,
    if (voiceInputEnabled) Settings.PREF_VOICE_SPACE_HEURISTIC else null,
    if (voiceInputEnabled) Settings.PREF_VOICE_COPY_TO_CLIPBOARD else null,
    if (voiceInputEnabled) Settings.PREF_VOICE_HAPTIC_FEEDBACK else null,
    if (voiceInputEnabled) Settings.PREF_VOICE_MIC_SENSITIVITY else null,
    if (voiceInputEnabled) Settings.PREF_VOICE_MAX_DURATION_SECONDS else null,
    if (voiceInputEnabled) Settings.PREF_VOICE_AUTO_STOP_SILENCE else null,
    if (voiceInputEnabled && voiceAutoStop) Settings.PREF_VOICE_AUTO_STOP_SILENCE_SECONDS else null,
    if (voiceInputEnabled) Settings.PREF_VOICE_OFFLINE_RETRY else null,
    if (voiceInputEnabled) Settings.PREF_VOICE_ACTION_USAGE else null,
    )
}

fun createVoiceSettings(context: Context) = listOf(
    Setting(context, Settings.PREF_VOICE_INPUT_ENABLED, R.string.voice_input_enabled, R.string.voice_input_enabled_summary) { setting ->
        val ctx = LocalContext.current
        val prefs = ctx.prefs()
        // The consent copy has to match the provider that will actually run, not the cloud one.
        val consentProviderPref by rememberStringPreferenceState(Settings.PREF_AI_PROVIDER, Defaults.PREF_AI_PROVIDER)
        val consentProvider = AiProvider.fromPref(consentProviderPref)
        val permissionDeniedMessage = stringResource(R.string.voice_error_no_permission)
        val secureStorageMessage = stringResource(R.string.voice_error_secure_storage_unavailable)
        // rememberSaveable so the in-progress enable flow survives a rotation mid-dialog.
        var showRationale by rememberSaveable { mutableStateOf(false) }
        var showPrivacyDialog by rememberSaveable { mutableStateOf(false) }
        // Act on the grant result directly in the launcher callback. ActivityResult delivery survives
        // a rotation that recreates the activity while the system permission dialog is up; a separately
        // remembered callback lambda would be lost, silently dropping the enable.
        val permissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                prefs.edit { putBoolean(setting.key, true) }
            } else {
                Toast.makeText(ctx, permissionDeniedMessage, Toast.LENGTH_SHORT).show()
            }
        }

        fun enableAfterPrivacyConfirmation() {
            if (!SecretStore.isSecureStorageAvailable(ctx)) {
                Toast.makeText(ctx, secureStorageMessage, Toast.LENGTH_SHORT).show()
                return
            }
            if (PermissionsUtil.checkAllPermissionsGranted(ctx, Manifest.permission.RECORD_AUDIO)) {
                prefs.edit { putBoolean(setting.key, true) }
                return
            }
            showRationale = true
        }

        if (showPrivacyDialog) {
            ConfirmationDialog(
                onDismissRequest = { showPrivacyDialog = false },
                onConfirmed = {
                    showPrivacyDialog = false
                    enableAfterPrivacyConfirmation()
                },
                title = { Text(stringResource(R.string.voice_enable_privacy_title)) },
                content = { Text(stringResource(ConsentCopy.voiceEnable(consentProvider))) },
                confirmButtonText = stringResource(R.string.voice_enable_privacy_confirm),
                scrollContent = true,
            )
        }

        if (showRationale) {
            ConfirmationDialog(
                onDismissRequest = { showRationale = false },
                onConfirmed = {
                    showRationale = false
                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                },
                title = { Text(stringResource(R.string.voice_mic_rationale_title)) },
                content = { Text(stringResource(ConsentCopy.micRationale(consentProvider))) },
                confirmButtonText = stringResource(R.string.voice_mic_rationale_confirm),
            )
        }

        SwitchPreference(
            setting,
            Defaults.PREF_VOICE_INPUT_ENABLED,
            allowCheckedChange = { enabled ->
                if (!enabled) {
                    return@SwitchPreference true
                }
                if (!SecretStore.isSecureStorageAvailable(ctx)) {
                    Toast.makeText(ctx, secureStorageMessage, Toast.LENGTH_SHORT).show()
                    return@SwitchPreference false
                }
                showPrivacyDialog = true
                false
            }
        )
    },
    Setting(context, Settings.PREF_OPENROUTER_API_KEY, R.string.openrouter_api_key, R.string.openrouter_api_key_summary) {
        VoiceApiKeyPreference(it, AiProvider.OPENROUTER)
    },
    Setting(context, Settings.PREF_PAYPERQ_API_KEY, R.string.payperq_api_key, R.string.payperq_api_key_summary) {
        VoiceApiKeyPreference(it, AiProvider.PAYPERQ)
    },
    Setting(context, Settings.PREF_AI_PROVIDER, R.string.ai_provider) { setting ->
        val ctx = LocalContext.current
        val prefs = ctx.prefs()
        val items = listOf(
            ctx.getString(R.string.ai_provider_local) to AiProvider.LOCAL.prefValue,
            ctx.getString(R.string.ai_provider_openrouter) to AiProvider.OPENROUTER.prefValue,
            ctx.getString(R.string.ai_provider_payperq) to AiProvider.PAYPERQ.prefValue,
        )
        ListPreference(setting, items, Defaults.PREF_AI_PROVIDER) { value ->
            // Only swap a saved model that isn't valid for the new provider, so a deliberate
            // selection survives a re-pick of the same provider or a switch away and back.
            AiProvider.fromPref(value).resetUnsupportedModels(prefs)
        }
    },
    Setting(context, Settings.PREF_VOICE_ACTION_LOCAL_MODEL, R.string.voice_local_model) { setting ->
        VoiceLocalModelPreference(setting)
    },
    Setting(context, Settings.PREF_OPENROUTER_ZDR_ENABLED, R.string.openrouter_zdr_enabled, R.string.openrouter_zdr_enabled_summary) {
        SwitchPreference(it, Defaults.PREF_OPENROUTER_ZDR_ENABLED)
    },
    Setting(context, Settings.PREF_VOICE_MODEL, R.string.voice_model) { setting ->
        val providerPref by rememberStringPreferenceState(Settings.PREF_AI_PROVIDER, Defaults.PREF_AI_PROVIDER)
        val entries = when (AiProvider.fromPref(providerPref)) {
            AiProvider.OPENROUTER -> ModelCatalog.OPENROUTER_VOICE
            AiProvider.PAYPERQ -> ModelCatalog.PAYPERQ_VOICE
            // LOCAL hides the model picker via buildVoiceScreenItems; this branch is unreachable
            // in practice but keeps the when exhaustive.
            AiProvider.LOCAL -> emptyList()
        }
        ModelListPreference(setting, entries, Defaults.PREF_VOICE_MODEL)
    },
    Setting(context, Settings.PREF_VOICE_MODEL_CUSTOM, R.string.voice_model_custom, R.string.voice_model_custom_summary) {
        TextInputPreference(it, Defaults.PREF_VOICE_MODEL_CUSTOM, checkTextValid = ::isValidCustomModelSlug)
    },
    Setting(
        context,
        Settings.PREF_VOICE_TRADITIONAL_BUTTON_ENABLED,
        R.string.voice_traditional_button_enabled,
        R.string.voice_traditional_button_enabled_summary
    ) {
        SwitchPreference(it, Defaults.PREF_VOICE_TRADITIONAL_BUTTON_ENABLED) {
            KeyboardSwitcher.getInstance().setThemeNeedsReload()
        }
    },
    Setting(context, Settings.PREF_VOICE_STT_ENABLED, R.string.voice_stt_enabled, R.string.voice_stt_enabled_summary) {
        SwitchPreference(it, Defaults.PREF_VOICE_STT_ENABLED) {
            KeyboardSwitcher.getInstance().setThemeNeedsReload()
        }
    },
    Setting(context, Settings.PREF_VOICE_STT_MODEL, R.string.voice_stt_model) { setting ->
        ModelListPreference(setting, ModelCatalog.OPENROUTER_STT, Defaults.PREF_VOICE_STT_MODEL)
    },
    Setting(context, Settings.PREF_VOICE_STT_MODEL_CUSTOM, R.string.voice_stt_model_custom, R.string.voice_stt_model_custom_summary) {
        TextInputPreference(it, Defaults.PREF_VOICE_STT_MODEL_CUSTOM, checkTextValid = ::isValidCustomModelSlug)
    },
    Setting(
        context,
        Settings.PREF_VOICE_STT_PROMPT,
        R.string.voice_stt_prompt,
        R.string.voice_stt_prompt_summary
    ) {
        val prefs = LocalContext.current.prefs()
        TextInputPreference(
            setting = it,
            default = Defaults.PREF_VOICE_STT_PROMPT,
            singleLine = false,
            neutralButtonText = stringResource(R.string.button_default),
            onNeutral = { prefs.edit { remove(Settings.PREF_VOICE_STT_PROMPT) } },
            checkTextValid = { text -> text.isNotBlank() }
        )
    },
    Setting(
        context,
        Settings.PREF_VOICE_STT_DICTIONARY,
        R.string.voice_stt_dictionary,
        R.string.voice_stt_dictionary_summary
    ) {
        VoiceSttDictionaryPreference(it)
    },
    Setting(
        context,
        Settings.PREF_VOICE_STT_EXPECTED_LANGUAGES,
        R.string.voice_stt_expected_languages,
        R.string.voice_stt_expected_languages_summary
    ) {
        VoiceSttExpectedLanguagesPreference(it)
    },
    Setting(
        context,
        Settings.PREF_VOICE_TRANSCRIPTION_PROMPT,
        R.string.voice_transcription_prompt,
        R.string.voice_transcription_prompt_summary
    ) {
        val prefs = LocalContext.current.prefs()
        TextInputPreference(
            setting = it,
            default = Defaults.PREF_VOICE_TRANSCRIPTION_PROMPT,
            singleLine = false,
            neutralButtonText = stringResource(R.string.button_default),
            onNeutral = { prefs.edit { remove(Settings.PREF_VOICE_TRANSCRIPTION_PROMPT) } },
            checkTextValid = { text -> text.isNotBlank() }
        )
    },
    Setting(
        context,
        Settings.PREF_VOICE_TRANSCRIPTION_DICTIONARY,
        R.string.voice_transcription_dictionary,
        R.string.voice_transcription_dictionary_summary
    ) {
        VoiceDictionaryPreference(it)
    },
    Setting(
        context,
        Settings.PREF_VOICE_EXPECTED_LANGUAGES,
        R.string.voice_expected_languages,
        R.string.voice_expected_languages_summary
    ) {
        VoiceExpectedLanguagesPreference(it)
    },
    Setting(context, Settings.PREF_VOICE_ACTION_PROMPT_PRESET, R.string.voice_prompt_preset) {
        VoicePromptPresetPreference(it)
    },
    Setting(context, Settings.PREF_VOICE_ACTION_TEST_KEY, R.string.voice_validate_key) {
        VoiceTestKeyPreference(it)
    },
    Setting(context, Settings.PREF_VOICE_ACTION_USAGE, R.string.voice_usage_meter) {
        VoiceUsageMeterPreference(it)
    },
    Setting(context, Settings.PREF_VOICE_LANGUAGE_HINT, R.string.voice_language_hint, R.string.voice_language_hint_summary) {
        SwitchPreference(it, Defaults.PREF_VOICE_LANGUAGE_HINT)
    },
    Setting(context, Settings.PREF_VOICE_SPACE_HEURISTIC, R.string.voice_space_heuristic, R.string.voice_space_heuristic_summary) {
        SwitchPreference(it, Defaults.PREF_VOICE_SPACE_HEURISTIC)
    },
    Setting(context, Settings.PREF_VOICE_COPY_TO_CLIPBOARD, R.string.voice_copy_to_clipboard, R.string.voice_copy_to_clipboard_summary) {
        SwitchPreference(it, Defaults.PREF_VOICE_COPY_TO_CLIPBOARD)
    },
    Setting(context, Settings.PREF_VOICE_HAPTIC_FEEDBACK, R.string.voice_haptic_feedback, R.string.voice_haptic_feedback_summary) {
        SwitchPreference(it, Defaults.PREF_VOICE_HAPTIC_FEEDBACK)
    },
    Setting(
        context,
        Settings.PREF_VOICE_AUTO_POLISH_ENABLED,
        R.string.voice_auto_polish_enabled,
        R.string.voice_auto_polish_enabled_summary,
    ) {
        SwitchPreference(it, Defaults.PREF_VOICE_AUTO_POLISH_ENABLED)
    },
    Setting(context, Settings.PREF_VOICE_POLISH_LEVEL, R.string.voice_polish_level, R.string.voice_polish_level_summary) { setting ->
        val ctx = LocalContext.current
        // Mirror the PolishLevel enum order so the picker reads as a graded scale from
        // "do nothing" to "rewrite aggressively". Labels are translation-friendly resources.
        val items = listOf(
            ctx.getString(R.string.voice_polish_level_natural) to PolishLevel.NATURAL.prefValue,
            ctx.getString(R.string.voice_polish_level_light) to PolishLevel.LIGHT.prefValue,
            ctx.getString(R.string.voice_polish_level_fixed) to PolishLevel.FIXED.prefValue,
            ctx.getString(R.string.voice_polish_level_rephrased) to PolishLevel.REPHRASED.prefValue,
            ctx.getString(R.string.voice_polish_level_corrected) to PolishLevel.CORRECTED.prefValue,
            ctx.getString(R.string.voice_polish_level_polished) to PolishLevel.POLISHED.prefValue,
        )
        ListPreference(setting, items, Defaults.PREF_VOICE_POLISH_LEVEL)
    },
    Setting(context, Settings.PREF_VOICE_POLISH_MODEL, R.string.voice_polish_model) { setting ->
        val providerPref by rememberStringPreferenceState(Settings.PREF_AI_PROVIDER, Defaults.PREF_AI_PROVIDER)
        // Polish is a chat-completion call against text, so the text-fix catalog is the right
        // model list for both providers.
        val entries = when (AiProvider.fromPref(providerPref)) {
            AiProvider.OPENROUTER -> ModelCatalog.OPENROUTER_TEXT_FIX
            AiProvider.PAYPERQ -> ModelCatalog.PAYPERQ_TEXT_FIX
            AiProvider.LOCAL -> emptyList()
        }
        ModelListPreference(setting, entries, Defaults.PREF_VOICE_POLISH_MODEL)
    },
    Setting(
        context,
        Settings.PREF_VOICE_POLISH_MODEL_CUSTOM,
        R.string.voice_polish_model_custom,
        R.string.voice_polish_model_custom_summary,
    ) {
        TextInputPreference(it, Defaults.PREF_VOICE_POLISH_MODEL_CUSTOM, checkTextValid = ::isValidCustomModelSlug)
    },
    Setting(context, Settings.PREF_VOICE_MIC_SENSITIVITY, R.string.voice_mic_sensitivity, R.string.voice_mic_sensitivity_summary) { setting ->
        val ctx = LocalContext.current
        val items = listOf(
            ctx.getString(R.string.voice_mic_sensitivity_normal) to "normal",
            ctx.getString(R.string.voice_mic_sensitivity_high) to "high",
            ctx.getString(R.string.voice_mic_sensitivity_max) to "max",
        )
        ListPreference(setting, items, Defaults.PREF_VOICE_MIC_SENSITIVITY)
    },
    Setting(context, Settings.PREF_VOICE_MAX_DURATION_SECONDS, R.string.voice_max_duration, R.string.voice_max_duration_summary) { setting ->
        SliderPreference(
            name = setting.title,
            key = setting.key,
            default = Defaults.PREF_VOICE_MAX_DURATION_SECONDS,
            description = { stringResource(R.string.voice_max_duration_seconds, it) },
            range = 15f..300f,
        )
    },
    Setting(context, Settings.PREF_VOICE_AUTO_STOP_SILENCE, R.string.voice_auto_stop_silence, R.string.voice_auto_stop_silence_summary) {
        SwitchPreference(it, Defaults.PREF_VOICE_AUTO_STOP_SILENCE)
    },
    Setting(context, Settings.PREF_VOICE_AUTO_STOP_SILENCE_SECONDS, R.string.voice_auto_stop_silence_seconds) { setting ->
        SliderPreference(
            name = setting.title,
            key = setting.key,
            default = Defaults.PREF_VOICE_AUTO_STOP_SILENCE_SECONDS,
            description = { stringResource(R.string.voice_max_duration_seconds, it) },
            range = 1f..10f,
        )
    },
    Setting(context, Settings.PREF_VOICE_OFFLINE_RETRY, R.string.voice_offline_retry, R.string.voice_offline_retry_summary) {
        SwitchPreference(it, Defaults.PREF_VOICE_OFFLINE_RETRY)
    },
)

@Composable
private fun VoiceLocalModelPreference(setting: Setting) {
    val ctx = LocalContext.current
    val isReady = remember { ModelStorage.isReady(ctx, SttModelInfo.ParakeetTdt06b) }
    Preference(
        name = setting.title,
        description = if (isReady)
            stringResource(R.string.voice_local_model_ready)
        else
            stringResource(R.string.voice_local_model_not_downloaded),
        onClick = { SettingsDestination.navigateTo(SettingsDestination.LocalModels) },
    )
}

/**
 * Stores [key], or removes the stored key when [key] is empty. When the encrypted store does not
 * take it, this shows a toast and returns false. The old key can still be on disk then.
 */
internal fun saveApiKey(ctx: Context, provider: AiProvider, key: String): Boolean = try {
    SecretStore.setApiKey(ctx, provider.apiKeyPrefKey(), key)
    true
} catch (e: RuntimeException) {
    Log.w("VoiceScreen", "could not store the API key: ${e.javaClass.simpleName}")
    Toast.makeText(ctx, R.string.voice_error_secure_storage_unavailable, Toast.LENGTH_SHORT).show()
    false
}

/**
 * Asks for a new API key. The field starts empty even when a key is stored: nobody needs to see the
 * old key to replace it. OK stays off for an empty field, so a key is removed only with the button
 * for it, which calls [onSave] with an empty text.
 */
@Composable
internal fun ApiKeyDialog(
    title: String,
    hasStoredKey: Boolean,
    onDismissRequest: () -> Unit,
    onSave: (key: String) -> Unit,
) {
    TextInputDialog(
        onDismissRequest = onDismissRequest,
        onConfirmed = { onSave(it.trim()) },
        title = { Text(title) },
        description = if (hasStoredKey) {
            { Text(stringResource(R.string.voice_api_key_replace_hint)) }
        } else null,
        neutralButtonText = if (hasStoredKey) stringResource(R.string.voice_api_key_remove) else null,
        onNeutral = { onSave("") },
        singleLine = true,
        isPassword = true,
        checkTextValid = { SecretStore.isValidApiKey(it.trim()) },
    )
}

@Composable
private fun VoiceApiKeyPreference(setting: Setting, provider: AiProvider) {
    val ctx = LocalContext.current
    var showDialog by rememberSaveable { mutableStateOf(false) }
    var storedLength by remember {
        mutableIntStateOf(SecretStore.getApiKey(ctx, provider.apiKeyPrefKey(), provider.defaultApiKey()).length)
    }
    Preference(
        name = setting.title,
        onClick = {
            if (!SecretStore.isSecureStorageAvailable(ctx)) {
                Toast.makeText(ctx, R.string.voice_error_secure_storage_unavailable, Toast.LENGTH_SHORT).show()
                return@Preference
            }
            showDialog = true
        },
        // The length shows a cut paste without showing the key.
        description = if (storedLength > 0) {
            pluralStringResource(R.plurals.voice_api_key_saved, storedLength, storedLength)
        } else setting.description,
    )
    if (showDialog) {
        ApiKeyDialog(
            title = setting.title,
            hasStoredKey = storedLength > 0,
            onDismissRequest = { showDialog = false },
            onSave = { key -> if (saveApiKey(ctx, provider, key)) storedLength = key.length },
        )
    }
}

@Composable
private fun VoiceUsageMeterPreference(setting: Setting) {
    val ctx = LocalContext.current
    // Bump to force a recomposition after a reset; usage is otherwise read once when the row shows.
    var refresh by remember { mutableStateOf(0) }
    @Suppress("UNUSED_EXPRESSION") refresh // establish the recomposition dependency
    val requests = UsageTracker.sessionRequests
    val tokens = UsageTracker.sessionTokens
    val description = if (requests <= 0) {
        stringResource(R.string.voice_usage_meter_empty)
    } else {
        stringResource(
            R.string.voice_usage_meter_value,
            String.format(java.util.Locale.getDefault(), "%,d", tokens),
            requests,
        )
    }
    Preference(
        name = setting.title,
        description = description,
        onClick = {
            UsageTracker.reset()
            refresh++
            Toast.makeText(ctx, R.string.voice_usage_meter_reset, Toast.LENGTH_SHORT).show()
        },
    )
}

@Composable
private fun VoiceDictionaryPreference(setting: Setting) {
    val ctx = LocalContext.current
    val prefs = ctx.prefs()
    var showDialog by rememberSaveable { mutableStateOf(false) }
    val rawValue by rememberStringPreferenceState(
        Settings.PREF_VOICE_TRANSCRIPTION_DICTIONARY,
        Defaults.PREF_VOICE_TRANSCRIPTION_DICTIONARY
    )
    val displayValue = parseVoiceDictionaryTerms(rawValue).joinToString(", ")
    Preference(
        name = setting.title,
        description = displayValue.ifEmpty { setting.description },
        onClick = { showDialog = true },
    )
    if (showDialog) {
        TextInputDialog(
            onDismissRequest = { showDialog = false },
            onConfirmed = { value ->
                prefs.edit {
                    putString(
                        Settings.PREF_VOICE_TRANSCRIPTION_DICTIONARY,
                        parseVoiceDictionaryTerms(value).joinToString(", ")
                    )
                }
            },
            initialText = rawValue,
            title = { Text(setting.title) },
            description = { Text(setting.description ?: "") },
            singleLine = false,
            checkTextValid = { true },
        )
    }
}

@Composable
private fun VoiceSttDictionaryPreference(setting: Setting) {
    val ctx = LocalContext.current
    val prefs = ctx.prefs()
    var showDialog by rememberSaveable { mutableStateOf(false) }
    val rawValue by rememberStringPreferenceState(
        Settings.PREF_VOICE_STT_DICTIONARY,
        Defaults.PREF_VOICE_STT_DICTIONARY
    )
    val displayValue = parseVoiceDictionaryTerms(rawValue).joinToString(", ")
    Preference(
        name = setting.title,
        description = displayValue.ifEmpty { setting.description },
        onClick = { showDialog = true },
    )
    if (showDialog) {
        TextInputDialog(
            onDismissRequest = { showDialog = false },
            onConfirmed = { value ->
                prefs.edit {
                    putString(
                        Settings.PREF_VOICE_STT_DICTIONARY,
                        parseVoiceDictionaryTerms(value).joinToString(", ")
                    )
                }
            },
            initialText = rawValue,
            title = { Text(setting.title) },
            description = { Text(setting.description ?: "") },
            singleLine = false,
            checkTextValid = { true },
        )
    }
}

@Composable
private fun VoiceSttExpectedLanguagesPreference(setting: Setting) {
    val ctx = LocalContext.current
    val prefs = ctx.prefs()
    var showDialog by rememberSaveable { mutableStateOf(false) }
    val rawValue by rememberStringPreferenceState(
        Settings.PREF_VOICE_STT_EXPECTED_LANGUAGES,
        Defaults.PREF_VOICE_STT_EXPECTED_LANGUAGES
    )
    val displayValue = parseExpectedLanguages(rawValue).joinToString(", ")
    Preference(
        name = setting.title,
        description = displayValue.ifEmpty { setting.description },
        onClick = { showDialog = true },
    )
    if (showDialog) {
        TextInputDialog(
            onDismissRequest = { showDialog = false },
            onConfirmed = { value ->
                prefs.edit {
                    putString(
                        Settings.PREF_VOICE_STT_EXPECTED_LANGUAGES,
                        parseExpectedLanguages(value).joinToString(", ")
                    )
                }
            },
            initialText = rawValue,
            title = { Text(setting.title) },
            description = { Text(setting.description ?: "") },
            singleLine = false,
            checkTextValid = { true },
        )
    }
}

@Composable
private fun VoicePromptPresetPreference(setting: Setting) {
    val ctx = LocalContext.current
    val prefs = ctx.prefs()
    var showDialog by rememberSaveable { mutableStateOf(false) }
    var pendingPresetTextRes by rememberSaveable { mutableStateOf<Int?>(null) }
    Preference(name = setting.title, onClick = { showDialog = true })
    if (showDialog) {
        // Keep items as primitive Ints so LazyColumn's key is Saveable — wrapping them in a
        // local data class crashes the dialog on selection.
        val labelToText = mapOf(
            R.string.voice_prompt_preset_verbatim to R.string.voice_prompt_preset_verbatim_text,
            R.string.voice_prompt_preset_clean to R.string.voice_prompt_preset_clean_text,
            R.string.voice_prompt_preset_punctuated to R.string.voice_prompt_preset_punctuated_text,
            R.string.voice_prompt_preset_translate_en to R.string.voice_prompt_preset_translate_en_text,
        )
        ListPickerDialog(
            onDismissRequest = { showDialog = false },
            items = labelToText.keys.toList(),
            onItemSelected = { labelRes ->
                val textRes = labelToText[labelRes] ?: return@ListPickerDialog
                val newText = ctx.getString(textRes)
                val current = prefs.getString(
                    Settings.PREF_VOICE_TRANSCRIPTION_PROMPT,
                    Defaults.PREF_VOICE_TRANSCRIPTION_PROMPT
                ) ?: Defaults.PREF_VOICE_TRANSCRIPTION_PROMPT
                if (current.isBlank() || current == Defaults.PREF_VOICE_TRANSCRIPTION_PROMPT) {
                    prefs.edit {
                        putString(Settings.PREF_VOICE_TRANSCRIPTION_PROMPT, newText)
                    }
                } else {
                    pendingPresetTextRes = textRes
                }
                showDialog = false
            },
            title = { Text(ctx.getString(R.string.voice_prompt_preset)) },
            getItemName = { ctx.getString(it) },
        )
    }
    pendingPresetTextRes?.let { textRes ->
        ConfirmationDialog(
            onDismissRequest = { pendingPresetTextRes = null },
            onConfirmed = {
                prefs.edit {
                    putString(Settings.PREF_VOICE_TRANSCRIPTION_PROMPT, ctx.getString(textRes))
                }
                pendingPresetTextRes = null
            },
            title = { Text(stringResource(R.string.voice_prompt_preset_overwrite_title)) },
            content = { Text(stringResource(R.string.voice_prompt_preset_overwrite_message)) },
        )
    }
}

@Composable
private fun VoiceExpectedLanguagesPreference(setting: Setting) {
    val ctx = LocalContext.current
    val prefs = ctx.prefs()
    var showDialog by rememberSaveable { mutableStateOf(false) }
    val rawValue by rememberStringPreferenceState(
        Settings.PREF_VOICE_EXPECTED_LANGUAGES,
        Defaults.PREF_VOICE_EXPECTED_LANGUAGES
    )
    val displayValue = parseExpectedLanguages(rawValue).joinToString(", ")
    Preference(
        name = setting.title,
        description = displayValue.ifEmpty { setting.description },
        onClick = { showDialog = true },
    )
    if (showDialog) {
        TextInputDialog(
            onDismissRequest = { showDialog = false },
            onConfirmed = { value ->
                prefs.edit {
                    putString(
                        Settings.PREF_VOICE_EXPECTED_LANGUAGES,
                        parseExpectedLanguages(value).joinToString(", ")
                    )
                }
            },
            initialText = rawValue,
            title = { Text(setting.title) },
            description = { Text(setting.description ?: "") },
            singleLine = false,
            checkTextValid = { true },
        )
    }
}

@Composable
private fun VoiceTestKeyPreference(setting: Setting) {
    val ctx = LocalContext.current
    val prefs = ctx.prefs()
    val scope = rememberCoroutineScope()
    // Deliberately not rememberSaveable: the probe can't survive process death, so restoring
    // busy=true would leave the UI stuck. rememberCoroutineScope() cancels on dispose, which
    // is enough to abandon the in-flight request on navigation.
    var busy by remember { mutableStateOf(false) }
    Preference(
        name = setting.title,
        description = if (busy) stringResource(R.string.voice_test_key_testing) else null,
        onClick = {
            if (busy) return@Preference
            if (!SecretStore.isSecureStorageAvailable(ctx)) {
                Toast.makeText(ctx, R.string.voice_error_secure_storage_unavailable, Toast.LENGTH_SHORT).show()
                return@Preference
            }
            val provider = AiProvider.fromPref(prefs.getString(Settings.PREF_AI_PROVIDER, Defaults.PREF_AI_PROVIDER))
            val apiKey = SecretStore.getApiKey(ctx, provider.apiKeyPrefKey(), provider.defaultApiKey())
            if (apiKey.isBlank()) {
                Toast.makeText(ctx, R.string.voice_error_no_api_key, Toast.LENGTH_SHORT).show()
                return@Preference
            }
            val selectedModel = prefs.getString(Settings.PREF_VOICE_MODEL, Defaults.PREF_VOICE_MODEL) ?: Defaults.PREF_VOICE_MODEL
            val customModel = prefs.getString(Settings.PREF_VOICE_MODEL_CUSTOM, Defaults.PREF_VOICE_MODEL_CUSTOM) ?: ""
            val model = resolveVoiceModel(selectedModel, customModel)
            if (model == null) {
                Toast.makeText(ctx, R.string.voice_error_no_model, Toast.LENGTH_SHORT).show()
                return@Preference
            }
            val useZdr = provider == AiProvider.OPENROUTER &&
                prefs.getBoolean(Settings.PREF_OPENROUTER_ZDR_ENABLED, Defaults.PREF_OPENROUTER_ZDR_ENABLED)
            busy = true
            scope.launch {
                val result = withContext(Dispatchers.IO) { probeApiKey(provider, apiKey, model, useZdr) }
                Toast.makeText(ctx, result.messageResId, Toast.LENGTH_SHORT).show()
                busy = false
            }
        }
    )
}

/**
 * The connection is opened and filled in inside the `try` of each probe: the HTTP stack checks the
 * header values, and nothing catches an exception that leaves a probe.
 */
private fun probeConnection(
    open: (String) -> HttpURLConnection,
    url: String,
    apiKey: String,
    provider: AiProvider = AiProvider.OPENROUTER,
): HttpURLConnection = open(url).apply {
    requestMethod = "GET"
    setRequestProperty("Authorization", "Bearer $apiKey")
    if (provider == AiProvider.OPENROUTER) OpenRouterClient.applyOpenRouterAttributionHeaders(this)
    connectTimeout = OpenRouterClient.DEFAULT_CONNECT_TIMEOUT_MS
    readTimeout = 10_000
}

internal fun probeApiKey(
    provider: AiProvider,
    apiKey: String,
    model: String,
    useZdr: Boolean,
    open: (String) -> HttpURLConnection = ::openHttpConnection,
): ApiKeyProbeOutcome {
    if (provider == AiProvider.PAYPERQ) return probePayPerQApiKey(apiKey, model, open)
    var conn: HttpURLConnection? = null
    return try {
        conn = probeConnection(open, OpenRouterClient.KEY_ENDPOINT, apiKey)
        // A 404 on the key endpoint is not a bad model id, so map it like any other odd status.
        val code = conn.responseCode
        if (code == 200) probeModel(apiKey, model, useZdr, open)
        else ApiKeyProbe.forStatus(code)?.takeUnless { it == ApiKeyProbeOutcome.INVALID_MODEL }
            ?: ApiKeyProbeOutcome.PROVIDER_ERROR
    } catch (e: Exception) {
        logProbeFailure("API key probe failed", e)
        ApiKeyProbe.forException(e)
    } finally {
        conn?.disconnect()
    }
}

private fun probePayPerQApiKey(
    apiKey: String,
    model: String,
    open: (String) -> HttpURLConnection,
): ApiKeyProbeOutcome {
    if (model.isBlank()) return ApiKeyProbeOutcome.INVALID_MODEL
    var conn: HttpURLConnection? = null
    return try {
        conn = probeConnection(open, OpenRouterClient.PAYPERQ_AUDIO_MODELS_ENDPOINT, apiKey, AiProvider.PAYPERQ)
        // This is the model-listing endpoint, so a 404 here is a routing problem, not a bad model
        // id; only the per-model endpoint below can tell those apart.
        val code = conn.responseCode
        if (code == 200) ApiKeyProbeOutcome.OK
        else ApiKeyProbe.forStatus(code)?.takeUnless { it == ApiKeyProbeOutcome.INVALID_MODEL }
            ?: ApiKeyProbeOutcome.PROVIDER_ERROR
    } catch (e: Exception) {
        logProbeFailure("PayPerQ API key probe failed", e)
        ApiKeyProbe.forException(e)
    } finally {
        conn?.disconnect()
    }
}

private fun probeModel(
    apiKey: String,
    model: String,
    useZdr: Boolean,
    open: (String) -> HttpURLConnection,
): ApiKeyProbeOutcome {
    val parts = model.trim().split("/", limit = 2)
    if (parts.size != 2 || parts.any { it.isBlank() }) {
        return ApiKeyProbeOutcome.INVALID_MODEL
    }
    val author = URLEncoder.encode(parts[0], StandardCharsets.UTF_8.name())
    val slug = URLEncoder.encode(parts[1], StandardCharsets.UTF_8.name())
    var conn: HttpURLConnection? = null
    return try {
        conn = probeConnection(open, OpenRouterClient.modelEndpointUrl(author, slug), apiKey)
        val outcome = ApiKeyProbe.forStatus(conn.responseCode)
        when {
            outcome != null -> outcome
            useZdr -> ApiKeyProbe.withZdr(probeZdrModelSupport(apiKey, model, open))
            else -> ApiKeyProbeOutcome.OK
        }
    } catch (e: Exception) {
        logProbeFailure("Model probe failed", e)
        ApiKeyProbe.forException(e)
    } finally {
        conn?.disconnect()
    }
}

private fun probeZdrModelSupport(
    apiKey: String,
    model: String,
    open: (String) -> HttpURLConnection,
): ZdrSupport {
    // The catalog is the authoritative source for known slugs — its `zdr` flags are verified
    // against OpenRouter's ZDR endpoint list, and they're what the request path actually keys
    // off when deciding to send `provider.zdr: true`. Hitting `/endpoints/zdr` here used to
    // false-negative for every `~author/...-latest` alias because OpenRouter returns canonical
    // model IDs without the leading tilde, so the exact-string match never landed.
    if (ModelCatalog.openRouterSupportsZdr(model)) return ZdrSupport.SUPPORTED
    var conn: HttpURLConnection? = null
    return try {
        conn = probeConnection(open, OpenRouterClient.ZDR_ENDPOINT, apiKey)
        // Fail closed. Every branch below used to answer "supported", so a user with zero data
        // retention switched on was told the guarantee held whenever the check itself had failed.
        if (conn.responseCode != 200) return ZdrSupport.UNKNOWN
        val body = readProbeResponseCapped(conn.inputStream)
        val endpoints = JSONObject(body).optJSONArray("data") ?: return ZdrSupport.UNKNOWN
        // Belt-and-suspenders for custom slugs: also accept a match against the tilde-stripped
        // form, since the user can paste either shape into the Custom Model ID field.
        val tildeStripped = model.removePrefix("~")
        for (i in 0 until endpoints.length()) {
            val id = endpoints.optJSONObject(i)?.optString("model_id") ?: continue
            if (id == model || id == tildeStripped) return ZdrSupport.SUPPORTED
        }
        ZdrSupport.UNSUPPORTED
    } catch (e: Exception) {
        logProbeFailure("ZDR endpoint probe failed", e)
        ZdrSupport.UNKNOWN
    } finally {
        conn?.disconnect()
    }
}

/**
 * Only the class of [e]: the HTTP stack quotes the full `Authorization` value in some of its
 * messages, and this log can be exported from the About screen.
 */
private fun logProbeFailure(what: String, e: Exception) = Log.w(PROBE_TAG, "$what: ${e.javaClass.name}")

private fun readProbeResponseCapped(input: java.io.InputStream): String {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    var total = 0
    input.use { stream ->
        while (true) {
            val read = stream.read(buffer)
            if (read == -1) break
            total += read
            if (total > MAX_PROBE_RESPONSE_BYTES) throw IllegalArgumentException("Probe response too large")
            out.write(buffer, 0, read)
        }
    }
    return out.toString(Charsets.UTF_8.name())
}

private const val MAX_PROBE_RESPONSE_BYTES = 512 * 1024
private const val PROBE_TAG = "VoiceKeyProbe"

@Preview
@Composable
private fun Preview() {
    initPreview(LocalContext.current)
    Theme(previewDark) {
        Surface {
            VoiceScreen { }
        }
    }
}
