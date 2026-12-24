package org.anudip.studentcare.data.remote

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.anudip.studentcare.BuildConfig
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.IOException
import java.util.concurrent.TimeUnit

class BackendProxyBlockedException(message: String) : IOException(message)

object NetworkModule {

    private val httpsOnlyInterceptor = Interceptor { chain ->
        val request = chain.request()
        if (!request.url.isHttps) {
            throw IOException("Blocked insecure non-HTTPS request.")
        }
        val response = chain.proceed(request)
        if (!response.request.url.isHttps) {
            response.close()
            throw IOException("Blocked insecure redirect to non-HTTPS URL.")
        }
        response
    }

    val publicHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .addInterceptor(httpsOnlyInterceptor)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun createApiService(tokenProvider: () -> String?): AnudipApiService? {
        val rawBaseUrl = BuildConfig.API_BASE_URL.trim()
        if (rawBaseUrl.isBlank() || !rawBaseUrl.startsWith("https://", ignoreCase = true)) {
            return null
        }

        val authAndJsonGuardInterceptor = Interceptor { chain ->
            val original = chain.request()
            if (!original.url.isHttps) {
                throw IOException("Blocked insecure non-HTTPS API request.")
            }
            val token = tokenProvider()
            val requestBuilder = original.newBuilder()
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
            if (!token.isNullOrBlank()) {
                requestBuilder.header("Authorization", "Bearer $token")
            }
            val response = chain.proceed(requestBuilder.build())
            val contentType = response.header("Content-Type").orEmpty().lowercase()
            if (response.isRedirect || contentType.contains("text/html")) {
                response.close()
                throw BackendProxyBlockedException(
                    "Backend returned an HTML/redirect page instead of JSON."
                )
            }
            response
        }

        val loggingInterceptor = HttpLoggingInterceptor().apply {
            level = if (BuildConfig.DEBUG) {
                HttpLoggingInterceptor.Level.BASIC
            } else {
                HttpLoggingInterceptor.Level.NONE
            }
        }

        val okHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(authAndJsonGuardInterceptor)
            .addInterceptor(loggingInterceptor)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()

        val baseUrl = if (rawBaseUrl.endsWith("/")) {
            rawBaseUrl
        } else {
            "$rawBaseUrl/"
        }

        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(AnudipApiService::class.java)
    }
}
