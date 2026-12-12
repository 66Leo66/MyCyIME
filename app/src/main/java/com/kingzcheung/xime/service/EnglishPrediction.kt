package com.kingzcheung.xime.service

import android.content.Context
import com.kingzcheung.xime.settings.SettingsPreferences

/** 英文联想键临时关闭全部英文建议，不改动各项设置，也不受中文联想开关影响。 */
internal object EnglishPrediction {
    fun isEnabled(context: Context): Boolean = SettingsPreferences.isEnglishPredictionEnabled(context)

    fun completionEnabled(context: Context): Boolean =
        isEnabled(context) && SettingsPreferences.isDirectWordCompletionEnabled(context)
}
