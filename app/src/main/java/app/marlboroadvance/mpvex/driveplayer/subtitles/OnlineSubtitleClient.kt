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

/** Fork: pencarian dan unduh subtitle dari OpenSubtitles (REST v1) dan SubDL. */
enum class SubtitleProvider(val label: String) {
  OpenSubtitles("OpenSubtitles"),
  SubDL("SubDL"),
}

data class OnlineSubtitle(
  val provider: SubtitleProvider,
  /** Nama rilis / nama file yang ditampilkan. */
  val title: String,
  val language: String,
  /** OpenSubtitles: file_id. SubDL: path/URL zip. */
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
  private const val USER_AGENT = "DrivePlayerMPV v1.0"
  private val JSON = "application/json".toMediaType()
  private val SUB_EXT = setOf("srt", "ass", "ssa", "vtt", "sub")

  private val client =
    OkHttpClient.Builder()
      .connectTimeout(15, TimeUnit.SECONDS)
      .readTimeout(30, TimeUnit.SECONDS)
      .build()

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
    val isZip = bytes.size > 3 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
    if (!isZip) {
      val n = sub.ref.substringAfterLast('/').ifBlank { "${sub.title}.srt" }
      return DownloadedSubtitle(n, bytes)
    }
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
