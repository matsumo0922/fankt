package me.matsumo.fankt.fanbox.pop

import io.github.aakira.napier.Napier
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import me.matsumo.fankt.fanbox.FanboxException
import kotlin.concurrent.Volatile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * API が PoP を求めて返した 403 に対し、FANBOX の Web 版と同じ手順で鍵の登録か署名の検証を行う。
 *
 * 手順の選び方は Web 版に合わせる。`pop_signature_required` で保存済みの鍵があれば `pop.verifySignature` を送り、
 * それ以外は保存済みの鍵か新しい鍵で `pop.registerKey` を送る。Web 版と違い、`pop.verifySignature` が 400 か 403 で
 * 拒否された場合は、同じ鍵で `pop.registerKey` に 1 回だけ切り替える。アカウントの切り替えなどで、
 * 保存済みの鍵がこのアカウントに登録されていない場合を救うため。
 *
 * 同時に届いた 403 は [Mutex] で 1 回の手続きにまとめる。手続きは [generation] を進め、待っていたリクエストは
 * 自分が送った後に手続きが終わっていれば、手続きを繰り返さずにその結果を使う。失敗した手続きの後は
 * [cooldown] の間、手続きを始めずに元の 403 を返し、`pop.*` を連打しない。
 */
// 失敗の経路ごとに記録の値を分けるため、分岐が多い。
@Suppress("TooManyFunctions")
internal class FanboxPopHandler(
    private val client: HttpClient,
    private val keyStore: FanboxPopKeyStore,
    private val csrfToken: suspend () -> String?,
    private val refreshCsrfToken: suspend () -> Unit,
    private val eventListener: (FanboxPopAttempt) -> Unit,
    private val nowEpochMilliseconds: () -> Long,
    private val timeout: Duration = 30.seconds,
    private val cooldown: Duration = 60.seconds,
) {
    private val mutex = Mutex()

    /** 終わった手続きの数。リクエストを送る前に読み、手続きが重複していないかの判定に使う。 */
    @Volatile
    var generation: Long = 0
        private set

    @Volatile
    private var isLastAccepted = false

    private var cooldownUntilEpochMilliseconds = 0L

    private val FanboxPopStep.path: String
        get() = when (this) {
            FanboxPopStep.CREATE_CHALLENGE -> "pop.createChallenge"
            FanboxPopStep.REGISTER_KEY -> "pop.registerKey"
            FanboxPopStep.VERIFY_SIGNATURE -> "pop.verifySignature"
        }

    /** 実行中の coroutine が PoP の手続きの中にあるか。手続きの中で取り直す CSRF token のリクエストで、PoP に入らないため。 */
    suspend fun isInsideProcedure(): Boolean = currentCoroutineContext()[PopProcedureElement] != null

    /**
     * [endpoint] への 403 が求めた PoP の手続きを行う。
     *
     * [observedGeneration] はそのリクエストを送る前に読んだ [generation]。
     */
    suspend fun resolve(
        endpoint: String,
        requiredError: FanboxPopError,
        observedGeneration: Long,
    ): FanboxPopResolution = mutex.withLock {
        if (generation != observedGeneration) {
            return@withLock if (isLastAccepted) FanboxPopResolution.Reused else FanboxPopResolution.Skipped
        }
        if (nowEpochMilliseconds() < cooldownUntilEpochMilliseconds) {
            return@withLock FanboxPopResolution.Skipped
        }

        val recorder = PopAttemptRecorder(endpoint, requiredError)
        val attempt = withContext(PopProcedureElement()) {
            withTimeoutOrNull(timeout) { perform(recorder) }
        } ?: recorder.finish(FanboxPopFailure.TIMEOUT)

        generation += 1
        isLastAccepted = attempt.isAccepted
        if (!attempt.isAccepted) cooldownUntilEpochMilliseconds = nowEpochMilliseconds() + cooldown.inWholeMilliseconds

        FanboxPopResolution.Performed(attempt)
    }

    /** 手続きと、その後に再送した元のリクエストの結果を通知する。listener の例外は記録だけして呼び出し元へ伝えない。 */
    fun report(attempt: FanboxPopAttempt) {
        try {
            eventListener(attempt)
        } catch (failure: CancellationException) {
            throw failure
        } catch (
            // listener は呼び出し側の実装で、どんな例外も投げうる。PoP の結果の通知で API の呼び出しを失敗させない。
            @Suppress("TooGenericExceptionCaught") failure: Exception,
        ) {
            Napier.w(failure) { "FANBOX PoP event listener failed." }
        }
    }

    private suspend fun perform(recorder: PopAttemptRecorder): FanboxPopAttempt {
        if (!ensureCsrfToken(recorder)) return recorder.finish(FanboxPopFailure.CSRF_UNAVAILABLE)

        val storedKey = loadKey(recorder)
        val prefersVerify = recorder.requiredError == FanboxPopError.SIGNATURE_REQUIRED && storedKey != null

        if (!prefersVerify) {
            val key = storedKey ?: createKey(recorder, FanboxPopKeyState.CREATED) ?: return recorder.finish(FanboxPopFailure.KEY_UNAVAILABLE)

            return register(recorder, key, isFreshKey = storedKey == null)
        }

        return when (val outcome = submit(recorder, FanboxPopStep.VERIFY_SIGNATURE, storedKey)) {
            StepOutcome.Accepted -> recorder.finish()
            is StepOutcome.Rejected -> if (outcome.allowsRegistration) register(recorder, storedKey, isFreshKey = false) else recorder.finish()
            StepOutcome.KeyFailed -> registerWithRecreatedKey(recorder)
            is StepOutcome.Failed -> recorder.finish(outcome.failure)
        }
    }

    private suspend fun register(
        recorder: PopAttemptRecorder,
        key: FanboxPopKey,
        isFreshKey: Boolean,
    ): FanboxPopAttempt = when (val outcome = submit(recorder, FanboxPopStep.REGISTER_KEY, key)) {
        StepOutcome.Accepted, is StepOutcome.Rejected -> recorder.finish()
        StepOutcome.KeyFailed -> if (isFreshKey) recorder.finish(FanboxPopFailure.KEY_UNAVAILABLE) else registerWithRecreatedKey(recorder)
        is StepOutcome.Failed -> recorder.finish(outcome.failure)
    }

    private suspend fun registerWithRecreatedKey(recorder: PopAttemptRecorder): FanboxPopAttempt {
        val key = createKey(recorder, FanboxPopKeyState.RECREATED) ?: return recorder.finish(FanboxPopFailure.KEY_UNAVAILABLE)

        return register(recorder, key, isFreshKey = true)
    }

    private suspend fun ensureCsrfToken(recorder: PopAttemptRecorder): Boolean {
        if (!csrfToken().isNullOrEmpty()) return true

        recorder.isCsrfTokenRefreshed = true
        try {
            refreshCsrfToken()
        } catch (failure: FanboxException) {
            Napier.w(failure) { "FANBOX PoP could not refresh the CSRF token." }
            return false
        }

        return !csrfToken().isNullOrEmpty()
    }

    private suspend fun loadKey(recorder: PopAttemptRecorder): FanboxPopKey? {
        val key = runKeyOperation("load") { keyStore.load() }

        if (key != null) recorder.keyState = FanboxPopKeyState.LOADED

        return key
    }

    private suspend fun createKey(recorder: PopAttemptRecorder, state: FanboxPopKeyState): FanboxPopKey? {
        // 読めない鍵や署名できない鍵が残ると、次の手続きでも同じ失敗を繰り返すため、作る前に消す。
        if (state == FanboxPopKeyState.RECREATED) runKeyOperation("delete") { keyStore.delete() }

        val key = runKeyOperation("create") { keyStore.create() }
        recorder.keyState = if (key != null) state else FanboxPopKeyState.UNAVAILABLE

        return key
    }

    private suspend fun submit(
        recorder: PopAttemptRecorder,
        step: FanboxPopStep,
        key: FanboxPopKey,
    ): StepOutcome {
        val challenge = when (val outcome = createChallenge(recorder)) {
            is ChallengeOutcome.Created -> outcome.challenge
            is ChallengeOutcome.Failed -> return outcome.outcome
        }
        val signature = runKeyOperation("sign") { derToRawEcdsaSignature(key.signDer(popSigningMessageOf(challenge))) }
            ?: return StepOutcome.KeyFailed
        val body = popRequestBodyOf(
            signature = signature,
            publicKey = key.publicKey.takeIf { step == FanboxPopStep.REGISTER_KEY },
        )
        val result = post(recorder, step, body) ?: return StepOutcome.Failed(FanboxPopFailure.NETWORK)

        return when {
            result.isAccepted -> StepOutcome.Accepted
            else -> StepOutcome.Rejected(allowsRegistration = result.statusCode == 400 || result.statusCode == 403)
        }
    }

    private suspend fun createChallenge(recorder: PopAttemptRecorder): ChallengeOutcome {
        var challenge: String? = null
        // Web 版と同じく本文を付けずに送る。CSRF token と Cookie は client の plugin が付ける。
        val result = post(recorder, FanboxPopStep.CREATE_CHALLENGE, body = null) { responseBody -> challenge = popChallengeOf(responseBody) }
            ?: return ChallengeOutcome.Failed(StepOutcome.Failed(FanboxPopFailure.NETWORK))

        if (!result.isAccepted) return ChallengeOutcome.Failed(StepOutcome.Rejected(allowsRegistration = false))

        return challenge?.let(ChallengeOutcome::Created) ?: ChallengeOutcome.Failed(StepOutcome.Failed(FanboxPopFailure.CHALLENGE_MISSING))
    }

    /** `pop.*` を送り、結果を [recorder] に足して返す。応答を受け取れなかった場合は `null` を返す。 */
    private suspend fun post(
        recorder: PopAttemptRecorder,
        step: FanboxPopStep,
        body: String?,
        readBody: (String?) -> Unit = {},
    ): FanboxPopStepResult? {
        val response = try {
            client.post("https://api.fanbox.cc/${step.path}") {
                body?.let { json -> setBody(TextContent(json, ContentType.Application.Json)) }
            }
        } catch (failure: IOException) {
            Napier.w(failure) { "FANBOX PoP request failed: ${step.path}" }
            recorder.steps += FanboxPopStepResult(step, statusCode = null, error = null)
            return null
        }
        val responseBody = response.bodyOrNull()
        val result = FanboxPopStepResult(
            step = step,
            statusCode = response.status.value,
            error = popErrorOf(responseBody),
        )

        readBody(responseBody)
        recorder.steps += result
        if (response.headers.contains(HttpHeaders.SetCookie)) recorder.hasSetCookie = true

        return result
    }

    private suspend fun HttpResponse.bodyOrNull(): String? = try {
        bodyAsText()
    } catch (_: IOException) {
        // 本文を読めなくても status で結果は判定できる
        null
    }

    /** 鍵の操作を行う。保存先の実装はどんな例外も投げうるため、失敗は記録して `null` を返し、API の呼び出しを例外で落とさない。 */
    private suspend fun <T> runKeyOperation(name: String, block: suspend () -> T): T? = try {
        block()
    } catch (failure: CancellationException) {
        throw failure
    } catch (
        @Suppress("TooGenericExceptionCaught") failure: Exception,
    ) {
        Napier.w(failure) { "FANBOX PoP key operation failed: $name" }
        null
    }

    private sealed interface StepOutcome {
        /** FANBOX が受け付けた。 */
        data object Accepted : StepOutcome

        /** FANBOX が拒否した。[allowsRegistration] は鍵の登録に切り替えてよい拒否か。 */
        data class Rejected(val allowsRegistration: Boolean) : StepOutcome

        /** 鍵で署名できなかった。 */
        data object KeyFailed : StepOutcome

        /** 手続きを続けられなかった。 */
        data class Failed(val failure: FanboxPopFailure) : StepOutcome
    }

    private sealed interface ChallengeOutcome {
        /** 署名する challenge。 */
        data class Created(val challenge: String) : ChallengeOutcome

        /** challenge を得られなかったときの、手順の結果。 */
        data class Failed(val outcome: StepOutcome) : ChallengeOutcome
    }

    /** 手続きの中にあることを示す coroutine context の要素。 */
    private class PopProcedureElement : AbstractCoroutineContextElement(PopProcedureElement) {
        companion object Key : CoroutineContext.Key<PopProcedureElement>
    }
}

/** [FanboxPopHandler.resolve] の結果。 */
internal sealed interface FanboxPopResolution {
    /** 手続きを行った。 */
    data class Performed(val attempt: FanboxPopAttempt) : FanboxPopResolution

    /** リクエストを送った後に、別の手続きが成功していた。手続きを繰り返さずに再送する。 */
    data object Reused : FanboxPopResolution

    /** 手続きを行わなかった。元の 403 を返す。 */
    data object Skipped : FanboxPopResolution
}

/** 手続き 1 回分の結果を組み立てる。 */
private class PopAttemptRecorder(
    val endpoint: String,
    val requiredError: FanboxPopError,
) {
    var keyState = FanboxPopKeyState.UNUSED
    var isCsrfTokenRefreshed = false
    var hasSetCookie = false
    val steps = mutableListOf<FanboxPopStepResult>()

    fun finish(failure: FanboxPopFailure? = null): FanboxPopAttempt = FanboxPopAttempt(
        endpoint = endpoint,
        requiredError = requiredError,
        keyState = keyState,
        isCsrfTokenRefreshed = isCsrfTokenRefreshed,
        steps = steps.toList(),
        failure = failure,
        hasSetCookie = hasSetCookie,
    )
}
