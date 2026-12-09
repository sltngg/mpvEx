package app.marlboroadvance.mpvex.driveplayer.subtitles

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.marlboroadvance.mpvex.preferences.SubtitlesPreferences
import app.marlboroadvance.mpvex.utils.media.MediaInfoParser
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * Fork: dialog cari subtitle online (OpenSubtitles / SubDL / SubSource) dari dalam player.
 * Hasil diunduh, disimpan, lalu langsung ditambahkan & dipilih di mpv lewat [onSubtitleReady].
 */
@Composable
fun OnlineSubtitleDialog(
  mediaTitle: String,
  onSubtitleReady: (Uri) -> Unit,
  onDismiss: () -> Unit,
) {
  val context = LocalContext.current
  val prefs: SubtitlesPreferences = koinInject()
  val scope = rememberCoroutineScope()

  val parsed = remember(mediaTitle) { runCatching { MediaInfoParser.parse(mediaTitle) }.getOrNull() }
  var query by remember { mutableStateOf(parsed?.title?.ifBlank { null } ?: mediaTitle.substringBeforeLast('.')) }
  var languages by remember { mutableStateOf(prefs.onlineSubLanguages.get()) }
  var useOs by remember { mutableStateOf(true) }
  var useSubdl by remember { mutableStateOf(true) }
  var useSubsource by remember { mutableStateOf(true) }
  val season = parsed?.season?.takeIf { parsed.type == "tv" }
  val episode = parsed?.episode?.takeIf { parsed.type == "tv" }

  val results = remember { mutableStateListOf<OnlineSubtitle>() }
  var loading by remember { mutableStateOf(false) }
  var downloadingRef by remember { mutableStateOf<String?>(null) }
  var message by remember { mutableStateOf<String?>(null) }

  fun config() =
    OnlineSubtitleConfig(
      openSubtitlesApiKey = prefs.openSubtitlesApiKey.get().trim(),
      openSubtitlesUsername = prefs.openSubtitlesUsername.get().trim(),
      openSubtitlesPassword = prefs.openSubtitlesPassword.get(),
      subdlApiKey = prefs.subdlApiKey.get().trim(),
      subsourceApiKey = prefs.subsourceApiKey.get().trim(),
    )

  fun doSearch() {
    if (loading || query.isBlank()) return
    prefs.onlineSubLanguages.set(languages)
    loading = true
    message = null
    results.clear()
    scope.launch {
      val cfg = config()
      val errors = mutableListOf<String>()
      val all = mutableListOf<OnlineSubtitle>()
      val providers =
        buildList {
          if (useOs) add(SubtitleProvider.OpenSubtitles)
          if (useSubdl) add(SubtitleProvider.SubDL)
          if (useSubsource) add(SubtitleProvider.SubSource)
        }
      for (p in providers) {
        runCatching { OnlineSubtitleClient.search(p, cfg, query.trim(), languages, season, episode) }
          .onSuccess { all += it }
          .onFailure { errors += "${p.label}: ${it.message ?: "gagal"}" }
      }
      results.addAll(all)
      message =
        when {
          errors.isNotEmpty() && all.isEmpty() -> errors.joinToString("\n")
          all.isEmpty() -> "Tidak ada hasil."
          errors.isNotEmpty() -> errors.joinToString("\n")
          else -> null
        }
      loading = false
    }
  }

  fun pick(sub: OnlineSubtitle) {
    if (downloadingRef != null) return
    downloadingRef = sub.ref
    scope.launch {
      runCatching {
        val dl = OnlineSubtitleClient.download(sub, config(), episode ?: sub.episode)
        val name = OnlineSubtitleStore.fileNameWithLang(dl.fileName, sub.language)
        val uri =
          OnlineSubtitleStore.save(
            context,
            prefs.subtitleSaveFolder.get(),
            mediaTitle,
            name,
            dl.bytes,
          )
        onSubtitleReady(uri)
      }.onSuccess {
        onDismiss()
      }.onFailure {
        Toast.makeText(context, it.message ?: "Gagal mengunduh subtitle", Toast.LENGTH_LONG).show()
      }
      downloadingRef = null
    }
  }

  Dialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false),
  ) {
    Surface(
      modifier = Modifier.fillMaxWidth(0.94f).heightIn(max = 560.dp),
      shape = MaterialTheme.shapes.extraLarge,
      tonalElevation = 6.dp,
    ) {
      Column(Modifier.padding(16.dp)) {
        Text("Cari subtitle online", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.size(8.dp))
        OutlinedTextField(
          value = query,
          onValueChange = { query = it },
          label = { Text("Judul") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
          keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
          keyboardActions = KeyboardActions(onSearch = { doSearch() }),
          trailingIcon = {
            IconButton(onClick = { doSearch() }) { Icon(Icons.Default.Search, contentDescription = "Cari") }
          },
        )
        Spacer(Modifier.size(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          OutlinedTextField(
            value = languages,
            onValueChange = { languages = it },
            label = { Text("Bahasa (id,en)") },
            singleLine = true,
            modifier = Modifier.weight(1f),
          )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 4.dp)) {
          FilterChip(selected = useOs, onClick = { useOs = !useOs }, label = { Text("OpenSubtitles") })
          FilterChip(selected = useSubdl, onClick = { useSubdl = !useSubdl }, label = { Text("SubDL") })
          FilterChip(selected = useSubsource, onClick = { useSubsource = !useSubsource }, label = { Text("SubSource") })
        }
        if (season != null && episode != null) {
          Text(
            "Terdeteksi S%02dE%02d".format(season, episode),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.outline,
          )
        }
        message?.let {
          Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        if (loading) {
          Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.Center) {
            CircularProgressIndicator()
          }
        }
        LazyColumn(Modifier.weight(1f, fill = false)) {
          items(results, key = { it.provider.name + it.ref }) { sub ->
            Column(
              Modifier
                .fillMaxWidth()
                .clickable(enabled = downloadingRef == null) { pick(sub) }
                .padding(vertical = 8.dp),
            ) {
              Text(
                sub.title,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.Medium,
              )
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                  "${sub.provider.label} · ${sub.language}",
                  style = MaterialTheme.typography.labelMedium,
                  color = MaterialTheme.colorScheme.primary,
                )
                if (sub.info.isNotBlank()) {
                  Text(
                    sub.info,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.outline,
                  )
                }
                if (downloadingRef == sub.ref) {
                  CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                }
              }
            }
            HorizontalDivider()
          }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
          TextButton(onClick = onDismiss) { Text("Tutup") }
        }
      }
    }
  }
}
