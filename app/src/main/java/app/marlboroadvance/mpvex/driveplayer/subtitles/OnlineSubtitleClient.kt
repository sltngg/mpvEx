package app.marlboroadvance.mpvex.driveplayer.subtitles

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/** Fork: pencarian dan unduh subtitle dari OpenSubtitles (REST v1), SubDL, dan SubSource (API v1). */
enum class SubtitleProvider(val label: String) {
  OpenSubtitles("OpenSubtitles"),
  SubDL("SubDL"),
  SubSource("SubSource"),
}

data class OnlineSubtitle(
  val provider: SubtitleProvider,
  /** Nama rilis / nama file yang ditampilkan. */
  val title: String,
  val language: String,
  /** OpenSubtitles: file_id. SubDL: path/URL zip. SubSource: subtitleId. */
  val ref: String,
  /** Info tambahan satu baris (jumlah unduhan, penulis, dll). */
  val info: String = "",
  val season: Int? = null,
  val episode: Int? = null,
)

data class OnlineSubtitleConfig(
  val openSubtitlesApiKey: String,
  val openSubtitlesUsername: String,
  val openSubtitlesPassword: String,
  val subdlApiKey: String,
  val subsourceApiKey: String,
)

data class DownloadedSubtitle(
  val fileName: String,
  val bytes: ByteArray,
)

class OnlineSubtitleException(message: String) : Exception(message)

object OnlineSubtitleClient {
  private const val OS_BASE = "https://api.opensubtitles.com/api/v1"
  private const val SUBDL_API = "https://api.subdl.com/api/v1/subtitles"
  private const val SUBDL_DL = "https://dl.subdl.com"
  private const val SUBSOURCE_API = "https://api.subsource.net/api/v1"
  private const val USER_AGENT = "DrivePlayerMPV v1.0"
  private val JSON = "application/json".toMediaType()
  private val SUB_EXT = setOf("srt", "ass", "ssa", "vtt", "sub")

  private val client =
    OkHttpClient.Builder()
      .connectTimeout(15, TimeUnit.SECONDS)
      .readTimeout(30, TimeUnit.SECONDS)
      .build()

  // SubSource: unduhan bisa di-redirect ke host lain, jangan ikut kirim X-API-Key ke sana.
  private val noRedirectClient = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

  // Token login OpenSubtitles disimpan di memori selama proses hidup.
  private var osToken: String? = null
  private var osTokenKey: String? = null
  private var osApiBase: String = OS_BASE

  private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

  private fun execute(request: Request): String =
    client.newCall(request).execute().use { r ->
      val body = r.body.string()
      if (!r.isSuccessful) {
        val msg =
          runCatching { JSONObject(body).optString("message") }.getOrNull().orEmpty()
        throw OnlineSubtitleException(
          when (r.code) {
            401 -> "API key / login ditolak (401). Cek pengaturan. $msg"
            403 -> "Akses ditolak (403). $msg"
            406 -> "Kuota unduhan habis (406). $msg"
            429 -> "Terlalu banyak permintaan (429), coba lagi nanti."
            else -> "Gagal (HTTP ${r.code}). $msg"
          }.trim(),
        )
      }
      body
    }

  // ---------------------------------------------------------------- search

  suspend fun search(
    provider: SubtitleProvider,
    config: OnlineSubtitleConfig,
    query: String,
    languages: String,
    season: Int?,
    episode: Int?,
  ): List<OnlineSubtitle> =
    withContext(Dispatchers.IO) {
      when (provider) {
        SubtitleProvider.OpenSubtitles -> searchOpenSubtitles(config, query, languages, season, episode)
        SubtitleProvider.SubDL -> searchSubDl(config, query, languages, season, episode)
        SubtitleProvider.SubSource -> searchSubSource(config, query, languages, season, episode)
      }
    }

  private fun searchOpenSubtitles(
    config: OnlineSubtitleConfig,
    query: String,
    languages: String,
    season: Int?,
    episode: Int?,
  ): List<OnlineSubtitle> {
    if (config.openSubtitlesApiKey.isBlank()) {
      throw OnlineSubtitleException("API key OpenSubtitles belum diisi (Pengaturan > Subtitle).")
    }
    val langs =
      languages.split(',', ' ').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        .distinct().sorted().joinToString(",")
    // Parameter harus urut alfabet & huruf kecil agar tidak di-redirect oleh API.
    val params = sortedMapOf<String, String>("query" to query.lowercase())
    if (langs.isNotEmpty()) params["languages"] = langs
    if (season != null && episode != null) {
      params["season_number"] = season.toString()
      params["episode_number"] = episode.toString()
    }
    val qs = params.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
    val req =
      Request.Builder()
        .url("$OS_BASE/subtitles?$qs")
        .header("Api-Key", config.openSubtitlesApiKey)
        .header("User-Agent", USER_AGENT)
        .header("Accept", "application/json")
        .build()
    val data = JSONObject(execute(req)).optJSONArray("data") ?: return emptyList()
    val out = mutableListOf<OnlineSubtitle>()
    for (i in 0 until data.length()) {
      val attr = data.getJSONObject(i).optJSONObject("attributes") ?: continue
      val file = attr.optJSONArray("files")?.optJSONObject(0) ?: continue
      val fileId = file.optLong("file_id", -1L)
      if (fileId < 0) continue
      val fd = attr.optJSONObject("feature_details")
      val title =
        attr.optString("release").ifBlank { file.optString("file_name") }
          .ifBlank { fd?.optString("title").orEmpty() }
      val downloads = attr.optInt("download_count", 0)
      val flags = buildList {
        if (attr.optBoolean("hearing_impaired", false)) add("HI")
        if (attr.optBoolean("ai_translated", false)) add("AI")
        if (attr.optBoolean("machine_translated", false)) add("MT")
      }
      out +=
        OnlineSubtitle(
          provider = SubtitleProvider.OpenSubtitles,
          title = title,
          language = attr.optString("language").uppercase(),
          ref = fileId.toString(),
          info = (listOf("$downloads unduhan") + flags).joinToString(" · "),
          season = fd?.optInt("season_number", 0)?.takeIf { it > 0 },
          episode = fd?.optInt("episode_number", 0)?.takeIf { it > 0 },
        )
    }
    return out.sortedByDescending { it.info.substringBefore(' ').toIntOrNull() ?: 0 }
  }

  private fun searchSubDl(
    config: OnlineSubtitleConfig,
    query: String,
    languages: String,
    season: Int?,
    episode: Int?,
  ): List<OnlineSubtitle> {
    if (config.subdlApiKey.isBlank()) {
      throw OnlineSubtitleException("API key SubDL belum diisi (Pengaturan > Subtitle).")
    }
    val langs =
      languages.split(',', ' ').map { it.trim().uppercase() }.filter { it.isNotEmpty() }
        .distinct().joinToString(",")
    val sb = StringBuilder("$SUBDL_API?api_key=${enc(config.subdlApiKey)}&film_name=${enc(query)}")
    if (langs.isNotEmpty()) sb.append("&languages=${enc(langs)}")
    if (season != null && episode != null) {
      sb.append("&type=tv&season_number=$season&episode_number=$episode")
    }
    sb.append("&subs_per_page=30")
    val req =
      Request.Builder().url(sb.toString()).header("Accept", "application/json").build()
    val root = JSONObject(execute(req))
    if (root.has("status") && !root.optBoolean("status", true)) {
      throw OnlineSubtitleException(root.optString("error").ifBlank { "SubDL: pencarian gagal." })
    }
    val arr = root.optJSONArray("subtitles") ?: return emptyList()
    val out = mutableListOf<OnlineSubtitle>()
    for (i in 0 until arr.length()) {
      val o = arr.getJSONObject(i)
      val url = o.optString("url")
      if (url.isBlank()) continue
      val author = o.optString("author")
      out +=
        OnlineSubtitle(
          provider = SubtitleProvider.SubDL,
          title = o.optString("release_name").ifBlank { o.optString("name") },
          language =
            o.optString("lang").ifBlank { o.optString("language") }.uppercase(),
          ref = url,
          info = if (author.isNotBlank()) "oleh $author" else "",
          season = o.optInt("season", 0).takeIf { it > 0 },
          episode = o.optInt("episode", 0).takeIf { it > 0 },
        )
    }
    return out
  }


  // ------------------------------------------------------------- SubSource

  /** Kode bahasa (ISO 639-1) -> nama bahasa yang dipakai parameter `language` SubSource. */
  private val SUBSOURCE_LANGS =
    mapOf(
      "en" to "english", "id" to "indonesian", "ms" to "malay", "ar" to "arabic", "fa" to "farsi_persian",
      "pt" to "portuguese", "pt-br" to "brazilian_portuguese", "es" to "spanish", "fr" to "french",
      "de" to "german", "it" to "italian", "nl" to "dutch", "ru" to "russian", "tr" to "turkish",
      "pl" to "polish", "ro" to "romanian", "hu" to "hungarian", "cs" to "czech", "sk" to "slovak",
      "sv" to "swedish", "da" to "danish", "fi" to "finnish", "no" to "norwegian", "el" to "greek",
      "he" to "hebrew", "hi" to "hindi", "bn" to "bengali", "ta" to "tamil", "te" to "telugu",
      "ur" to "urdu", "th" to "thai", "vi" to "vietnamese", "ko" to "korean", "ja" to "japanese",
      "zh" to "chinese_bg_code", "uk" to "ukrainian", "bg" to "bulgarian", "hr" to "croatian",
      "sr" to "serbian", "sl" to "slovenian", "bs" to "bosnian", "sq" to "albanian", "mk" to "macedonian",
      "lt" to "lithuanian", "lv" to "latvian", "et" to "estonian", "ka" to "georgian", "hy" to "armenian",
      "az" to "azerbaijani", "kk" to "kazakh", "km" to "khmer", "my" to "burmese", "ne" to "nepali",
      "si" to "sinhala", "sw" to "swahili", "tl" to "tagalog", "ca" to "catalan", "eu" to "basque",
      "is" to "icelandic", "ga" to "irish", "cy" to "welsh", "af" to "afrikaans", "mn" to "mongolian",
      "ml" to "malayalam", "mr" to "marathi", "kn" to "kannada", "ku" to "kurdish", "be" to "belarusian",
    )

  private fun subSourceRequest(url: String, config: OnlineSubtitleConfig): Request =
    Request.Builder()
      .url(url)
      .header("X-API-Key", config.subsourceApiKey)
      .header("User-Agent", USER_AGENT)
      .header("Accept", "application/json")
      .build()

  /** Nilai bisa berupa string atau array string; gabungkan jadi satu teks. */
  private fun JSONObject.textOrJoined(key: String): String {
    val v = opt(key) ?: return ""
    if (v is org.json.JSONArray) {
      return (0 until v.length()).map { v.optString(it) }.filter { it.isNotBlank() }.joinToString(" / ")
    }
    return if (v == JSONObject.NULL) "" else v.toString()
  }

  private fun searchSubSource(
    config: OnlineSubtitleConfig,
    query: String,
    languages: String,
    season: Int?,
    episode: Int?,
  ): List<OnlineSubtitle> {
    if (config.subsourceApiKey.isBlank()) {
      throw OnlineSubtitleException("API key SubSource belum diisi (Pengaturan > Subtitle).")
    }
    val codes =
      languages.split(',', ' ').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
    val langs = codes.mapNotNull { c -> SUBSOURCE_LANGS[c]?.let { c to it } }
    if (langs.isEmpty()) {
      throw OnlineSubtitleException("SubSource: bahasa tidak didukung / belum diisi (contoh: id,en).")
    }

    // 1) Cari judul (movieId). Untuk serial, movieId mewakili satu musim.
    val sb = StringBuilder("$SUBSOURCE_API/movies/search?searchType=text&q=${enc(query.lowercase())}")
    if (season != null) sb.append("&season=$season")
    val movies = JSONObject(execute(subSourceRequest(sb.toString(), config))).optJSONArray("data")
    if (movies == null || movies.length() == 0) return emptyList()
    val wanted = query.trim().lowercase()
    var picked: JSONObject? = null
    for (i in 0 until movies.length()) {
      val m = movies.optJSONObject(i) ?: continue
      if (!m.has("movieId")) continue
      if (picked == null) picked = m
      if (m.optString("title").trim().lowercase() == wanted) {
        picked = m
        break
      }
    }
    val chosen = picked ?: return emptyList()
    val movieId = chosen.opt("movieId")?.toString()?.takeIf { it.isNotBlank() } ?: return emptyList()

    // 2) Ambil daftar subtitle per bahasa.
    val epRegex = Regex("""[Ss](\d{1,2})[ ._-]*[Ee](\d{1,3})""")
    val out = mutableListOf<OnlineSubtitle>()
    for ((code, name) in langs) {
      val url = "$SUBSOURCE_API/subtitles?movieId=${enc(movieId)}&language=${enc(name)}&limit=100"
      val root = JSONObject(execute(subSourceRequest(url, config)))
      if (root.has("success") && !root.optBoolean("success", true)) {
        throw OnlineSubtitleException(root.optString("message").ifBlank { "SubSource: pencarian gagal." })
      }
      val arr = root.optJSONArray("data") ?: continue
      for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val id = o.opt("subtitleId")?.toString()?.takeIf { it.isNotBlank() && it != "null" } ?: continue
        val release = o.textOrJoined("releaseInfo").ifBlank { chosen.optString("title") }
        // API mengabaikan filter episode: saring sendiri dari nama rilis. Paket musim (tanpa SxxEyy) tetap dipakai.
        val m = epRegex.find(release)
        val relSeason = m?.groupValues?.get(1)?.toIntOrNull()
        val relEpisode = m?.groupValues?.get(2)?.toIntOrNull()
        if (episode != null && relEpisode != null && relEpisode != episode) continue
        if (season != null && relSeason != null && relSeason != season) continue

        var uploader = ""
        val contributors = o.optJSONArray("contributors")
        val uploaderId = o.opt("uploaderId")?.toString()
        if (contributors != null && uploaderId != null) {
          for (j in 0 until contributors.length()) {
            val c = contributors.optJSONObject(j) ?: continue
            if (c.opt("id")?.toString() == uploaderId) {
              uploader = c.optString("displayname")
              break
            }
          }
        }
        val flags = buildList {
          if (uploader.isNotBlank()) add("oleh $uploader")
          if (o.optBoolean("hearingImpaired", false)) add("HI")
          if (o.optBoolean("foreignParts", false)) add("Forced")
        }
        out +=
          OnlineSubtitle(
            provider = SubtitleProvider.SubSource,
            title = release,
            language = code.uppercase(),
            ref = id,
            info = flags.joinToString(" · "),
            season = relSeason,
            episode = relEpisode,
          )
      }
    }
    return out
  }

  private fun downloadSubSource(
    sub: OnlineSubtitle,
    config: OnlineSubtitleConfig,
    wantedEpisode: Int?,
  ): DownloadedSubtitle {
    if (config.subsourceApiKey.isBlank()) {
      throw OnlineSubtitleException("API key SubSource belum diisi (Pengaturan > Subtitle).")
    }
    var req = subSourceRequest("$SUBSOURCE_API/subtitles/${enc(sub.ref)}/download", config)
    var bytes: ByteArray? = null
    // Ikuti redirect secara manual (maks 3x); header API key hanya dikirim ke host SubSource.
    for (hop in 0..3) {
      var next: Request? = null
      noRedirectClient.newCall(req).execute().use { r ->
        if (r.isRedirect) {
          val loc = r.header("Location")?.let { r.request.url.resolve(it) }
          if (loc == null || loc.scheme != "https") throw OnlineSubtitleException("SubSource: redirect tidak valid.")
          next = Request.Builder().url(loc).header("User-Agent", USER_AGENT).build()
        } else if (!r.isSuccessful) {
          val msg = runCatching { JSONObject(r.body.string()).optString("message") }.getOrNull().orEmpty()
          throw OnlineSubtitleException(
            when (r.code) {
              401 -> "API key SubSource ditolak (401). Cek pengaturan. $msg"
              404 -> "Subtitle tidak ditemukan di SubSource (404)."
              429 -> "Terlalu banyak permintaan SubSource (429), coba lagi nanti."
              else -> "Gagal mengunduh dari SubSource (HTTP ${r.code}). $msg"
            }.trim(),
          )
        } else {
          bytes = r.body.bytes()
        }
      }
      req = next ?: break
    }
    val data = bytes ?: throw OnlineSubtitleException("SubSource: terlalu banyak redirect.")
    return unpackSubtitle(data, "${sub.title}.srt", wantedEpisode)
  }

  // -------------------------------------------------------------- download

  suspend fun download(
    sub: OnlineSubtitle,
    config: OnlineSubtitleConfig,
    wantedEpisode: Int?,
  ): DownloadedSubtitle =
    withContext(Dispatchers.IO) {
      when (sub.provider) {
        SubtitleProvider.OpenSubtitles -> downloadOpenSubtitles(sub, config)
        SubtitleProvider.SubDL -> downloadSubDl(sub, wantedEpisode)
        SubtitleProvider.SubSource -> downloadSubSource(sub, config, wantedEpisode)
      }
    }

  private fun osLogin(config: OnlineSubtitleConfig): String? {
    if (config.openSubtitlesUsername.isBlank() || config.openSubtitlesPassword.isBlank()) return null
    val key = "${config.openSubtitlesApiKey}|${config.openSubtitlesUsername}|${config.openSubtitlesPassword}"
    if (osToken != null && osTokenKey == key) return osToken
    val body =
      JSONObject()
        .put("username", config.openSubtitlesUsername)
        .put("password", config.openSubtitlesPassword)
        .toString()
        .toRequestBody(JSON)
    val req =
      Request.Builder()
        .url("$OS_BASE/login")
        .header("Api-Key", config.openSubtitlesApiKey)
        .header("User-Agent", USER_AGENT)
        .header("Accept", "application/json")
        .post(body)
        .build()
    val res = JSONObject(execute(req))
    osToken = res.optString("token").ifBlank { null }
    osTokenKey = key
    val base = res.optString("base_url")
    osApiBase = if (base.isNotBlank()) "https://$base/api/v1" else OS_BASE
    return osToken
  }

  private fun downloadOpenSubtitles(
    sub: OnlineSubtitle,
    config: OnlineSubtitleConfig,
  ): DownloadedSubtitle {
    val token = osLogin(config)
    val body = JSONObject().put("file_id", sub.ref.toLong()).toString().toRequestBody(JSON)
    val rb =
      Request.Builder()
        .url("$osApiBase/download")
        .header("Api-Key", config.openSubtitlesApiKey)
        .header("User-Agent", USER_AGENT)
        .header("Accept", "application/json")
        .post(body)
    if (token != null) rb.header("Authorization", "Bearer $token")
    val res = JSONObject(execute(rb.build()))
    val link = res.optString("link")
    if (link.isBlank()) throw OnlineSubtitleException("OpenSubtitles tidak memberi link unduhan.")
    val name = res.optString("file_name").ifBlank { "${sub.title}.srt" }
    val bytes = fetchBytes(link)
    return DownloadedSubtitle(name, bytes)
  }

  private fun downloadSubDl(sub: OnlineSubtitle, wantedEpisode: Int?): DownloadedSubtitle {
    val url = if (sub.ref.startsWith("http")) sub.ref else SUBDL_DL + sub.ref
    val bytes = fetchBytes(url)
    return unpackSubtitle(bytes, sub.ref.substringAfterLast('/').ifBlank { "${sub.title}.srt" }, wantedEpisode)
  }

  /** Kalau [bytes] berupa ZIP, ambil file subtitle yang cocok; kalau bukan, anggap itu file subtitle langsung. */
  private fun unpackSubtitle(bytes: ByteArray, fallbackName: String, wantedEpisode: Int?): DownloadedSubtitle {
    val isZip = bytes.size > 3 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
    if (!isZip) return DownloadedSubtitle(fallbackName, bytes)
    val entries = mutableListOf<Pair<String, ByteArray>>()
    ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
      while (true) {
        val e = zis.nextEntry ?: break
        if (e.isDirectory) continue
        val name = e.name.substringAfterLast('/')
        if (name.substringAfterLast('.', "").lowercase() in SUB_EXT) {
          entries += name to zis.readBytes()
        }
      }
    }
    if (entries.isEmpty()) throw OnlineSubtitleException("ZIP tidak berisi file subtitle.")
    return pickEntry(entries, wantedEpisode).let { DownloadedSubtitle(it.first, it.second) }
  }

  /** Untuk paket satu musim: pilih file yang cocok nomor episodenya, kalau tidak ada ambil yang pertama. */
  private fun pickEntry(
    entries: List<Pair<String, ByteArray>>,
    wantedEpisode: Int?,
  ): Pair<String, ByteArray> {
    if (entries.size == 1 || wantedEpisode == null) return entries.first()
    val e = wantedEpisode
    val patterns =
      listOf(
        Regex("""[Ee]0*$e(?!\d)"""),
        Regex("""\b0*$e(?!\d)\b"""),
        Regex("""[ _.\-]0*$e(?!\d)"""),
      )
    for (p in patterns) {
      entries.firstOrNull { p.containsMatchIn(it.first.substringBeforeLast('.')) }?.let { return it }
    }
    return entries.first()
  }

  private fun fetchBytes(url: String): ByteArray {
    val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
    return client.newCall(req).execute().use { r ->
      if (!r.isSuccessful) throw OnlineSubtitleException("Gagal mengunduh file (HTTP ${r.code}).")
      r.body.bytes()
    }
  }
}
