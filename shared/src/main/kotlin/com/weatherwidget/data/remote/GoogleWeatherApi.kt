package com.weatherwidget.data.remote

import com.weatherwidget.data.model.DailyForecast
import com.weatherwidget.data.model.ForecastParts
import com.weatherwidget.data.model.ForecastProduct
import com.weatherwidget.data.model.QuotaRefusal
import com.weatherwidget.data.model.HourlyForecast
import com.weatherwidget.data.model.RawFetch
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.shared.util.DailyHourlySummaries
import com.weatherwidget.shared.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private const val TAG = "GoogleWeatherApi"

/**
 * Google Maps Platform Weather API client (`weather.googleapis.com/v1`).
 *
 * Limits probed 2026-10-06: `forecast/days` serves at most 10 days, `forecast/hours` returns 24 hours
 * per page (follow `nextPageToken`), `history/hours` reaches back at most 24 h. Every request is
 * billed, so one full fetch is current + days + up to 8 hour pages + history, and a fetch whose daily
 * forecast did not move is current + days alone ([GoogleHourPaging]).
 *
 * The key goes in the `X-Goog-Api-Key` header, never the URL, so it cannot ride along in an
 * exception message into `app_logs` or a bug report.
 *
 * Forecast-only (see [WeatherSource.GOOGLE_WEATHER]): history rows fill the elapsed part of today's
 * hourly curve as forecast context and are never re-filed as observations.
 */
class GoogleWeatherApi(
    private val httpClient: HttpClient,
    private val json: Json,
    private val nowMs: () -> Long = System::currentTimeMillis,
    /**
     * Called once per billed request with a `GOOGLE_REQUEST` message, for the caller's persisted log
     * (this module has no DB). Every quota in Cloud Console counts requests per endpoint per project,
     * so these rows, summed across devices since midnight PT, are what the console should show.
     */
    private val onRequest: suspend (message: String) -> Unit = {},
    private val apiKeyProvider: () -> String?,
) {
    companion object {
        /** Tag of [hoursPagesLine], which each platform writes to its app_logs. */
        const val HOURS_PAGES_TAG = "GOOGLE_HOURS_PAGES"

        private const val BASE_URL = "https://weather.googleapis.com/v1"

        /**
         * Hourly horizon. Daily rows (10 days) carry their own day/night precip and condition, so
         * hours past 72 cost a request per 24 h without changing what is drawn.
         */
        const val FORECAST_HOURS = 72
        const val FORECAST_DAYS = 10
        const val HISTORY_HOURS = 24
        private const val PAGE_SIZE = 24


        private const val INCHES_TO_MM = 25.4f

        /** The elapsed part of the last 24 h — what one `history/hours` call can fill. */
        fun historyWindow(nowMs: Long): LongRange = (nowMs - HISTORY_HOURS * 3_600_000L) until (nowMs - 3_600_000L)

        /**
         * True when [coveredHours] (this source's `hourly_forecasts` hours at the site) holds
         * none of [historyWindow]: a site fetched for the first time today. Every later fetch's
         * forecast hours become history as they elapse, so a site seen before never needs it.
         */
        fun needsHistory(coveredHours: Collection<Long>, nowMs: Long): Boolean {
            val window = historyWindow(nowMs)
            return coveredHours.none { it in window }
        }

        internal fun nextQuotaResetMs(nowMs: Long): Long = GoogleQuota.nextResetMs(nowMs)
    }

    /**
     * After a history 429, skip history until the quota resets (in this process). Google's quotas
     * reset at midnight Pacific ([GoogleQuota]). `history/hours` allows only a small
     * `HistoryHoursQueriesPerDay` per *project* — default 10, raised to 20 in Cloud Console on
     * 2026-10-06; every device, build and probe sharing the key draws on the same pool, and the value
     * is the project's setting, not ours, so nothing here depends on it. It is called only when it
     * adds something ([needsHistory]) and not again that day after a 429.
     */
    @Volatile
    private var historyBlockedUntilMs = 0L

    /**
     * Per-product daily-quota blocks: after a *daily*-quota 429 on `forecast/hours`
     * (`ForecastHoursQueriesPerDay`) or `forecast/days` (`ForecastDaysQueriesPerDay`), that product is
     * not requested again until the quota resets at midnight PT (in this process). Each has its own
     * quota, so the other keeps being fetched (user, 2026-10-07: the old single block stopped the
     * daily forecast and put "quota used" on the daily view when only the hourly quota was spent).
     * A per-minute 429 does not block. [getCurrent] has its own quota and is untouched.
     */
    private data class ProductBlock(val untilMs: Long, val detail: String)

    private val productBlocks = java.util.concurrent.ConcurrentHashMap<ForecastProduct, ProductBlock>()

    private fun activeBlock(product: ForecastProduct, nowMs: Long): ProductBlock? =
        productBlocks[product]?.takeIf { nowMs < it.untilMs }

    /**
     * Runs one product's request. A daily-quota 429 blocks that product until the reset and returns
     * null (the rest of the forecast proceeds); any other failure propagates as before.
     */
    private suspend fun <T> fetchProduct(product: ForecastProduct, request: suspend () -> T): T? =
        try {
            request()
        } catch (e: ApiAccessException) {
            if (!blockIfDailyQuota(product, e)) throw e
            null
        }

    /** Blocks [product] until the quota reset when [e] is a daily-quota 429; true when it was. */
    private fun blockIfDailyQuota(product: ForecastProduct, e: ApiAccessException): Boolean {
        if (!GoogleQuota.isDailyQuotaExhausted(e)) return false
        val until = GoogleQuota.nextResetMs(nowMs())
        productBlocks[product] = ProductBlock(until, e.detail)
        SourceQuotaBlocks.block(WeatherSource.GOOGLE_WEATHER.id, product, until)
        Log.w(TAG, "$product daily quota exhausted; that product skipped until $until")
        return true
    }

    /**
     * The last [getForecast]'s `forecast/hours` paging, e.g. `pages=1 reason=unchanged …`, for the
     * caller's persisted log (this module has no DB). Null before the first fetch.
     */
    @Volatile
    var lastHoursPaging: String? = null
        private set

    /**
     * The persisted [HOURS_PAGES_TAG] line for the last fetch, both platforms; [onDemandDay] marks a
     * tapped day's deeper fetch ([HourlyOnDemand]) — Android's lacked the mark.
     */
    fun hoursPagesLine(onDemandDay: Boolean): String =
        lastHoursPaging.orEmpty() + if (onDemandDay) " trigger=on_demand_day" else ""

    /**
     * [includeHistory]: the caller's [needsHistory] answer. History is best-effort either way — its
     * failure (a 429 above all) drops only the elapsed hours, never the forecast.
     *
     * [storedHours] and [storedDays]: this source's stored hourly rows and newest daily row per day at
     * the site. When both are given, `forecast/days` is fetched first and the hour pages only when a
     * day moved or the stored hours are short or old ([GoogleHourPaging]); a skip requests no hour
     * page and sets [RawFetch.hourlyConfirmedUnchanged]. Null [storedHours] fetches every page.
     *
     * [hoursAhead]: the `forecast/hours` horizon — [FORECAST_HOURS] routinely, more for a LONG fetch
     * or a tapped day past it ([HourlyOnDemand]).
     *
     * [parts] ([ForecastParts]): [ForecastParts.DAILY] skips `forecast/hours` and `history/hours`
     * (hourly not due, [HourlyCadence]) — the result has no hourly rows, so the
     * stored hours stand. [ForecastParts.HOURLY] skips `forecast/days` and `currentConditions`, which
     * keep the daily cadence — the result has no daily rows.
     */
    suspend fun getForecast(
        lat: Double,
        lon: Double,
        includeHistory: Boolean = true,
        storedHours: List<HourlyForecast>? = null,
        parts: ForecastParts = ForecastParts.BOTH,
        hoursAhead: Int = FORECAST_HOURS,
        storedDays: Map<LocalDate, com.weatherwidget.shared.util.DailyForecastWrite.Values>? = null,
    ): RawFetch = coroutineScope {
        val includeHours = parts.hourly
        val includeDays = parts.daily
        val apiKey = apiKeyProvider()
        if (apiKey.isNullOrBlank()) {
            throw IllegalStateException("GOOGLE_WEATHER_API_KEY is missing.")
        }
        val startMs = nowMs()
        val hoursBlock = activeBlock(ForecastProduct.HOURLY, startMs)
        val daysBlock = activeBlock(ForecastProduct.DAILY, startMs)
        if ((hoursBlock != null || !includeHours) && (daysBlock != null || !includeDays)) {
            Log.d(TAG, "forecast skipped: hourly and daily quotas exhausted")
            val block = listOfNotNull(hoursBlock.takeIf { includeHours }, daysBlock.takeIf { includeDays }).minBy { it.untilMs }
            throw GoogleDailyQuotaException(block.untilMs, block.detail)
        }

        // Current conditions ride along for the header; their own quota refusing must not cost the
        // forecast, so a daily-quota 429 there just leaves the current fields empty.
        val currentDeferred = async {
            if (!includeDays) return@async null
            try {
                fetchJson(apiKey, "/currentConditions:lookup", lat, lon)
            } catch (e: ApiAccessException) {
                if (!GoogleQuota.isDailyQuotaExhausted(e)) throw e
                null
            }
        }
        val daysDeferred = async {
            if (!includeDays || daysBlock != null) {
                null
            } else {
                fetchProduct(ForecastProduct.DAILY) {
                    fetchJson(apiKey, "/forecast/days:lookup", lat, lon) {
                        parameter("days", FORECAST_DAYS)
                        parameter("pageSize", FORECAST_DAYS)
                    }
                }
            }
        }
        // With stored hours and days to compare against, the hour pages wait for the daily reply
        // (GoogleHourPaging); otherwise they go out beside it, as before.
        val compare = includeHours && includeDays && hoursBlock == null && daysBlock == null &&
            storedHours != null && storedDays != null
        val paging: GoogleHourPaging.Decision? = if (!compare) {
            null
        } else {
            val daysReply = daysDeferred.await()
            if (daysReply == null) {
                null
            } else {
                GoogleHourPaging.decide(
                    days = lowsFiledUnderTheirMorning(parseDays(daysReply), storedHours!!),
                    storedDays = storedDays!!,
                    stored = storedHours,
                    nowMs = startMs,
                    horizonEndMs = startMs + hoursAhead * 3_600_000L,
                ).also { Log.i(TAG, "GOOGLE_HOURS_DECISION fetch=${it.fetchHours} ${it.reason}") }
            }
        }
        val skipHours = paging?.fetchHours == false
        val hoursDeferred = async {
            when {
                !includeHours -> null
                hoursBlock != null -> null
                skipHours -> null
                else -> fetchProduct(ForecastProduct.HOURLY) {
                    fetchForecastHours(apiKey, lat, lon, paging?.reason ?: if (storedHours == null) "no_stored_hours_given" else "no_compare", hoursAhead)
                }
            }
        }
        val requestHistory = includeHours && !skipHours && includeHistory && nowMs() >= historyBlockedUntilMs
        val historyDeferred = if (requestHistory) async { fetchHistoryOrNull(apiKey, lat, lon) } else null

        val current = currentDeferred.await()
        val days = daysDeferred.await()
        val hourPages = hoursDeferred.await()
        val forecastHours = hourPages?.hours
        val history = historyDeferred?.await()
        if (!requestHistory) {
            Log.d(TAG, "history skipped included=$includeHistory skipHours=$skipHours blockedUntil=$historyBlockedUntilMs")
        }
        if (skipHours) {
            lastHoursPaging = "pages=0 reason=${paging!!.reason}" + (if (hoursAhead != FORECAST_HOURS) " hours=$hoursAhead" else "")
            Log.i(TAG, "forecast/hours $lastHoursPaging")
            // Lows from the stored hours: the same hours a full fetch's lows were filed from, which stand.
            return@coroutineScope parse(current, days, emptyList(), emptyList(), lowHours = storedHours.orEmpty())
                .copy(
                    quotaRefused = ForecastProduct.entries
                        .mapNotNull { product -> activeBlock(product, nowMs())?.let { product to QuotaRefusal(it.untilMs, it.detail) } }
                        .toMap(),
                    hourlyConfirmedUnchanged = true,
                )
        }

        val refused = ForecastProduct.entries
            .mapNotNull { product -> activeBlock(product, nowMs())?.let { product to it } }
            .toMap()
        if (!includeHours) {
            lastHoursPaging = "pages=0 reason=hourly_not_due"
            if (days == null) {
                val block = refused[ForecastProduct.DAILY] ?: throw IllegalStateException("Google daily forecast missing")
                throw GoogleDailyQuotaException(block.untilMs, block.detail)
            }
        } else if (!includeDays && forecastHours == null) {
            val block = refused[ForecastProduct.HOURLY] ?: throw IllegalStateException("Google hourly forecast missing")
            throw GoogleDailyQuotaException(block.untilMs, block.detail)
        } else if (days == null && forecastHours == null) {
            // Both refused (one now, one earlier, or both now): nothing to return.
            val first = refused.values.minBy { it.untilMs }
            throw GoogleDailyQuotaException(first.untilMs, first.detail)
        }
        if (includeHours && forecastHours == null) lastHoursPaging = "pages=0 reason=quota_blocked"

        parse(
            current,
            days,
            forecastHours.orEmpty(),
            // Elapsed hours only make sense beside a forecast-hours payload.
            if (forecastHours == null) emptyList() else history?.get("historyHours")?.jsonArray.orEmpty(),
        ).copy(
            quotaRefused = refused.mapValues { QuotaRefusal(it.value.untilMs, it.value.detail) },
            partialRateLimitDetail = hourPages?.rateLimitDetail,
        )
    }

    private suspend fun fetchHistoryOrNull(apiKey: String, lat: Double, lon: Double): JsonObject? =
        try {
            fetchJson(apiKey, "/history/hours:lookup", lat, lon) {
                parameter("hours", HISTORY_HOURS)
                parameter("pageSize", HISTORY_HOURS)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is ApiAccessException && e.statusCode == 429) {
                historyBlockedUntilMs = nextQuotaResetMs(nowMs())
            }
            Log.w(TAG, "history failed; forecast kept without elapsed hours: ${ApiKeyRedaction.redact(e.message.orEmpty())}")
            null
        }

    /**
     * Current conditions only — ONE billed request. The current-temperature refresh runs every
     * 10–20 minutes while charging, so it must never go through [getForecast] (6 requests), nor
     * the forecast-backed POI helper other sources use (5 points × a full fetch).
     */
    suspend fun getCurrent(lat: Double, lon: Double): RawFetch {
        val apiKey = apiKeyProvider()
        if (apiKey.isNullOrBlank()) {
            throw IllegalStateException("GOOGLE_WEATHER_API_KEY is missing.")
        }
        return parseCurrent(fetchJson(apiKey, "/currentConditions:lookup", lat, lon))
    }

    /** Every page through [hoursAhead]; [pagingReason] is why the pages were fetched ([GoogleHourPaging]). */
    private suspend fun fetchForecastHours(
        apiKey: String,
        lat: Double,
        lon: Double,
        pagingReason: String,
        hoursAhead: Int,
    ): HourPages {
        val hours = mutableListOf<JsonObject>()
        var rateLimitDetail: String? = null
        // Guards a misbehaving token chain: one page per 24 h asked for (72 h = 3).
        val maxPages = (hoursAhead + PAGE_SIZE - 1) / PAGE_SIZE
        var pageToken: String? = null
        var pages = 0
        var partial: String? = null
        do {
            // A later page failing keeps the pages already received: a LONG fetch's page 7 hitting the
            // per-minute limit (10/min) threw away days 1–6 (2026-10-16,
            // plans/261016-google-hour-pages-kept-when-a-later-page-fails.md). Page 1 still fails.
            val page = try {
                fetchJson(apiKey, "/forecast/hours:lookup", lat, lon) {
                    parameter("hours", hoursAhead)
                    parameter("pageSize", PAGE_SIZE)
                    pageToken?.let { parameter("pageToken", it) }
                }
            } catch (e: ApiAccessException) {
                if (pages == 0) throw e
                blockIfDailyQuota(ForecastProduct.HOURLY, e)
                if (RateLimitNotice.isRateLimit(e)) rateLimitDetail = e.detail
                partial = e.statusCode?.toString() ?: "error"
                break
            } catch (e: java.io.IOException) {
                if (pages == 0) throw e
                partial = "io"
                break
            }
            pages++
            page["forecastHours"]?.jsonArray?.mapTo(hours) { it.jsonObject }
            pageToken = page["nextPageToken"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        } while (pageToken != null && pages < maxPages)
        lastHoursPaging = "pages=$pages reason=$pagingReason" +
            (if (hoursAhead != FORECAST_HOURS) " hours=$hoursAhead" else "") +
            (partial?.let { " partial=$it" } ?: "")
        Log.i(TAG, "forecast/hours $lastHoursPaging")
        return HourPages(hours, rateLimitDetail)
    }

    /** The hour pages received; [rateLimitDetail] is the 429 body when a per-minute limit cut them short. */
    private class HourPages(val hours: List<JsonObject>, val rateLimitDetail: String?)

    /**
     * [lowHours]: the hours each day's morning low is read from when [forecastHours] is empty (a skip:
     * the stored hours, which stand); a download files lows from its own forecast hours.
     */
    internal fun parse(
        current: JsonObject?,
        days: JsonObject?,
        forecastHours: List<JsonObject>,
        historyHours: List<kotlinx.serialization.json.JsonElement>,
        lowHours: List<HourlyForecast> = emptyList(),
    ): RawFetch {
        val forecast = forecastHours.mapNotNull(::parseHour)
        val firstForecastMs = forecast.minOfOrNull { it.dateTime } ?: Long.MAX_VALUE
        // History is newest-first and overlaps nothing in practice; keep only hours before the
        // forecast starts so a boundary hour is never stored twice.
        val elapsed = historyHours
            .mapNotNull { parseHour(it.jsonObject) }
            .filter { it.dateTime < firstForecastMs }
        val hourly = (elapsed + forecast).distinctBy { it.dateTime }.sortedBy { it.dateTime }

        val daily = lowsFiledUnderTheirMorning(
            parseDays(days),
            // Forecast hours only: elapsed history hours are what happened, not this fetch's forecast.
            forecast.ifEmpty { lowHours },
        )

        Log.d(
            TAG,
            "parsed daily=${daily.size} hourly=${hourly.size} elapsed=${elapsed.size} " +
                "currentTemp=${current?.degrees("temperature")}",
        )
        return (current?.let(::parseCurrent) ?: RawFetch()).copy(daily = daily, hourly = hourly)
    }

    private fun parseDays(days: JsonObject?): List<DailyForecast> =
        days?.get("forecastDays")?.jsonArray.orEmpty().mapNotNull { parseDay(it.jsonObject) }

    private fun parseCurrent(current: JsonObject): RawFetch =
        RawFetch(
            providerCurrentTemp = current.degrees("temperature"),
            providerCurrentCondition = current.condition()?.let(WeatherCodeMapper::googleConditionToCondition),
            providerCurrentObservedAt = current.string("currentTime")?.let(::parseInstantMs),
            providerCurrentCloudCover = current.int("cloudCover"),
        )

    private fun parseHour(obj: JsonObject): HourlyForecast? {
        val start = obj["interval"]?.jsonObject?.string("startTime") ?: return null
        val epochMs = parseInstantMs(start) ?: return null
        val temperature = obj.degrees("temperature") ?: return null
        return HourlyForecast(
            dateTime = epochMs,
            temperature = temperature,
            condition = WeatherCodeMapper.googleConditionToCondition(obj.condition()),
            precipProbability = obj.precipPercent(),
            precipAmountMm = obj.precipMm(),
            cloudCover = obj.int("cloudCover"),
            source = WeatherSource.GOOGLE_WEATHER.id,
            visibilityMi = visibilityMiles(obj),
            dewPointF = com.weatherwidget.shared.graph.DewPointMath.clampDewPointF(
                obj.degrees("dewPoint"),
                temperature,
            ),
        )
    }

    /** `visibility: {distance, unit}`, kilometres or miles by the request's unit system. */
    internal fun visibilityMiles(obj: JsonObject): Float? {
        val visibility = obj["visibility"] as? JsonObject ?: return null
        val distance = (visibility["distance"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull() ?: return null
        return when ((visibility["unit"] as? kotlinx.serialization.json.JsonPrimitive)?.content) {
            "MILES" -> com.weatherwidget.shared.fog.VisibilityUnits.miles(distance)
            else -> com.weatherwidget.shared.fog.VisibilityUnits.kilometersToMiles(distance)
        }
    }

    /**
     * Google's day runs 07:00 → 07:00 local (`interval`; raw reply 2026-10-10), so its `minTemperature`
     * is the low of the night *after* `displayDate` — the next morning's. So past the hourly reach,
     * day D takes Google day D−1's min: today gets no low from a daily-only fetch (that night began
     * yesterday; the partial-today rule completes it from a stored row), and the last Google day's
     * min — the morning after the horizon — is dropped. Only an adjacent previous day lends its low;
     * a gap in the response leaves the next day without one.
     * `plans/261010-google-daily-low-filed-under-the-morning-it-ends.md`
     *
     * That shifted min covers D−1's own 07:00 (after a cold morning and mild night it reports D−1's
     * morning), while a morning-only `00:00–09:00` window misses daytime/evening cold fronts (Fold 7
     * 2026-12-25 for Sat Dec 26: 00:00–09:00 min 53.9° vs 22:00 46.2°). So when the fetch's forecast
     * [hourly] covers D `00:00–24:00`, D's low is the full calendar-day hourly minimum
     * ([DailyHourlySummaries.calendarDayRange]); when only `00:00–09:00` is covered (partial horizon
     * end), it falls back to [DailyHourlySummaries.morningLow]; otherwise it uses the shifted D−1
     * `minTemperature`. `highTemp` stays Google's `maxTemperature` so [GoogleHourPaging.decide] can
     * detect daily high changes without downloading hour pages.
     * `plans/261225-calendar-day-hourly-extremes-tomorrow-google.md`
     */
    internal fun lowsFiledUnderTheirMorning(
        days: List<DailyForecast>,
        hourly: List<HourlyForecast> = emptyList(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): List<DailyForecast> {
        val byDate = days.associateBy { it.date }
        var fromDay = 0
        var fromMorning = 0
        var shifted = 0
        val result = days.map { day ->
            val date = runCatching { LocalDate.parse(day.date) }.getOrNull()
            val fullDayLow = date?.let { DailyHourlySummaries.calendarDayRange(it, hourly, zoneId)?.low }
            val morningLow = if (fullDayLow == null) {
                date?.let { DailyHourlySummaries.morningLow(it, hourly, zoneId) }
            } else {
                null
            }
            val previousDay = date?.minusDays(1)?.toString()?.let { byDate[it] }
            val previousLow = previousDay?.lowTemp
            val previousNightPop = previousDay?.nighttimePrecipProbability
            when {
                fullDayLow != null -> fromDay++
                morningLow != null -> fromMorning++
                previousLow != null -> shifted++
            }
            day.copy(
                lowTemp = fullDayLow ?: morningLow ?: previousLow,
                nighttimePrecipProbability = previousNightPop,
                precipProbability = listOfNotNull(day.daytimePrecipProbability, previousNightPop).maxOrNull(),
            )
        }
        if (days.isNotEmpty()) {
            Log.d(TAG, "GOOGLE_DAILY_LOW from_day=$fromDay from_morning=$fromMorning shifted=$shifted")
        }
        return result
    }

    private fun parseDay(obj: JsonObject): DailyForecast? {
        val date = obj["displayDate"]?.jsonObject?.let { d ->
            val y = d.int("year") ?: return@let null
            val m = d.int("month") ?: return@let null
            val day = d.int("day") ?: return@let null
            LocalDate.of(y, m, day).toString()
        } ?: return null
        val daytime = obj["daytimeForecast"]?.jsonObject
        val nighttime = obj["nighttimeForecast"]?.jsonObject
        val dayPop = daytime?.precipPercent()
        val nightPop = nighttime?.precipPercent()
        val type = daytime?.condition() ?: nighttime?.condition()
        val dayMm = daytime?.precipMm()
        val nightMm = nighttime?.precipMm()
        return DailyForecast(
            date = date,
            highTemp = obj.degrees("maxTemperature"),
            lowTemp = obj.degrees("minTemperature"),
            condition = WeatherCodeMapper.googleConditionToCondition(type),
            iconToken = type,
            precipProbability = listOfNotNull(dayPop, nightPop).maxOrNull(),
            precipAmountMm = if (dayMm == null && nightMm == null) null else (dayMm ?: 0f) + (nightMm ?: 0f),
            source = WeatherSource.GOOGLE_WEATHER.id,
            daytimePrecipProbability = dayPop,
            nighttimePrecipProbability = nightPop,
        )
    }

    private suspend fun fetchJson(
        apiKey: String,
        path: String,
        lat: Double,
        lon: Double,
        extra: HttpRequestBuilder.() -> Unit = {},
    ): JsonObject {
        val startNs = System.nanoTime()
        val response = httpClient.get("$BASE_URL$path") {
            header("X-Goog-Api-Key", apiKey)
            parameter("location.latitude", lat)
            parameter("location.longitude", lon)
            parameter("unitsSystem", "IMPERIAL")
            extra()
        }
        val endpoint = path.removePrefix("/").substringBefore(':')
        // ms: request duration — a slow first reply (17.7 s once on the Pixel) shows here.
        onRequest("endpoint=$endpoint status=${response.status.value} ms=${(System.nanoTime() - startNs) / 1_000_000}")
        response.require2xx(WeatherSource.GOOGLE_WEATHER, "Google Weather fetch failed ($path)")
        return json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    private fun parseInstantMs(ts: String): Long? =
        runCatching { Instant.parse(ts).toEpochMilli() }
            .onFailure { Log.w(TAG, "Unparseable Google Weather timestamp: $ts") }
            .getOrNull()

    private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this ?: emptyList()

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.int(key: String): Int? = this[key]?.jsonPrimitive?.floatOrNull?.let { Math.round(it) }
    private fun JsonObject.degrees(key: String): Float? = this[key]?.jsonObject?.get("degrees")?.jsonPrimitive?.floatOrNull
    private fun JsonObject.condition(): String? = this["weatherCondition"]?.jsonObject?.string("type")
    private fun JsonObject.precipPercent(): Int? =
        this["precipitation"]?.jsonObject?.get("probability")?.jsonObject?.int("percent")?.coerceIn(0, 100)

    /** `qpf` in the requested unit; IMPERIAL reports INCHES, the app stores mm. */
    private fun JsonObject.precipMm(): Float? {
        val qpf = this["precipitation"]?.jsonObject?.get("qpf")?.jsonObject ?: return null
        val quantity = qpf["quantity"]?.jsonPrimitive?.floatOrNull ?: return null
        return when (qpf.string("unit")) {
            "MILLIMETERS" -> quantity
            else -> quantity * INCHES_TO_MM
        }
    }
}
