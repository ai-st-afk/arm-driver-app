package ru.profstroyservices.armdriver.data.diagnostics

import android.os.SystemClock
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.util.UUID

internal class DiagnosticHttpInterceptor(private val journal: DiagnosticJournal) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val segments = original.url.pathSegments
        val route = segments.dropWhile { it != "api" }.joinToString("/")
        if (route == DIAGNOSTICS_PATH || route.startsWith("api/support/")) return chain.proceed(original)
        val routeName = when (route) {
            "api/mobile/assignments", "api/mobile/events", "api/mobile/documents", "api/mobile/devices",
            "api/mobile/app/latest", "api/mobile/app/download" -> route
            else -> when {
                route.startsWith("api/mobile/assignments/") -> "api/mobile/assignments/{id}"
                route.startsWith("api/mobile/drivers/") -> "api/mobile/drivers/{id}"
                else -> "other"
            }
        }
        val id = UUID.randomUUID().toString()
        val request = original.newBuilder().header("X-Request-ID", id).build()
        val start = SystemClock.elapsedRealtime()
        journal.note("http.started", "request_id" to id, "route" to routeName, "method" to request.method)
        return try {
            chain.proceed(request).also { response ->
                journal.note("http.finished", "request_id" to id, "route" to routeName,
                    "status" to response.code, "duration_ms" to SystemClock.elapsedRealtime() - start)
            }
        } catch (error: IOException) {
            journal.note("http.failed", "request_id" to id, "route" to routeName,
                "exception" to error.javaClass.simpleName, "duration_ms" to SystemClock.elapsedRealtime() - start)
            throw error
        }
    }
}
