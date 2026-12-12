package com.kingzcheung.xime.service

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.kingzcheung.xime.association.AssociationManager
import com.kingzcheung.xime.settings.PersonalDictManager
import com.kingzcheung.xime.settings.SettingsPreferences
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class IndependentWordSuggestionsTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val prefs get() = SettingsPreferences.getPrefsPublic(app)

    @After fun release() {
        AssociationManager.release()
    }

    @Test fun keyboardToggleKeepsIndependentCompletionAndChinesePreferences() = runBlocking<Unit> {
        prefs.edit().clear().commit()
        SettingsPreferences.setSmartPredictionEnabled(app, false)
        SettingsPreferences.setDirectWordCompletionEnabled(app, true)
        prefs.edit().putBoolean(EnglishNextWords.PREF_KEY, true).commit()
        assertTrue(EnglishPrediction.completionEnabled(app))
        SettingsPreferences.setEnglishPredictionEnabled(app, false)
        assertFalse(EnglishPrediction.completionEnabled(app))
        assertTrue(PredictionManager(app, this, {}).getEnglishAssociations("hel").isEmpty())
        assertTrue(SettingsPreferences.isDirectWordCompletionEnabled(app))
        assertTrue(EnglishNextWords.isEnabled(app))
        SettingsPreferences.setEnglishPredictionEnabled(app, true)
        assertTrue(EnglishPrediction.completionEnabled(app))
        assertFalse(SettingsPreferences.isSmartPredictionEnabled(app))
        SettingsPreferences.setDirectWordCompletionEnabled(app, false)
        assertFalse(EnglishPrediction.completionEnabled(app))
        assertTrue(EnglishPrediction.isEnabled(app))
    }

    @Test fun inheritsLegacyChoicesUntilEachSettingChanges() {
        for (old in listOf(null, false, true)) {
            prefs.edit().clear().commit()
            old?.let { prefs.edit().putBoolean(SettingsPreferences.KEY_SMART_PREDICTION_ENABLED, it).commit() }
            val initial = old ?: true
            assertEquals(initial, SettingsPreferences.isSmartPredictionEnabled(app))
            assertEquals(initial, SettingsPreferences.isDirectWordCompletionEnabled(app))
            SettingsPreferences.setSmartPredictionEnabled(app, !initial)
            assertEquals(initial, SettingsPreferences.isDirectWordCompletionEnabled(app))
            SettingsPreferences.setDirectWordCompletionEnabled(app, !initial)
            SettingsPreferences.setSmartPredictionEnabled(app, initial)
            assertEquals(!initial, SettingsPreferences.isDirectWordCompletionEnabled(app))
            assertEquals(old != null, prefs.contains(SettingsPreferences.KEY_SMART_PREDICTION_ENABLED))
        }
        prefs.edit().clear().putBoolean("english_completion_enabled", false).commit()
        assertTrue(SettingsPreferences.isSmartPredictionEnabled(app))
        assertFalse(SettingsPreferences.isDirectWordCompletionEnabled(app))
    }

    @Test fun chinesePrefixNextAndExactPhraseEachFollowTheirOwnSwitch() = runBlocking<Unit> {
        val phrase = PersonalDictManager.getCustomPhraseFile(app)
        phrase.parentFile!!.mkdirs()
        phrase.writeText("测试Alpha2\thel\t9\n")
        val manager = PredictionManager(app, this, {})
        val both = listOf(false, true)
        for (chinese in both) for (prefix in both) for (next in both) for (shortcut in both) {
            SettingsPreferences.setSmartPredictionEnabled(app, chinese)
            SettingsPreferences.setDirectWordCompletionEnabled(app, prefix)
            prefs.edit().putBoolean(EnglishNextWords.PREF_KEY, next).commit()
            EnglishPhrases.setEnabled(app, shortcut)
            AssociationManager.release()
            val letterCandidates = manager.getEnglishAssociations("hel", 20)
            assertEquals(prefix, "hello" in letterCandidates)
            assertEquals(shortcut, letterCandidates.firstOrNull() == "测试Alpha2")
            assertEquals(chinese, manager.getChineseAssociations("明天", 5).isNotEmpty())
            val following = if (EnglishNextWords.isEnabled(app)) EnglishNextWords.predict(app, "thank") else emptyList()
            assertEquals(next, following.firstOrNull() == "you")
        }
    }
}
