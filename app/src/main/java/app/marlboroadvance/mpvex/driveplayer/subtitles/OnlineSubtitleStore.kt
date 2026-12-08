package app.marlboroadvance.mpvex.driveplayer.subtitles

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import app.marlboroadvance.mpvex.utils.media.ChecksumUtils
import java.io.File

/**
 * Fork: menyimpan subtitle hasil unduhan.
 *
 * Tujuan: folder simpan subtitle di pengaturan (SAF) bila diisi, subfolder bernama CRC32 judul media
 * (sama dengan yang dipindai ulang oleh PlayerViewModel.scanLocalSubtitles). Bila tidak diisi,
 * disimpan di penyimpanan app: files/online_subs/<CRC32>/.
 */
object OnlineSubtitleStore {
  private const val APP_DIR = "online_subs"

  fun appDir(context: Context, mediaTitle: String): File =
    File(File(context.getExternalFilesDir(null) ?: context.filesDir, APP_DIR), ChecksumUtils.getCRC32(mediaTitle))

  fun sanitize(name: String): String {
    val cleaned = name.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").trim().trim('.')
    return cleaned.ifBlank { "subtitle.srt" }
  }

  /** Tambah kode bahasa sebelum ekstensi supaya beberapa bahasa untuk video yang sama tidak saling timpa. */
  fun fileNameWithLang(name: String, lang: String): String {
    val base = sanitize(name)
    val dot = base.lastIndexOf('.')
    val stem = if (dot > 0) base.substring(0, dot) else base
    val ext = if (dot > 0) base.substring(dot) else ".srt"
    val tag = lang.lowercase().filter { it.isLetterOrDigit() || it == '-' }
    return if (tag.isNotEmpty() && !stem.lowercase().endsWith(".$tag")) "$stem.$tag$ext" else "$stem$ext"
  }

  fun save(
    context: Context,
    saveFolderUri: String,
    mediaTitle: String,
    fileName: String,
    bytes: ByteArray,
  ): Uri {
    if (saveFolderUri.isNotBlank()) {
      val parent = DocumentFile.fromTreeUri(context, Uri.parse(saveFolderUri))
      if (parent != null && parent.canWrite()) {
        val folderName = ChecksumUtils.getCRC32(mediaTitle)
        val dir =
          parent.findFile(folderName)?.takeIf { it.isDirectory }
            ?: parent.createDirectory(folderName)
        if (dir != null) {
          dir.findFile(fileName)?.delete()
          val ext = fileName.substringAfterLast('.', "").lowercase()
          val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
          val doc = dir.createFile(mime, fileName)
          if (doc != null) {
            context.contentResolver.openOutputStream(doc.uri, "wt")?.use { it.write(bytes) }
            return doc.uri
          }
        }
      }
      // Folder simpan tidak bisa ditulis: lanjut ke penyimpanan app.
    }
    val dir = appDir(context, mediaTitle).apply { mkdirs() }
    val file = File(dir, fileName)
    file.writeBytes(bytes)
    return Uri.fromFile(file)
  }
}
