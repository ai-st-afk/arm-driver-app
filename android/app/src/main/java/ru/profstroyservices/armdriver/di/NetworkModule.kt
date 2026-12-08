package ru.profstroyservices.armdriver.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.Retrofit
import ru.profstroyservices.armdriver.BuildConfig
import ru.profstroyservices.armdriver.data.diagnostics.DiagnosticHttpInterceptor
import ru.profstroyservices.armdriver.data.diagnostics.DiagnosticJournal
import ru.profstroyservices.armdriver.data.network.GatewayApi
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Provides
    @Singleton
    fun provideAuthInterceptor(): Interceptor = Interceptor { chain ->
        if (chain.request().url.encodedPath.contains("/api/support/")) {
            return@Interceptor chain.proceed(chain.request())
        }
        val request = chain.request().newBuilder()
            .addHeader("X-Auth-Token", BuildConfig.GATEWAY_MOBILE_TOKEN)
        if (BuildConfig.APPLICATION_ID.endsWith(".test3")) {
            request.header("X-Client-Application-Id", BuildConfig.APPLICATION_ID)
        }
        chain.proceed(request.build())
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(authInterceptor: Interceptor, journal: DiagnosticJournal): OkHttpClient {
        val logging = HttpLoggingInterceptor().apply {
            level = if (BuildConfig.DEBUG) {
                HttpLoggingInterceptor.Level.BASIC
            } else {
                HttpLoggingInterceptor.Level.NONE
            }
        }
        return OkHttpClient.Builder()
            .addInterceptor(authInterceptor)
            .addInterceptor(DiagnosticHttpInterceptor(journal))
            .addInterceptor { chain ->
                if (chain.request().url.encodedPath.contains("/api/support/")) {
                    chain.proceed(chain.request())
                } else {
                    logging.intercept(chain)
                }
            }
            .build()
    }

    @Provides
    @Singleton
    fun provideRetrofit(client: OkHttpClient, json: Json): Retrofit {
        val baseUrl = BuildConfig.GATEWAY_BASE_URL.let {
            if (it.endsWith("/")) it else "$it/"
        }
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json; charset=UTF-8".toMediaType()))
            .build()
    }

    @Provides
    @Singleton
    fun provideGatewayApi(retrofit: Retrofit): GatewayApi = retrofit.create(GatewayApi::class.java)
}
