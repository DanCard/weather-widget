package com.weatherwidget.di

import com.weatherwidget.data.remote.GoogleWeatherApi
import android.content.Context
import com.weatherwidget.data.local.ApiUsageDao
import com.weatherwidget.data.remote.ApiUsageClassifier
import com.weatherwidget.data.local.AppLogDao
import com.weatherwidget.shared.util.UserRefreshRunner
import com.weatherwidget.data.local.ClimateNormalDao
import com.weatherwidget.data.local.DailyHistoryDao
import com.weatherwidget.data.local.ForecastDao
import com.weatherwidget.data.local.HourlyForecastDao
import com.weatherwidget.data.local.HourlyForecastHistoryDao
import com.weatherwidget.data.local.ObservationDao
import com.weatherwidget.data.local.WeatherDatabase
import com.weatherwidget.data.repository.CurrentTempRepository
import com.weatherwidget.data.repository.CurrentObservationReader
import com.weatherwidget.data.repository.DailyActualsStore
import com.weatherwidget.data.repository.ForecastRepository
import com.weatherwidget.data.repository.NwsForecastMapper
import com.weatherwidget.data.repository.NwsCurrentObservationUpdater
import com.weatherwidget.data.repository.NwsObservationBackfiller
import com.weatherwidget.data.repository.MetarObservationSource
import com.weatherwidget.data.repository.NwsObservationSource
import com.weatherwidget.data.repository.ObservationRepository
import com.weatherwidget.data.repository.PersonalStationWeightProvider
import com.weatherwidget.data.repository.WidgetPersonalStationWeightProvider
import com.weatherwidget.data.model.WeatherSource
import com.weatherwidget.data.remote.NwsApi
import com.weatherwidget.data.remote.OpenMeteoApi
import com.weatherwidget.data.remote.BuiltInApiKeys
import com.weatherwidget.data.remote.OpenWeatherMapApi
import com.weatherwidget.data.remote.WeatherApi
import com.weatherwidget.data.remote.WeatherApiCredentialProvider
import com.weatherwidget.data.remote.SilurianApi
import com.weatherwidget.data.remote.TomorrowIoApi
import com.weatherwidget.data.remote.NominatimApi
import com.weatherwidget.data.remote.IpGeolocationApi
import com.weatherwidget.data.remote.AviationWeatherApi
import com.weatherwidget.data.remote.SynopticApi
import com.weatherwidget.data.remote.WeatherHttpClientDefaults
import com.weatherwidget.data.repository.SharedLocationResolver
import com.weatherwidget.shared.util.TemperatureInterpolator
import com.weatherwidget.data.local.log
import com.weatherwidget.widget.AppLogWidgetStateEventLogger
import com.weatherwidget.widget.CurrentTemperatureResolver
import com.weatherwidget.widget.GpsResampler
import com.weatherwidget.widget.WidgetStateEventLogger
import com.weatherwidget.data.repository.NwsApiDailyActualsFetcher
import com.weatherwidget.widget.WidgetStateManager
import com.weatherwidget.ui.SetupSourceSelector
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import com.weatherwidget.network.FallbackDns
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.json.Json
import javax.inject.Singleton
import dagger.hilt.EntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
interface RepositoryEntryPoint {
    fun forecastRepository(): ForecastRepository
    fun currentTempRepository(): CurrentTempRepository
    fun observationRepository(): ObservationRepository
    fun setupSourceSelector(): SetupSourceSelector

    /** For plain (non-@AndroidEntryPoint) receivers that resample location on system events. */
    fun gpsResampler(): GpsResampler

    /** The app client (usage-counted) for fetches made outside an injected class: the nowcast. */
    fun httpClient(): io.ktor.client.HttpClient

    /**
     * For repaints scheduled by a caller that holds no repository: `WidgetPreemptionSettler`. Without
     * it the graph's observation read is skipped and the widget paints with no actuals.
     */
    fun weatherRepository(): com.weatherwidget.data.repository.WeatherRepository

    /** A tap's in-process one-source forecast refresh, for the widget's plain receivers and handlers. */
    fun tapForecastRefresher(): com.weatherwidget.widget.AndroidTapForecastRefresher

    /** App-owned IO scope for non-blocking work started by plain receivers/coordinators (e.g. user radar refresh). */
    @ApplicationIoScope
    fun applicationIoScope(): CoroutineScope
}

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides
    @Singleton
    @ApplicationIoScope
    fun provideApplicationIoScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Fetches the user asks for from a screen run here, so closing the screen cancels only its
     * waiting (plans/261013-observations-refresh-survives-closing-the-screen.md). The log write is
     * launched: a detach is noticed on the screen's main-thread scope.
     */
    @Provides
    @Singleton
    fun provideUserRefreshRunner(
        appLogDao: AppLogDao,
        @ApplicationIoScope scope: CoroutineScope,
    ): UserRefreshRunner =
        UserRefreshRunner(scope) { tag, message, level -> scope.launch { appLogDao.log(tag, message, level) } }

    @Provides
    @Singleton
    fun provideJson(): Json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    @Provides
    @Singleton
    fun provideHttpClient(
        json: Json,
        apiUsageDao: ApiUsageDao,
        @ApplicationContext context: Context,
    ): HttpClient {
        val fallbackDns = FallbackDns(
            context.getSharedPreferences(FallbackDns.PREFS_NAME, Context.MODE_PRIVATE)
        )
        val connectionPool = okhttp3.ConnectionPool()
        return HttpClient(OkHttp) {
            engine {
                config {
                    dns(fallbackDns)
                    connectionPool(connectionPool)
                    eventListenerFactory {
                        com.weatherwidget.data.remote.HttpPhaseEventListener(
                            onStalledReusedH2 = { connectionPool.evictAll() },
                        )
                    }
                }
            }
            WeatherHttpClientDefaults.install(this, json)
        }.apply {
            WeatherHttpClientDefaults.installApiUsageInterceptor(this) { date, source, endpoint, isError, isQuotaRefusal ->
                apiUsageDao.logCall(
                    date,
                    source,
                    endpoint,
                    isError = isError,
                    isQuotaRefusal = isQuotaRefusal,
                )
            }
        }
    }

    @Provides
    @Singleton
    fun provideWeatherDatabase(
        @ApplicationContext context: Context,
    ): WeatherDatabase = WeatherDatabase.getDatabase(context)

    @Provides
    @Singleton
    fun provideForecastDao(database: WeatherDatabase): ForecastDao = database.forecastDao()

    @Provides
    @Singleton
    fun provideHourlyForecastDao(database: WeatherDatabase): HourlyForecastDao = database.hourlyForecastDao()

    @Provides
    @Singleton
    fun provideHourlyForecastHistoryDao(database: WeatherDatabase): HourlyForecastHistoryDao = database.hourlyForecastHistoryDao()

    @Provides
    @Singleton
    fun provideAppLogDao(database: WeatherDatabase): AppLogDao =
        database.appLogDao().also { dao ->
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
            CurrentTemperatureResolver.dbLogger = { tag, message, level ->
                // Persistence boundary: VERBOSE = high-frequency render/poll trace, ephemeral sinks
                // (logcat) only — never persisted, so the queryable DB log stays sparse. DEBUG+ persist.
                if (level != "VERBOSE") {
                    scope.launch {
                        dao.log(tag, message, level)
                    }
                }
            }
            com.weatherwidget.shared.util.AppLog.install { tag, message, level ->
                if (level != "VERBOSE") {
                    scope.launch {
                        dao.log(tag, message, level)
                    }
                }
            }
        }

    @Provides
    @Singleton
    fun provideClimateNormalDao(database: WeatherDatabase): ClimateNormalDao = database.climateNormalDao()

    @Provides
    @Singleton
    fun provideObservationDao(database: WeatherDatabase): ObservationDao = database.observationDao()

    @Provides
    @Singleton
    fun provideHourlyActualDao(database: WeatherDatabase): com.weatherwidget.data.local.HourlyActualDao =
        database.hourlyActualDao()

    @Provides
    @Singleton
    fun provideApiUsageDao(database: WeatherDatabase): ApiUsageDao = database.apiUsageDao()

    @Provides
    @Singleton
    fun provideDailyHistoryDao(database: WeatherDatabase): DailyHistoryDao = database.dailyHistoryDao()

    @Provides
    @Singleton
    fun providePersonalStationWeightProvider(
        provider: WidgetPersonalStationWeightProvider,
    ): PersonalStationWeightProvider = provider

    @Provides
    @Singleton
    fun provideReducedSignatureStore(
        store: com.weatherwidget.data.repository.PersistedReducedSignatureStore,
    ): com.weatherwidget.shared.actuals.ReducedSignatureStore = store

    @Provides
    @Singleton
    fun provideNwsObservationSource(
        @ApplicationContext context: Context,
        appLogDao: AppLogDao,
        nwsApi: NwsApi,
        metarTextApi: com.weatherwidget.data.remote.NwsMetarTextApi,
        synopticApi: com.weatherwidget.data.remote.SynopticApi,
        aviationWeatherApi: AviationWeatherApi,
    ): NwsObservationSource = NwsObservationSource(context, nwsApi, appLogDao, metarTextApi, synopticApi, aviationWeatherApi)

    /**
     * Raw airport METARs from aviationweather.gov — the app's only station-observation source
     * outside the United States, and one request for every nearby station instead of one each.
     * See plans/260823-aviationweather-metar-transport.md.
     */
    @Provides
    @Singleton
    fun provideMetarObservationSource(
        @ApplicationContext context: Context,
        appLogDao: AppLogDao,
        aviationWeatherApi: AviationWeatherApi,
    ): MetarObservationSource = MetarObservationSource(context, aviationWeatherApi, appLogDao)

    /** Which boot last reconciled NWS rows with METARs (plans/261117-metar-reconcile-once-per-device-boot.md). */
    @Provides
    @Singleton
    fun provideMetarReconcileBootStore(
        @ApplicationContext context: Context,
    ): com.weatherwidget.shared.observations.MetarReconcileBootStore =
        com.weatherwidget.data.repository.AndroidMetarReconcileBootStore(context)

    @Provides
    @Singleton
    fun provideObservationRepository(
        observationDao: ObservationDao,
        currentUpdater: NwsCurrentObservationUpdater,
        backfiller: NwsObservationBackfiller,
        dailyActualsStore: DailyActualsStore,
        currentReader: CurrentObservationReader,
    ): ObservationRepository = ObservationRepository(
        observationDao,
        currentUpdater,
        backfiller,
        dailyActualsStore,
        currentReader,
    )

    @Provides
    @Singleton
    fun provideForecastRepository(
        @ApplicationContext context: Context,
        forecastDao: ForecastDao,
        hourlyForecastDao: HourlyForecastDao,
        hourlyForecastHistoryDao: HourlyForecastHistoryDao,
        appLogDao: AppLogDao,
        nwsApi: NwsApi,
        openMeteoApi: OpenMeteoApi,
        weatherApi: WeatherApi,
        silurianApi: SilurianApi,
        widgetStateManager: WidgetStateManager,
        climateNormalDao: ClimateNormalDao,
        observationDao: ObservationDao,
        dailyHistoryDao: DailyHistoryDao,
        observationRepository: ObservationRepository,
        tomorrowIoApi: TomorrowIoApi,
        openWeatherMapApi: OpenWeatherMapApi,
        googleWeatherApi: GoogleWeatherApi,
        nwsForecastMapper: NwsForecastMapper,
        nwsApiDailyActualsFetcher: NwsApiDailyActualsFetcher,
    ): ForecastRepository = ForecastRepository(
        context, forecastDao, hourlyForecastDao, hourlyForecastHistoryDao, appLogDao,
        nwsApi, openMeteoApi, weatherApi, silurianApi, widgetStateManager, climateNormalDao, observationDao, dailyHistoryDao, observationRepository, tomorrowIoApi, openWeatherMapApi, nwsForecastMapper, nwsApiDailyActualsFetcher,
        googleWeatherApi = googleWeatherApi,
    )

    @Provides
    @Singleton
    fun provideCurrentTempRepository(
        @ApplicationContext context: Context,
        observationDao: ObservationDao,
        appLogDao: AppLogDao,
        nwsApi: NwsApi,
        openMeteoApi: OpenMeteoApi,
        weatherApi: WeatherApi,
        silurianApi: SilurianApi,
        widgetStateManager: WidgetStateManager,
        dailyHistoryDao: DailyHistoryDao,
        observationRepository: ObservationRepository,
        tomorrowIoApi: TomorrowIoApi,
        openWeatherMapApi: OpenWeatherMapApi,
        googleWeatherApi: GoogleWeatherApi,
        httpClient: HttpClient,
        aviationWeatherApi: AviationWeatherApi,
    ): CurrentTempRepository = CurrentTempRepository(
        context, observationDao, appLogDao,
        nwsApi, openMeteoApi, weatherApi, widgetStateManager, dailyHistoryDao, observationRepository, tomorrowIoApi, openWeatherMapApi,
        radarNowSampler = com.weatherwidget.shared.observations.RadarNowSampler(
            httpClient,
            com.weatherwidget.data.repository.AndroidRadarNowStore(context),
            // Past frames for the radar rain labels (plans/261129-radar-observed-rain-history.md).
            com.weatherwidget.data.repository.AndroidRadarFrameStore(
                com.weatherwidget.data.local.WeatherDatabase.getDatabase(context).radarFrameDao(),
                observationDao,
            ),
        ),
        tafRefreshRunner = com.weatherwidget.shared.fog.TafRefreshRunner(
            aviationWeatherApi,
            com.weatherwidget.data.repository.AndroidTafStore(context),
        ),
    )

    @Provides
    @Singleton
    fun provideWidgetStateManager(
        @ApplicationContext context: Context,
        eventLogger: WidgetStateEventLogger,
    ): WidgetStateManager = WidgetStateManager(context, eventLogger)

    @Provides
    @Singleton
    fun provideWidgetStateEventLogger(
        appLogDao: AppLogDao,
        @ApplicationIoScope scope: CoroutineScope,
    ): WidgetStateEventLogger = AppLogWidgetStateEventLogger(appLogDao, scope)

    @Provides
    @Singleton
    fun provideNwsApi(
        httpClient: HttpClient,
        json: Json,
    ): NwsApi = NwsApi(httpClient, json)

    @Provides
    @Singleton
    fun provideOpenMeteoApi(
        httpClient: HttpClient,
        json: Json,
    ): OpenMeteoApi = OpenMeteoApi(httpClient, json)

    @Provides
    @Singleton
    fun provideOpenWeatherMapApi(
        httpClient: HttpClient,
        json: Json,
        widgetStateManager: WidgetStateManager,
    ): OpenWeatherMapApi = OpenWeatherMapApi(httpClient, json) { 
        BuiltInApiKeys.effectiveKey(WeatherSource.OPEN_WEATHER_MAP, widgetStateManager)
    }

    @Provides
    @Singleton
    fun provideWeatherApi(
        httpClient: HttpClient,
        json: Json,
        credentialProvider: WeatherApiCredentialProvider,
    ): WeatherApi = WeatherApi(httpClient, json) {
        credentialProvider.get()
    }

    /** Shared provider retrieves weather.gov's public browser token. */
    @Provides
    @Singleton
    fun provideSynopticApi(
        httpClient: HttpClient,
        json: Json,
    ): SynopticApi = SynopticApi(
        httpClient,
        json,
        mesoTokenApi = com.weatherwidget.data.remote.MesoTokenApi(httpClient),
    )

    @Provides
    @Singleton
    fun provideSilurianApi(
        httpClient: HttpClient,
        json: Json,
        widgetStateManager: WidgetStateManager,
    ): SilurianApi = SilurianApi(httpClient, json) { 
        BuiltInApiKeys.effectiveKey(WeatherSource.SILURIAN, widgetStateManager)
    }

    @Provides
    @Singleton
    fun provideTomorrowIoApi(
        httpClient: HttpClient,
        json: Json,
        widgetStateManager: WidgetStateManager,
    ): TomorrowIoApi = TomorrowIoApi(httpClient, json) { 
        BuiltInApiKeys.effectiveKey(WeatherSource.TOMORROW_IO, widgetStateManager)
    }

    @Provides
    @Singleton
    fun provideGoogleWeatherApi(
        httpClient: HttpClient,
        json: Json,
        widgetStateManager: WidgetStateManager,
        appLogDao: AppLogDao,
    ): GoogleWeatherApi = GoogleWeatherApi(
        httpClient,
        json,
        onRequest = { appLogDao.log("GOOGLE_REQUEST", it, "INFO") },
    ) {
        BuiltInApiKeys.effectiveKey(WeatherSource.GOOGLE_WEATHER, widgetStateManager)
    }

    @Provides
    @Singleton
    fun provideNominatimApi(
        httpClient: HttpClient,
        json: Json,
    ): NominatimApi = NominatimApi(httpClient, json)

    @Provides
    @Singleton
    fun provideIpGeolocationApi(
        httpClient: HttpClient,
        json: Json,
    ): IpGeolocationApi = IpGeolocationApi(httpClient, json)

    @Provides
    @Singleton
    fun provideGoogleGeocodingApi(
        httpClient: HttpClient,
        json: Json,
        widgetStateManager: WidgetStateManager,
    ): com.weatherwidget.data.remote.GoogleGeocodingApi =
        com.weatherwidget.data.remote.GoogleGeocodingApi(httpClient, json) {
            BuiltInApiKeys.effectiveKey(WeatherSource.GOOGLE_WEATHER, widgetStateManager).orEmpty()
        }

    @Provides
    @Singleton
    fun provideSharedLocationResolver(
        nominatimApi: NominatimApi,
        ipGeolocationApi: IpGeolocationApi,
        googleGeocodingApi: com.weatherwidget.data.remote.GoogleGeocodingApi,
    ): SharedLocationResolver = SharedLocationResolver(nominatimApi, ipGeolocationApi, googleGeocodingApi)

    @Provides
    @Singleton
    fun provideGpsResampler(
        appLogDao: AppLogDao,
        sharedLocationResolver: SharedLocationResolver,
    ): GpsResampler = GpsResampler(appLogDao, sharedLocationResolver)
}
