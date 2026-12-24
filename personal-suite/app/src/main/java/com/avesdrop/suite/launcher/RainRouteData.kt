package com.avesdrop.suite.launcher

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

/** One hour of the forecast RainRoute sends. Optional values are null when RainRoute did not have them. */
internal data class RrHour(
    val time: Long, val temp: Int, val rain: Int, val icon: String,
    val feels: Int?, val wind: Int?, val gust: Int?, val uv: Double?,
)

internal data class RrDay(val time: Long, val min: Int, val max: Int, val rain: Int, val icon: String, val label: String)

internal data class RrCurrent(
    val temp: Int, val feels: Int, val humidity: Int, val wind: Int, val windDir: String?, val gust: Int?,
    val pressure: Int?, val cloud: Int?, val visibility: Double?, val uv: Double?, val label: String, val icon: String,
)

internal data class RrWeather(
    val area: String, val fetchedAt: Long, val stale: Boolean,
    val current: RrCurrent, val hours: List<RrHour>, val days: List<RrDay>,
    val aqi: Int?, val aqiLabel: String?, val aqiHours: List<Pair<Long, Int>>, val warning: String?,
)

/** What the widget has to show right now. */
internal sealed interface RrState {
    data object Loading : RrState
    data object NotInstalled : RrState
    data object NoData : RrState
    data class Ready(val weather: RrWeather) : RrState
}

/** Reads the JSON RainRoute sends (see its WidgetPayload). Unknown fields are ignored, so RainRoute can add some. */
internal object RrParser {
    private const val SUPPORTED_VERSION = 1

    private fun JSONObject.intOrNull(name: String): Int? = if (has(name) && !isNull(name)) optInt(name) else null
    private fun JSONObject.doubleOrNull(name: String): Double? = if (has(name) && !isNull(name)) optDouble(name) else null

    fun parse(json: String): RrWeather? = runCatching {
        val root = JSONObject(json)
        if (root.optInt("v", 0) != SUPPORTED_VERSION) return null
        val c = root.getJSONObject("current")
        val current = RrCurrent(
            c.getInt("temp"), c.getInt("feels"), c.optInt("humidity"), c.optInt("wind"), c.optString("windDir").ifEmpty { null },
            c.intOrNull("gust"), c.intOrNull("pressure"), c.intOrNull("cloud"), c.doubleOrNull("visibility"), c.doubleOrNull("uv"),
            c.optString("label"), c.optString("icon"),
        )
        val hours = root.getJSONArray("hours").objects().map {
            RrHour(it.getLong("t"), it.getInt("temp"), it.optInt("rain"), it.optString("icon"), it.intOrNull("feels"), it.intOrNull("wind"), it.intOrNull("gust"), it.doubleOrNull("uv"))
        }
        val days = root.getJSONArray("days").objects().map {
            RrDay(it.getLong("t"), it.getInt("min"), it.getInt("max"), it.optInt("rain"), it.optString("icon"), it.optString("day"))
        }
        val air = root.optJSONObject("air")
        val airHours = air?.optJSONArray("hourly")?.let { a ->
            (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.let { p -> p.getLong(0) to p.getInt(1) } }
        } ?: emptyList()
        RrWeather(
            root.optString("area"), root.optLong("fetchedAt"), root.optBoolean("stale"), current, hours, days,
            air?.intOrNull("aqi"), air?.optString("label")?.ifEmpty { null }, airHours,
            root.optString("warning").ifEmpty { null },
        )
    }.getOrNull()

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }
}

/** The link to the RainRoute app: its content provider and its launch intent. */
internal object RainRouteLink {
    const val PACKAGE = "com.personal.rainroute"
    private const val AUTHORITY = "com.personal.rainroute.weather"
    val URI: Uri = Uri.parse("content://$AUTHORITY")

    fun isInstalled(context: Context): Boolean =
        runCatching { context.packageManager.resolveContentProvider(AUTHORITY, 0) != null }.getOrDefault(false)

    /** Blocking: call off the main thread. [refresh] asks RainRoute to go online first (it still obeys its own cache time). */
    fun read(context: Context, refresh: Boolean): RrState {
        if (!isInstalled(context)) return RrState.NotInstalled
        val reply: Bundle? = try {
            context.contentResolver.call(URI, if (refresh) "refresh" else "get", null, null)
        } catch (e: Exception) {
            null // RainRoute is updating, was stopped by the system, or refused: show what we can next time.
        }
        if (reply == null || reply.getBoolean("empty")) return RrState.NoData
        val json = reply.getString("json") ?: return RrState.NoData
        return RrParser.parse(json)?.let { RrState.Ready(it) } ?: RrState.NoData
    }

    fun open(context: Context) {
        val intent = context.packageManager.getLaunchIntentForPackage(PACKAGE) ?: return
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}
