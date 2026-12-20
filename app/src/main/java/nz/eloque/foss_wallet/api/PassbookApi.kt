package nz.eloque.foss_wallet.api

import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.request
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.URLBuilder
import io.ktor.http.contentType
import io.ktor.http.takeFrom
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.IOException
import nz.eloque.foss_wallet.model.PassWebService
import nz.eloque.foss_wallet.persistence.loader.InvalidPassException
import nz.eloque.foss_wallet.persistence.loader.PassUpdateLimits
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class PassbookApi(
    client: HttpClient = HttpClient(OkHttp),
) {
    private val client =
        client.config {
            followRedirects = false
            install(HttpTimeout) {
                connectTimeoutMillis = TIMEOUT_MILLIS
                socketTimeoutMillis = TIMEOUT_MILLIS
            }
        }

    suspend fun getUpdated(
        service: PassWebService,
        registered: Boolean = false,
        onRegistered: suspend () -> Unit = {},
    ): UpdateResult {
        val first = fetch(service)
        // Some issuers gate the pass behind device registration and answer 204 until the device is registered.
        return if (first !is FetchOutcome.NeedsRegistration || registered || !register(service)) {
            first.toUpdateResult()
        } else {
            onRegistered()
            fetch(service).toUpdateResult()
        }
    }

    /**
     * Registers this device for the given pass using the PassKit web service protocol.
     */
    suspend fun register(service: PassWebService): Boolean {
        // There is no APNs token, issuers that validate the push token format will reject the registration.
        val body = JSONObject().put("pushToken", service.deviceId.toString()).toString()
        return succeeds(HttpMethod.Post, service, body, 200, 201)
    }

    /**
     * Unregisters this device for the given pass using the PassKit web service protocol.
     */
    suspend fun unregister(service: PassWebService): Boolean = succeeds(HttpMethod.Delete, service, null, 200)

    private suspend fun fetch(service: PassWebService): FetchOutcome {
        val url = service.apiUrl("passes/${service.passTypeIdentifier}/${service.serialNumber}")
        return try {
            fetchResponse(url, service.authToken)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            if (e is HttpRequestTimeoutException || e is ConnectTimeoutException || e is SocketTimeoutException) {
                Log.i(TAG, "Timed out reaching pass api")
                FetchOutcome.Result(UpdateResult.Failed(FailureReason.Timeout))
            } else {
                Log.i(TAG, "Failed to reach pass api")
                FetchOutcome.Result(UpdateResult.Failed(FailureReason.Exception(e)))
            }
        }
    }

    private suspend fun fetchResponse(
        url: String,
        authToken: String,
    ): FetchOutcome {
        var nextUrl = url
        var authorized = true
        var redirects = 0
        while (true) {
            var redirectUrl: String? = null
            val outcome =
                client
                    .prepareGet(nextUrl) {
                        if (authorized) header(HttpHeaders.Authorization, "ApplePass $authToken")
                    }.execute { response ->
                        val location = response.headers[HttpHeaders.Location]
                        if (response.status.value in REDIRECT_CODES && location != null && redirects < MAX_REDIRECTS) {
                            // Issuers redirect to storage like S3 that rejects requests carrying the PassKit Authorization header.
                            redirectUrl = URLBuilder(response.request.url).takeFrom(location).build().toString()
                            null
                        } else {
                            handleResponse(response)
                        }
                    }
            if (outcome != null) return outcome
            nextUrl = checkNotNull(redirectUrl) { "Redirect target missing" }
            authorized = false
            redirects++
        }
    }

    private suspend fun handleResponse(response: HttpResponse): FetchOutcome =
        when (val status = response.status.value) {
            204 -> {
                FetchOutcome.NeedsRegistration
            }

            200 -> {
                when (val body = readBoundedBody(response)) {
                    BoundedBody.Empty -> FetchOutcome.Result(UpdateResult.NotUpdated)
                    is BoundedBody.Bytes -> FetchOutcome.Result(UpdateResult.Success(UpdateContent.Downloaded(body.bytes)))
                    BoundedBody.TooLarge ->
                        FetchOutcome.Result(
                            UpdateResult.Failed(
                                FailureReason.Exception(InvalidPassException(IllegalArgumentException("Pass response is too large"))),
                            ),
                        )
                }
            }

            304 -> {
                FetchOutcome.Result(UpdateResult.NotUpdated)
            }

            401, 403 -> {
                FetchOutcome.Result(UpdateResult.Failed(FailureReason.Forbidden))
            }

            else -> {
                val retryAfter = response.headers[HttpHeaders.RetryAfter] != null
                FetchOutcome.Result(UpdateResult.Failed(FailureReason.Status(status, retryAfter)))
            }
        }

    private suspend fun readBoundedBody(response: HttpResponse): BoundedBody {
        val declaredLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declaredLength != null && declaredLength > PassUpdateLimits.MAX_DOWNLOAD_BYTES) {
            return BoundedBody.TooLarge
        }
        val channel = response.bodyAsChannel()
        val initialCapacity =
            declaredLength
                ?.takeIf { it in 0..PassUpdateLimits.MAX_DOWNLOAD_BYTES }
                ?.coerceAtMost(INITIAL_BUFFER_LIMIT)
                ?.toInt() ?: 32
        val output = ByteArrayOutputStream(initialCapacity)
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = channel.readAvailable(buffer, 0, buffer.size)
            if (read == -1) break
            if (read == 0) continue
            total += read
            if (total > PassUpdateLimits.MAX_DOWNLOAD_BYTES) {
                return BoundedBody.TooLarge
            }
            output.write(buffer, 0, read)
        }
        return if (output.size() == 0) BoundedBody.Empty else BoundedBody.Bytes(output.toByteArray())
    }

    private suspend fun succeeds(
        method: HttpMethod,
        service: PassWebService,
        body: String?,
        vararg successCodes: Int,
    ): Boolean {
        val url = service.apiUrl("devices/${service.deviceId}/registrations/${service.passTypeIdentifier}/${service.serialNumber}")
        return try {
            val status =
                client
                    .prepareRequest(url) {
                        this.method = method
                        header(HttpHeaders.Authorization, "ApplePass ${service.authToken}")
                        if (body != null) {
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }
                    }.execute { response -> response.status.value }
            (status in successCodes).also { success ->
                if (!success) Log.i(TAG, "${method.value} $url returned $status")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            Log.i(TAG, "${method.value} $url failed", e)
            false
        }
    }

    private fun PassWebService.apiUrl(path: String): String = "$url/$API_VERSION/$path"

    private sealed interface BoundedBody {
        data object Empty : BoundedBody

        data object TooLarge : BoundedBody

        class Bytes(
            val bytes: ByteArray,
        ) : BoundedBody
    }

    private sealed interface FetchOutcome {
        fun toUpdateResult(): UpdateResult = (this as? Result)?.result ?: UpdateResult.NotUpdated

        data class Result(
            val result: UpdateResult,
        ) : FetchOutcome

        data object NeedsRegistration : FetchOutcome
    }

    companion object {
        private const val TAG = "PassbookApi"
        private const val API_VERSION = "v1"
        private const val MAX_REDIRECTS = 5
        private const val TIMEOUT_MILLIS = 10_000L
        private const val INITIAL_BUFFER_LIMIT = 64L * 1024
        private val REDIRECT_CODES = setOf(300, 301, 302, 303, 307, 308)
    }
}
