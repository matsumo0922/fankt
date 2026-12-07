package me.matsumo.fankt.fanbox.transport.ktor

import io.github.aakira.napier.Napier
import io.ktor.client.HttpClient
import io.ktor.client.request.headers
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import me.matsumo.fankt.fanbox.FanboxException
import me.matsumo.fankt.fanbox.FanboxLogLevel
import me.matsumo.fankt.fanbox.endpoint.FanboxHttpMethod
import me.matsumo.fankt.fanbox.endpoint.RequestDescriptor
import me.matsumo.fankt.fanbox.pop.FanboxPopAttempt
import me.matsumo.fankt.fanbox.pop.FanboxPopError
import me.matsumo.fankt.fanbox.pop.FanboxPopHandler
import me.matsumo.fankt.fanbox.pop.FanboxPopResolution
import me.matsumo.fankt.fanbox.pop.popErrorOf
import me.matsumo.fankt.fanbox.response.FanboxFailureInterpreter
import me.matsumo.fankt.fanbox.transport.FanboxCredentialBehavior
import me.matsumo.fankt.fanbox.transport.FanboxRawResponse
import me.matsumo.fankt.fanbox.transport.FanboxRequestExecutor
import me.matsumo.fankt.fanbox.transport.InvalidRequestDescriptorException
import me.matsumo.fankt.fanbox.transport.TrustedFanboxEndpoint
import kotlin.time.Clock

/**
 * 信頼済み endpoint の descriptor を Ktor で実行する。
 *
 * [popHandler] がある場合、API が PoP を求めて返した 403 に対して PoP の手続きを行い、元のリクエストを 1 回だけ再送する。
 * 手続きが失敗した場合と、再送でも 403 が返った場合は、元の 403 を [FanboxException.Forbidden] として投げる。
 */
// PoP の再送の状態を、リダイレクトと同じループの中で扱うため。
@Suppress("TooManyFunctions")
internal class KtorFanboxRequestExecutor(
    internal val client: HttpClient,
    private val logLevel: FanboxLogLevel = FanboxLogLevel.NONE,
    private val popHandler: FanboxPopHandler? = null,
    private val additionalHeaders: suspend (RequestDescriptor) -> Headers = { Headers.Empty },
    private val nowEpochMilliseconds: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
) : FanboxRequestExecutor {

    init {
        require(maxRedirects >= 0) { "maxRedirects must not be negative" }
    }

    override suspend fun execute(descriptor: RequestDescriptor): FanboxRawResponse {
        val validated = FanboxDescriptorValidator.validate(descriptor)
        when (validated.policy.credentialBehavior) {
            FanboxCredentialBehavior.SHARED_FANBOX_AUTHENTICATION -> Unit
        }
        return try {
            executeValidated(
                descriptor = descriptor,
                policy = validated.policy,
                initialUrl = validated.url,
                initialMethod = validated.method,
            )
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: FanboxException) {
            throw failure
        } catch (failure: InvalidRequestDescriptorException) {
            throw failure
        } catch (failure: IOException) {
            throw FanboxFailureInterpreter.network(
                endpoint = descriptor.endpointId.value,
                cause = failure,
            )
        }
    }

    private suspend fun executeValidated(
        descriptor: RequestDescriptor,
        policy: TrustedFanboxEndpoint,
        initialUrl: Url,
        initialMethod: FanboxHttpMethod,
    ): FanboxRawResponse {
        var url = initialUrl
        var method = initialMethod
        var redirectCount = 0
        var isPopRetried = false
        // 手続きの後に再送したリクエストの結果を、手続きの結果と合わせて通知するまで保持する。
        var pendingAttempt: FanboxPopAttempt? = null

        while (true) {
            val popGeneration = popHandler?.generation ?: 0L
            val outcome = runCatching {
                send(
                    descriptor = descriptor,
                    policy = policy,
                    url = url,
                    method = method,
                    redirectCount = redirectCount,
                )
            }.onFailure { failure ->
                // キャンセルは再送の失敗ではないため、再送の結果として通知しない。
                if (failure !is CancellationException) pendingAttempt?.let { attempt -> reportRetry(attempt, (failure as? FanboxException)?.statusCode) }
            }.getOrThrow()

            when (outcome) {
                is ResponseOutcome.Complete -> {
                    pendingAttempt?.let { attempt -> reportRetry(attempt, outcome.response.statusCode) }
                    return outcome.response
                }

                is ResponseOutcome.Redirect -> {
                    url = outcome.url
                    method = outcome.method
                    redirectCount += 1
                }

                is ResponseOutcome.PopRequired -> {
                    pendingAttempt?.let { attempt -> reportRetry(attempt, outcome.failure.statusCode) }
                    pendingAttempt = resolvePop(
                        endpoint = descriptor.endpointId.value,
                        outcome = outcome,
                        isPopRetried = isPopRetried,
                        popGeneration = popGeneration,
                    )
                    isPopRetried = true
                }
            }
        }
    }

    private suspend fun send(
        descriptor: RequestDescriptor,
        policy: TrustedFanboxEndpoint,
        url: Url,
        method: FanboxHttpMethod,
        redirectCount: Int,
    ): ResponseOutcome = client.prepareRequest(url) {
        this.method = method.toKtorMethod()
        headers.appendAll(additionalHeaders(descriptor))
        if (method == FanboxHttpMethod.POST) {
            descriptor.jsonBody?.let { body ->
                setBody(TextContent(body, ContentType.Application.Json))
            }
        }
    }.execute { response ->
        readResponse(
            descriptor = descriptor,
            policy = policy,
            url = url,
            redirectCount = redirectCount,
            response = response,
        )
    }

    /**
     * PoP の手続きを行い、再送してよければ、再送の結果と合わせて通知する手続きの結果を返す。再送しない場合は元の 403 を投げる。
     *
     * 手続きを繰り返さずに別の手続きの成功を使って再送する場合は `null` を返す。
     */
    private suspend fun resolvePop(
        endpoint: String,
        outcome: ResponseOutcome.PopRequired,
        isPopRetried: Boolean,
        popGeneration: Long,
    ): FanboxPopAttempt? {
        val handler = popHandler ?: throw outcome.failure

        if (isPopRetried || handler.isInsideProcedure()) throw outcome.failure

        val resolution = handler.resolve(
            endpoint = endpoint,
            requiredError = outcome.error,
            observedGeneration = popGeneration,
        )

        return when (resolution) {
            is FanboxPopResolution.Performed -> {
                if (!resolution.attempt.isAccepted) {
                    handler.report(resolution.attempt)
                    throw outcome.failure
                }
                resolution.attempt
            }

            FanboxPopResolution.Reused -> null

            FanboxPopResolution.Skipped -> throw outcome.failure
        }
    }

    private fun reportRetry(attempt: FanboxPopAttempt, statusCode: Int?) {
        val completed = attempt.copy(retryStatusCode = statusCode)

        popHandler?.report(completed)
    }

    private suspend fun readResponse(
        descriptor: RequestDescriptor,
        policy: TrustedFanboxEndpoint,
        url: Url,
        redirectCount: Int,
        response: HttpResponse,
    ): ResponseOutcome {
        val method = policy.method
        if (response.status.isHandledRedirect()) {
            if (method == FanboxHttpMethod.POST) {
                throw InvalidRequestDescriptorException("FANBOX POST redirects are not supported")
            }
            if (redirectCount >= maxRedirects) {
                throw InvalidRequestDescriptorException("FANBOX redirect limit exceeded")
            }
            return ResponseOutcome.Redirect(
                url = FanboxDescriptorValidator.validateRedirect(
                    currentUrl = url,
                    location = response.headers[HttpHeaders.Location],
                    redirectedMethod = method,
                    policy = policy,
                ),
                method = method,
            )
        }

        if (!response.status.isSuccess()) {
            val rawBody = response.diagnosticBodyOrNull()
            val failure = FanboxFailureInterpreter.httpFailure(
                endpoint = descriptor.endpointId.value,
                statusCode = response.status.value,
                rawBody = rawBody,
                retryAfter = response.headers[HttpHeaders.RetryAfter],
                nowEpochMilliseconds = nowEpochMilliseconds(),
            )
            if (logLevel != FanboxLogLevel.NONE) {
                failure.rawBody?.let { fragment -> Napier.d { "FANBOX response: $fragment" } }
            }

            // 診断用に切り詰める前の本文から読む。切り詰めた本文は JSON として読めないことがある。
            val popError = popErrorOf(rawBody)?.takeIf { error -> response.status == HttpStatusCode.Forbidden && error != FanboxPopError.OTHER }
            if (popHandler != null && popError != null) return ResponseOutcome.PopRequired(failure, popError)

            throw failure
        }

        return ResponseOutcome.Complete(
            response = FanboxRawResponse(
                statusCode = response.status.value,
                headers = response.headers.entries().associate { (name, values) -> name to values.toList() },
                bodyText = response.bodyAsText(),
            ),
        )
    }

    private sealed interface ResponseOutcome {
        /** 本文の読み取りが完了したレスポンス。 */
        data class Complete(val response: FanboxRawResponse) : ResponseOutcome

        /** 検証済みのリダイレクト先と HTTP メソッド。 */
        data class Redirect(val url: Url, val method: FanboxHttpMethod) : ResponseOutcome

        /** PoP を求める 403。[failure] は PoP で解決できなかったときに投げる元の 403。 */
        data class PopRequired(val failure: FanboxException, val error: FanboxPopError) : ResponseOutcome
    }

    private fun FanboxHttpMethod.toKtorMethod(): HttpMethod = when (this) {
        FanboxHttpMethod.GET -> HttpMethod.Get
        FanboxHttpMethod.POST -> HttpMethod.Post
    }

    /**
     * Reads a failed response body for diagnostics only. A transport failure while reading the body
     * of an already received non-success response keeps the status-based failure classification
     * instead of degrading it to a network failure.
     */
    private suspend fun HttpResponse.diagnosticBodyOrNull(): String? = try {
        bodyAsText()
    } catch (failure: CancellationException) {
        throw failure
    } catch (_: IOException) {
        null
    }

    private fun HttpStatusCode.isHandledRedirect(): Boolean = value in HANDLED_REDIRECT_STATUS_CODES

    private companion object {
        const val DEFAULT_MAX_REDIRECTS = 5

        val HANDLED_REDIRECT_STATUS_CODES = setOf(
            HttpStatusCode.MovedPermanently.value,
            HttpStatusCode.Found.value,
            HttpStatusCode.TemporaryRedirect.value,
            HttpStatusCode.PermanentRedirect.value,
        )
    }
}
