package me.matsumo.fankt.fanbox.pop

import io.github.aakira.napier.Napier
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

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
    // 端末の時刻の変更でクールダウンが長引かないよう、単調増加の時計で測る。
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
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

    private var cooldownUntil: ComparableTimeMark? = null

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
        if (cooldownUntil?.hasNotPassedNow() == true) return@withLock FanboxPopResolution.Skipped

        val recorder = PopAttemptRecorder(endpoint, requiredError)
        val attempt = withContext(PopProcedureElement()) {
            withTimeoutOrNull(timeout) { perform(recorder) }
        } ?: recorder.finish(FanboxPopFailure.TIMEOUT)

        generation += 1
        isLastAccepted = attempt.isAccepted
        if (!attempt.isAccepted) cooldownUntil = timeSource.markNow() + cooldown

        FanboxPopResolution.Performed(attempt)
    }

    /**
     * 403 応答を待たずに PoP の手続きを 1 回行う。
     *
     * 保存済みの鍵があれば `pop.verifySignature` を試し、400 か 403 で拒否された場合は同じ鍵で
     * `pop.registerKey` に 1 回切り替える。鍵が無ければ新規作成して `pop.registerKey` を試す。
     * 今回新規に作成した鍵が確定した拒否（400 / 401 / 403）を受けた場合のみ端末から削除し、
     * タイムアウトや通信失敗など結果が不明な場合や前から保存されていた鍵は残す。
     * 失敗しても、通常の 403 自動手続きに対するクールダウンは課さない。
     */
    suspend fun performExplicit(
        endpoint: String,
        timeout: Duration = this.timeout,
    ): FanboxPopAttempt = mutex.withLock {
        val recorder = PopAttemptRecorder(endpoint, FanboxPopError.SIGNATURE_REQUIRED)
        val attempt = withContext(PopProcedureElement()) {
            withTimeoutOrNull(timeout) {
                perform(
                    recorder = recorder,
                    deleteFreshKeyOnRejection = true,
                )
            }
        } ?: recorder.finish(FanboxPopFailure.TIMEOUT)

        generation += 1
        isLastAccepted = attempt.isAccepted

        attempt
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

    private suspend fun perform(
        recorder: PopAttemptRecorder,
        deleteFreshKeyOnRejection: Boolean = false,
    ): FanboxPopAttempt {
        if (!ensureCsrfToken(recorder)) return recorder.finish(FanboxPopFailure.CSRF_UNAVAILABLE)

        val loaded = guarded("load the key") { keyStore.load() }
        val storedKey = loaded.getOrNull()
        val prefersVerify = recorder.requiredError == FanboxPopError.SIGNATURE_REQUIRED && storedKey != null

        if (storedKey != null) recorder.keyState = FanboxPopKeyState.LOADED

        if (!prefersVerify) {
            // 読めなかった鍵は作り直したものとして記録し、保存先の破損を新規の作成と区別する。
            val state = if (loaded.isFailure) FanboxPopKeyState.RECREATED else FanboxPopKeyState.CREATED
            val key = storedKey ?: createKey(recorder, state) ?: return recorder.finish(FanboxPopFailure.KEY_UNAVAILABLE)

            return register(
                recorder = recorder,
                key = key,
                isFreshKey = storedKey == null,
                deleteFreshKeyOnRejection = deleteFreshKeyOnRejection,
            )
        }

        val outcome = submit(
            recorder = recorder,
            step = FanboxPopStep.VERIFY_SIGNATURE,
            key = storedKey,
        )

        return when (outcome) {
            StepOutcome.Accepted -> recorder.finish()

            is StepOutcome.Rejected -> {
                if (!outcome.allowsRegistration) return recorder.finish()

                register(
                    recorder = recorder,
                    key = storedKey,
                    isFreshKey = false,
                    deleteFreshKeyOnRejection = deleteFreshKeyOnRejection,
                )
            }

            StepOutcome.KeyFailed -> registerWithRecreatedKey(recorder, deleteFreshKeyOnRejection)

            is StepOutcome.Failed -> recorder.finish(outcome.failure)
        }
    }

    private suspend fun register(
        recorder: PopAttemptRecorder,
        key: FanboxPopKey,
        isFreshKey: Boolean,
        deleteFreshKeyOnRejection: Boolean = false,
    ): FanboxPopAttempt {
        val outcome = submit(
            recorder = recorder,
            step = FanboxPopStep.REGISTER_KEY,
            key = key,
        )

        return when (outcome) {
            StepOutcome.Accepted -> recorder.finish()

            is StepOutcome.Rejected -> {
                val shouldDeleteRejectedKey = deleteFreshKeyOnRejection && isFreshKey
                if (shouldDeleteRejectedKey && outcome.isDefiniteRejection) {
                    guarded("delete the rejected key") { keyStore.delete() }
                }
                recorder.finish()
            }

            StepOutcome.KeyFailed -> if (isFreshKey) {
                recorder.finish(FanboxPopFailure.KEY_UNAVAILABLE)
            } else {
                registerWithRecreatedKey(recorder, deleteFreshKeyOnRejection)
            }

            is StepOutcome.Failed -> recorder.finish(outcome.failure)
        }
    }

    private suspend fun registerWithRecreatedKey(
        recorder: PopAttemptRecorder,
        deleteFreshKeyOnRejection: Boolean = false,
    ): FanboxPopAttempt {
        val key = createKey(recorder, FanboxPopKeyState.RECREATED) ?: return recorder.finish(FanboxPopFailure.KEY_UNAVAILABLE)

        return register(
            recorder = recorder,
            key = key,
            isFreshKey = true,
            deleteFreshKeyOnRejection = deleteFreshKeyOnRejection,
        )
    }

    private suspend fun ensureCsrfToken(recorder: PopAttemptRecorder): Boolean {
        if (!csrfToken().isNullOrEmpty()) return true

        recorder.isCsrfTokenRefreshed = true

        // Fanbox が閉じられた後などは FanboxException 以外も投げる。元の 403 を返すため、どの失敗も取り直せなかったとして扱う。
        if (guarded("refresh the CSRF token") { refreshCsrfToken() }.isFailure) return false

        return !csrfToken().isNullOrEmpty()
    }

    private suspend fun createKey(recorder: PopAttemptRecorder, state: FanboxPopKeyState): FanboxPopKey? {
        // 読めない鍵や署名できない鍵が残ると、次の手続きでも同じ失敗を繰り返すため、作る前に消す。
        if (state == FanboxPopKeyState.RECREATED) guarded("delete the key") { keyStore.delete() }

        val key = guarded("create the key") { keyStore.create() }.getOrNull()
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
        val signature = guarded("sign the challenge") { derToRawEcdsaSignature(key.signDer(popSigningMessageOf(challenge))) }
            .getOrNull() ?: return StepOutcome.KeyFailed
        val body = popRequestBodyOf(
            signature = signature,
            publicKey = key.publicKey.takeIf { step == FanboxPopStep.REGISTER_KEY },
        )
        val result = post(
            recorder = recorder,
            step = step,
            body = body,
        ) ?: return StepOutcome.Failed(FanboxPopFailure.NETWORK)

        return when {
            result.isAccepted -> StepOutcome.Accepted

            else -> StepOutcome.Rejected(
                statusCode = result.statusCode,
                allowsRegistration = result.statusCode == 400 || result.statusCode == 403,
            )
        }
    }

    private suspend fun createChallenge(recorder: PopAttemptRecorder): ChallengeOutcome {
        var challenge: String? = null
        // Web 版と同じく本文を付けずに送る。CSRF token と Cookie は client の plugin が付ける。
        val result = post(
            recorder = recorder,
            step = FanboxPopStep.CREATE_CHALLENGE,
            body = null,
            readBody = { responseBody -> challenge = popChallengeOf(responseBody) },
        ) ?: return ChallengeOutcome.Failed(StepOutcome.Failed(FanboxPopFailure.NETWORK))

        if (!result.isAccepted) {
            return ChallengeOutcome.Failed(
                StepOutcome.Rejected(
                    statusCode = result.statusCode,
                    allowsRegistration = false,
                ),
            )
        }

        return challenge?.let(ChallengeOutcome::Created) ?: ChallengeOutcome.Failed(StepOutcome.Failed(FanboxPopFailure.CHALLENGE_MISSING))
    }

    /** `pop.*` を送り、結果を [recorder] に足して返す。応答を受け取れなかった場合は `null` を返す。 */
    private suspend fun post(
        recorder: PopAttemptRecorder,
        step: FanboxPopStep,
        body: String?,
        readBody: (String?) -> Unit = {},
    ): FanboxPopStepResult? {
        // Cookie の保存先や HTTP engine は IOException 以外も投げうる。元の 403 を返すため、どの失敗も応答が無かったとして扱う。
        val response = guarded("send ${step.path}") {
            client.post("https://api.fanbox.cc/${step.path}") {
                body?.let { json -> setBody(TextContent(json, ContentType.Application.Json)) }
            }
        }.getOrNull()

        if (response == null) {
            recorder.steps += FanboxPopStepResult(
                step = step,
                statusCode = null,
                error = null,
            )
            return null
        }

        // 本文を読めなくても status で結果は判定できる
        val responseBody = guarded("read ${step.path}") { response.bodyAsText() }.getOrNull()
        val isRejected = !response.status.isSuccess()
        val result = FanboxPopStepResult(
            step = step,
            statusCode = response.status.value,
            error = popErrorOf(responseBody),
            errorCode = if (isRejected) popOtherErrorCodeOf(responseBody) else null,
        )

        readBody(responseBody)
        recorder.steps += result
        if (response.headers.contains(HttpHeaders.SetCookie)) recorder.hasSetCookie = true

        return result
    }

    /**
     * 手続きの一部を行い、失敗を [Result] で返す。キャンセルは呼び出し元へ伝える。
     *
     * 鍵の保存先・Cookie の保存先・HTTP engine はどんな例外も投げうる。手続きの失敗で API の呼び出しを
     * これまでと違う例外で落とさず、元の 403 を返すため、失敗は記録してから [Result] にする。
     */
    private suspend fun <T> guarded(operation: String, block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (failure: CancellationException) {
        throw failure
    } catch (
        @Suppress("TooGenericExceptionCaught") failure: Exception,
    ) {
        Napier.w(failure) { "FANBOX PoP could not $operation." }
        Result.failure(failure)
    }

    private sealed interface StepOutcome {
        /** FANBOX が受け付けた。 */
        data object Accepted : StepOutcome

        /** FANBOX が拒否した。[allowsRegistration] は鍵の登録に切り替えてよい拒否か。 */
        data class Rejected(
            val statusCode: Int?,
            val allowsRegistration: Boolean,
        ) : StepOutcome {
            val isDefiniteRejection: Boolean
                get() = statusCode in setOf(400, 401, 403)
        }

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
