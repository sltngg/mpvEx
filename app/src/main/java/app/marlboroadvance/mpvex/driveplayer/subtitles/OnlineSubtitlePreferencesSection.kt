package app.marlboroadvance.mpvex.driveplayer.subtitles

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import app.marlboroadvance.mpvex.preferences.SubtitlesPreferences
import app.marlboroadvance.mpvex.preferences.preference.Preference
import app.marlboroadvance.mpvex.preferences.preference.collectAsState
import app.marlboroadvance.mpvex.ui.preferences.PreferenceCard
import app.marlboroadvance.mpvex.ui.preferences.PreferenceDivider
import app.marlboroadvance.mpvex.ui.preferences.PreferenceSectionHeader
import me.zhanghai.compose.preference.TextFieldPreference

/** Fork: bagian "Subtitle online" di layar pengaturan subtitle. */
fun LazyListScope.onlineSubtitleSection(preferences: SubtitlesPreferences) {
  item { PreferenceSectionHeader(title = "Subtitle online") }
  item {
    PreferenceCard {
      OnlinePref("API key OpenSubtitles", preferences.openSubtitlesApiKey, secret = true,
        hint = "Dari opensubtitles.com/consumers")
      PreferenceDivider()
      OnlinePref("Username OpenSubtitles (opsional)", preferences.openSubtitlesUsername,
        hint = "Dengan login, kuota unduhan harian lebih besar")
      PreferenceDivider()
      OnlinePref("Password OpenSubtitles (opsional)", preferences.openSubtitlesPassword, secret = true,
        hint = "Disimpan lokal di perangkat")
      PreferenceDivider()
      OnlinePref("API key SubDL", preferences.subdlApiKey, secret = true,
        hint = "Dari subdl.com/panel/api")
      PreferenceDivider()
      OnlinePref("API key SubSource", preferences.subsourceApiKey, secret = true,
        hint = "Dari tab API di akun subsource.net")
      PreferenceDivider()
      OnlinePref("Bahasa default", preferences.onlineSubLanguages,
        hint = "Kode dipisah koma, contoh: id,en")
    }
  }
}

@Composable
private fun OnlinePref(
  title: String,
  pref: Preference<String>,
  secret: Boolean = false,
  hint: String,
) {
  val value by pref.collectAsState()
  TextFieldPreference(
    value = value,
    onValueChange = pref::set,
    textToValue = { it.trim() },
    title = { Text(title) },
    summary = {
      val shown =
        when {
          value.isBlank() -> hint
          secret -> "•".repeat(minOf(value.length, 12))
          else -> value
        }
      Text(shown, color = MaterialTheme.colorScheme.outline)
    },
    textField = { v, onChange, _ ->
      Column {
        Text(hint)
        TextField(
          value = v,
          onValueChange = onChange,
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
          visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        )
      }
    },
  )
}
