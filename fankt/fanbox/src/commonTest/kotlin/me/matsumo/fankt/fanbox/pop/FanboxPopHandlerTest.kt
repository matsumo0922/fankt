package me.matsumo.fankt.fanbox.pop

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.matsumo.fankt.fanbox.FANBOX_CSRF_HEADER
import me.matsumo.fankt.fanbox.FanboxException
import me.matsumo.fankt.fanbox.buildFanboxExecutorHttpClient
import me.matsumo.fankt.fanbox.endpoint.FanboxEndpointIds
import me.matsumo.fankt.fanbox.endpoint.FanboxHttpMethod
import me.matsumo.fankt.fanbox.endpoint.RequestDescriptor
import me.matsumo.fankt.fanbox.transport.ktor.KtorFanboxRequestExecutor
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * API が PoP を求めて返した 403 に対し、FANBOX の Web 版と同じ手順で鍵の登録か署名の検証を行い、元のリクエストを再送することを確かめる。
 *
 * 手順や本文が Web 版とずれると、FANBOX は拒否し、利用者は支援中の投稿を開けないままになる。
 */
class FanboxPopHandlerTest {

    private val postInfo = RequestDescriptor(
        endpointId = FanboxEndpointIds.postInfo,
        path = "post.info",
        method = FanboxHttpMethod.GET,
    )

    @Test
    fun keyRegistrationRequiredRegistersNewKeyAndRetries() = runBlocking {
        val server = FakePopServer(firstPostInfoError = "pop_key_registration_required")
        val keyStore = FakeKeyStore()
        val attempts = mutableListOf<FanboxPopAttempt>()

        val response = server.execute(keyStore, attempts)

        assertEquals("ok", response)
        assertEquals(listOf("post.info", "pop.createChallenge", "pop.registerKey", "post.info"), server.paths)
        val body = server.jsonBodyOf("pop.registerKey")
        val publicKey = body["publicKey"]!!.jsonObject
        assertEquals("P-256", publicKey["crv"]!!.jsonPrimitive.content)
        assertEquals("EC", publicKey["kty"]!!.jsonPrimitive.content)
        assertEquals("https://www.fanbox.cc/", body["returnTo"]!!.jsonPrimitive.content)
        assertEquals(1, keyStore.createCount)

        val attempt = attempts.single()
        assertEquals(FanboxPopKeyState.CREATED, attempt.keyState)
        assertTrue(attempt.isAccepted)
        assertEquals(200, attempt.retryStatusCode)
    }

    @Test
    fun signatureRequiredWithStoredKeyVerifiesWithoutPublicKey() = runBlocking {
        val server = FakePopServer(firstPostInfoError = "pop_signature_required")
        val keyStore = FakeKeyStore(storedKey = FakeKey())
        val attempts = mutableListOf<FanboxPopAttempt>()

        server.execute(keyStore, attempts)

        assertEquals(listOf("post.info", "pop.createChallenge", "pop.verifySignature", "post.info"), server.paths)
        assertNull(server.jsonBodyOf("pop.verifySignature")["publicKey"])
        assertEquals(0, keyStore.createCount)
        assertEquals(FanboxPopKeyState.LOADED, attempts.single().keyState)
    }

    // Web 版は verify を求められても手元に鍵が無ければ、新しい鍵を登録する。
    @Test
    fun signatureRequiredWithoutStoredKeyRegistersNewKey() = runBlocking {
        val server = FakePopServer(firstPostInfoError = "pop_signature_required")
        val keyStore = FakeKeyStore()

        server.execute(keyStore, mutableListOf())

        assertEquals(listOf("post.info", "pop.createChallenge", "pop.registerKey", "post.info"), server.paths)
        assertEquals(1, keyStore.createCount)
    }

    @Test
    fun rejectedVerificationFallsBackToRegisteringTheSameKey() = runBlocking {
        val server = FakePopServer(
            firstPostInfoError = "pop_signature_required",
            verifyStatus = HttpStatusCode.Forbidden,
        )
        val keyStore = FakeKeyStore(storedKey = FakeKey())
        val attempts = mutableListOf<FanboxPopAttempt>()

        server.execute(keyStore, attempts)

        assertEquals(
            listOf("post.info", "pop.createChallenge", "pop.verifySignature", "pop.createChallenge", "pop.registerKey", "post.info"),
            server.paths,
        )
        assertEquals(0, keyStore.createCount)
        assertTrue(attempts.single().isAccepted)
    }

    @Test
    fun retryThatStillFailsThrowsTheOriginalForbiddenOnce() = runBlocking {
        val server = FakePopServer(firstPostInfoError = "pop_key_registration_required", isRetryForbidden = true)
        val attempts = mutableListOf<FanboxPopAttempt>()

        assertFailsWith<FanboxException.Forbidden> { server.execute(FakeKeyStore(), attempts) }

        assertEquals(1, server.paths.count { it == "pop.registerKey" })
        assertEquals(403, attempts.single().retryStatusCode)
    }

    @Test
    fun missingKeyStoreKeepsTheForbiddenWithoutPopRequests() = runBlocking {
        val server = FakePopServer(firstPostInfoError = "pop_key_registration_required")

        assertFailsWith<FanboxException.Forbidden> { server.execute(keyStore = null, attempts = mutableListOf()) }

        assertEquals(listOf("post.info"), server.paths)
    }

    @Test
    fun concurrentForbiddenResponsesShareOneProcedure() = runBlocking {
        val server = FakePopServer(firstPostInfoError = "pop_key_registration_required", forbiddenCount = 2)
        val executor = server.executor(FakeKeyStore(), mutableListOf())

        val responses = (1..2).map { async(Dispatchers.Default) { executor.execute(postInfo) } }.awaitAll()

        assertEquals(2, responses.size)
        assertEquals(1, server.paths.count { it == "pop.registerKey" })
    }

    @Test
    fun failedProcedureIsNotRepeatedDuringCooldown() = runBlocking {
        val server = FakePopServer(
            firstPostInfoError = "pop_key_registration_required",
            registerStatus = HttpStatusCode.BadRequest,
            forbiddenCount = Int.MAX_VALUE,
        )
        val executor = server.executor(FakeKeyStore(), mutableListOf())

        repeat(2) { assertFailsWith<FanboxException.Forbidden> { executor.execute(postInfo) } }

        assertEquals(1, server.paths.count { it == "pop.createChallenge" })
    }

    @Test
    fun emptyCsrfTokenIsRefreshedBeforeTheChallenge() = runBlocking {
        val server = FakePopServer(firstPostInfoError = "pop_key_registration_required", csrfToken = null)
        val attempts = mutableListOf<FanboxPopAttempt>()

        server.execute(FakeKeyStore(), attempts)

        assertEquals("refreshed-token", server.csrfHeaderOf("pop.createChallenge"))
        assertTrue(attempts.single().isCsrfTokenRefreshed)
    }

    @Test
    fun storedKeyThatCannotSignIsRecreated() = runBlocking {
        val server = FakePopServer(firstPostInfoError = "pop_signature_required")
        val keyStore = FakeKeyStore(storedKey = FakeKey(isBroken = true))
        val attempts = mutableListOf<FanboxPopAttempt>()

        server.execute(keyStore, attempts)

        assertEquals(1, keyStore.deleteCount)
        assertEquals(FanboxPopKeyState.RECREATED, attempts.single().keyState)
        assertEquals("pop.registerKey", server.paths[server.paths.lastIndex - 1])
    }

    // 401・429・5xx は鍵がこのアカウントに無いことを表さないため、鍵の登録に切り替えても直らない。
    @Test
    fun verificationFailedByServerErrorDoesNotFallBackToRegistration() = runBlocking {
        val server = FakePopServer(
            firstPostInfoError = "pop_signature_required",
            verifyStatus = HttpStatusCode.InternalServerError,
        )

        assertFailsWith<FanboxException.Forbidden> { server.execute(FakeKeyStore(storedKey = FakeKey()), mutableListOf()) }

        assertEquals(0, server.paths.count { it == "pop.registerKey" })
    }

    @Test
    fun postRequestIsSentAgainWithTheSameBody() = runBlocking {
        val server = FakePopServer(firstPostInfoError = "pop_key_registration_required")
        val descriptor = RequestDescriptor(
            endpointId = FanboxEndpointIds.postLikePost,
            path = "post.likePost",
            method = FanboxHttpMethod.POST,
            jsonBody = """{"postId":"1"}""",
        )

        server.execute(
            keyStore = FakeKeyStore(),
            attempts = mutableListOf(),
            descriptor = descriptor,
        )

        val bodies = server.requestsTo("post.likePost").map { request -> (request.body as TextContent).text }
        assertEquals(listOf("""{"postId":"1"}""", """{"postId":"1"}"""), bodies)
    }

    @Test
    fun challengeIsRequestedWithoutBodyAndSetCookieIsRecorded() = runBlocking {
        val server = FakePopServer(firstPostInfoError = "pop_key_registration_required")
        val attempts = mutableListOf<FanboxPopAttempt>()

        server.execute(FakeKeyStore(), attempts)

        val challengeRequest = server.requestsTo("pop.createChallenge").single()
        assertEquals(0L, challengeRequest.body.contentLength ?: 0L)
        assertNull(challengeRequest.body.contentType)
        assertTrue(attempts.single().hasSetCookie)
    }

    // Fanbox が閉じられた後などは FanboxException 以外が投げられる。これまでと違う例外で画面を落とさない。
    @Test
    fun csrfRefreshFailureKeepsTheOriginalForbidden() = runBlocking {
        val server = FakePopServer(
            firstPostInfoError = "pop_key_registration_required",
            csrfToken = null,
            refreshCsrfToken = { error("Fanbox is closed") },
        )
        val attempts = mutableListOf<FanboxPopAttempt>()

        assertFailsWith<FanboxException.Forbidden> { server.execute(FakeKeyStore(), attempts) }

        assertEquals(FanboxPopFailure.CSRF_UNAVAILABLE, attempts.single().failure)
        assertEquals(0, server.paths.count { it.startsWith("pop.") })
    }

    @Test
    fun unreadableStoredKeyIsRecordedAsRecreated() = runBlocking {
        val server = FakePopServer(firstPostInfoError = "pop_key_registration_required")
        val keyStore = FakeKeyStore(isLoadBroken = true)
        val attempts = mutableListOf<FanboxPopAttempt>()

        server.execute(keyStore, attempts)

        assertEquals(FanboxPopKeyState.RECREATED, attempts.single().keyState)
        assertEquals(1, keyStore.deleteCount)
    }

    @Test
    fun procedureThatTimesOutKeepsTheOriginalForbidden() = runBlocking {
        val server = FakePopServer(
            firstPostInfoError = "pop_key_registration_required",
            challengeDelay = 1.seconds,
            timeout = 100.milliseconds,
        )
        val attempts = mutableListOf<FanboxPopAttempt>()

        assertFailsWith<FanboxException.Forbidden> { server.execute(FakeKeyStore(), attempts) }

        assertEquals(FanboxPopFailure.TIMEOUT, attempts.single().failure)
    }

    @Test
    fun procedureRunsAgainAfterTheCooldownPasses() = runBlocking {
        val server = FakePopServer(
            firstPostInfoError = "pop_key_registration_required",
            registerStatus = HttpStatusCode.BadRequest,
            forbiddenCount = Int.MAX_VALUE,
        )
        val executor = server.executor(FakeKeyStore(), mutableListOf())

        assertFailsWith<FanboxException.Forbidden> { executor.execute(postInfo) }
        server.timeSource += 61.seconds
        assertFailsWith<FanboxException.Forbidden> { executor.execute(postInfo) }

        assertEquals(2, server.paths.count { it == "pop.createChallenge" })
    }

    @Test
    fun derSignatureBecomesFixedSizeRawSignature() {
        // r は符号のための 0x00 を先頭に持つ 33 バイト、s は上位の 0 が省かれた 31 バイト。
        val rComponent = byteArrayOf(0x00) + ByteArray(32) { 0x81.toByte() }
        val sComponent = ByteArray(31) { 0x01 }
        val der = byteArrayOf(0x30, (2 + rComponent.size + 2 + sComponent.size).toByte(), 0x02, rComponent.size.toByte()) +
            rComponent + byteArrayOf(0x02, sComponent.size.toByte()) + sComponent

        val raw = derToRawEcdsaSignature(der)

        assertEquals(64, raw.size)
        assertContentEquals(ByteArray(32) { 0x81.toByte() }, raw.copyOfRange(0, 32))
        assertContentEquals(byteArrayOf(0x00) + ByteArray(31) { 0x01 }, raw.copyOfRange(32, 64))
    }

    @Test
    fun signingMessageUsesCharacterCodesInsteadOfUtf8() {
        assertContentEquals(byteArrayOf(0x61, 0xE9.toByte()), popSigningMessageOf("aé"))
    }

    @Test
    fun popErrorIsReadOnlyFromJsonErrorField() {
        assertEquals(FanboxPopError.SIGNATURE_REQUIRED, popErrorOf("""{"error":"pop_signature_required","body":{}}"""))
        assertEquals(FanboxPopError.OTHER, popErrorOf("""{"error":"general_error"}"""))
        assertNull(popErrorOf("<html>forbidden</html>"))
        assertFalse(popErrorOf("""{"body":{}}""") != null)
    }

    @Test
    fun otherErrorCodeKeepsOnlyIdentifierLikeValues() {
        assertEquals("general_error", popOtherErrorCodeOf("""{"error":"general_error"}"""))
        assertNull(popOtherErrorCodeOf("""{"error":"pop_signature_required"}"""))
        assertNull(popOtherErrorCodeOf("""{"error":"user name: alice"}"""))
        assertNull(popOtherErrorCodeOf("""{"error":"user12345"}"""))
        assertNull(popOtherErrorCodeOf("""{"error":"AbCdEf_token"}"""))
        assertNull(popOtherErrorCodeOf("""{"error":true}"""))
        assertNull(popOtherErrorCodeOf("""{"body":{}}"""))
    }

    /**
     * post.info と pop.* に応答する FANBOX の代わり。
     *
     * 最初の [forbiddenCount] 件の post.info に PoP の 403 を返し、それ以降は [isRetryForbidden] でなければ 200 を返す。
     */
    private class FakePopServer(
        private val firstPostInfoError: String,
        private val challengeStatus: HttpStatusCode = HttpStatusCode.OK,
        private val verifyStatus: HttpStatusCode = HttpStatusCode.OK,
        private val registerStatus: HttpStatusCode = HttpStatusCode.OK,
        private val isRegisterNetworkFailure: Boolean = false,
        private val isRetryForbidden: Boolean = false,
        private val forbiddenCount: Int = 1,
        private val csrfToken: String? = "token",
        private val refreshCsrfToken: (FakePopServer) -> Unit = { server -> server.currentCsrfToken = "refreshed-token" },
        private val challengeDelay: Duration = Duration.ZERO,
        private val timeout: Duration = 30.seconds,
        val timeSource: TestTimeSource = TestTimeSource(),
    ) {
        val paths = mutableListOf<String>()
        private val requests = mutableListOf<HttpRequestData>()
        private var postInfoCount = 0
        var currentCsrfToken = csrfToken
        private val bothArrived = CompletableDeferred<Unit>()
        private val recordLock = Mutex()

        fun handler(keyStore: FanboxPopKeyStore, attempts: MutableList<FanboxPopAttempt>): FanboxPopHandler {
            val client = buildFanboxExecutorHttpClient(
                cookieStorage = AcceptAllCookiesStorage(),
                csrfTokenProvider = { currentCsrfToken },
                engine = MockEngine { request -> handle(request) },
            )

            return FanboxPopHandler(
                client = client,
                keyStore = keyStore,
                csrfToken = { currentCsrfToken },
                refreshCsrfToken = { refreshCsrfToken(this) },
                eventListener = { attempt -> attempts += attempt },
                timeSource = timeSource,
                timeout = timeout,
            )
        }

        fun executor(keyStore: FanboxPopKeyStore?, attempts: MutableList<FanboxPopAttempt>): KtorFanboxRequestExecutor {
            val client = buildFanboxExecutorHttpClient(
                cookieStorage = AcceptAllCookiesStorage(),
                csrfTokenProvider = { currentCsrfToken },
                engine = MockEngine { request -> handle(request) },
            )
            val handler = keyStore?.let {
                FanboxPopHandler(
                    client = client,
                    keyStore = it,
                    csrfToken = { currentCsrfToken },
                    refreshCsrfToken = { refreshCsrfToken(this) },
                    eventListener = { attempt -> attempts += attempt },
                    timeSource = timeSource,
                    timeout = timeout,
                )
            }

            return KtorFanboxRequestExecutor(client = client, popHandler = handler)
        }

        suspend fun execute(
            keyStore: FanboxPopKeyStore?,
            attempts: MutableList<FanboxPopAttempt>,
            descriptor: RequestDescriptor = RequestDescriptor(FanboxEndpointIds.postInfo, "post.info", FanboxHttpMethod.GET),
        ): String = executor(keyStore, attempts)
            .execute(descriptor)
            .bodyText

        fun requestsTo(path: String): List<HttpRequestData> = requests.filter { it.url.encodedPath == "/$path" }

        fun jsonBodyOf(path: String): JsonObject {
            val content = requests.last { it.url.encodedPath == "/$path" }.body as TextContent

            return Json.parseToJsonElement(content.text).jsonObject
        }

        fun csrfHeaderOf(path: String): String? = requests.first { it.url.encodedPath == "/$path" }.headers[FANBOX_CSRF_HEADER]

        private suspend fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData {
            val path = request.url.encodedPath.removePrefix("/")
            synchronizedAdd(path, request)

            return when (path) {
                "post.info", "post.likePost" -> respondPostInfo()

                "pop.createChallenge" -> respondChallenge()

                "pop.verifySignature" -> respondJson("""{"error":"pop_key_registration_required"}""".takeIf { verifyStatus != HttpStatusCode.OK } ?: "{}", verifyStatus)

                "pop.registerKey" -> {
                    if (isRegisterNetworkFailure) error("connection lost after sending registerKey")

                    respond(
                        content = "{}",
                        status = registerStatus,
                        headers = headersOf(HttpHeaders.SetCookie, "pop_verified=1; Path=/"),
                    )
                }

                else -> error("unexpected request: $path")
            }
        }

        private suspend fun MockRequestHandleScope.respondChallenge(): HttpResponseData {
            delay(challengeDelay)

            if (challengeStatus != HttpStatusCode.OK) {
                return respondJson("""{"error":"unauthorized"}""", challengeStatus)
            }

            return respondJson("""{"body":{"challenge":"challenge-${paths.size}"}}""", HttpStatusCode.OK)
        }

        private suspend fun MockRequestHandleScope.respondPostInfo(): HttpResponseData {
            val index = recordLock.withLock { postInfoCount++ }

            if (forbiddenCount == 2 && index < 2) {
                // 2 件の post.info が、どちらも手続きの前に 403 を受け取るようにする。
                if (index == 1) bothArrived.complete(Unit)
                bothArrived.await()
            }

            val isForbidden = index < forbiddenCount || isRetryForbidden

            return if (isForbidden) {
                respondJson("""{"error":"$firstPostInfoError","body":{"redirectTo":"https://www.fanbox.cc/pop?mode=verify"}}""", HttpStatusCode.Forbidden)
            } else {
                respond("ok", HttpStatusCode.OK)
            }
        }

        // 同時実行のテストでは、複数の thread から呼ばれる。
        private suspend fun synchronizedAdd(path: String, request: HttpRequestData) = recordLock.withLock {
            paths += path
            requests += request
        }

        private fun MockRequestHandleScope.respondJson(body: String, status: HttpStatusCode): HttpResponseData = respond(
            content = body,
            status = status,
            headers = headersOf(HttpHeaders.ContentType, "application/json"),
        )
    }

    private class FakeKeyStore(
        private var storedKey: FanboxPopKey? = null,
        private val isLoadBroken: Boolean = false,
        private val deleteDelay: Duration = Duration.ZERO,
    ) : FanboxPopKeyStore {
        var createCount = 0
        var deleteCount = 0

        override suspend fun load(): FanboxPopKey? {
            check(!isLoadBroken) { "keystore entry is corrupted" }

            return storedKey
        }

        override suspend fun create(): FanboxPopKey = FakeKey().also { key ->
            createCount += 1
            storedKey = key
        }

        override suspend fun delete() {
            if (deleteDelay > Duration.ZERO) delay(deleteDelay)
            deleteCount += 1
            storedKey = null
        }
    }

    private class FakeKey(
        private val isBroken: Boolean = false,
        private val failAfterSignCount: Int = Int.MAX_VALUE,
    ) : FanboxPopKey {
        private var signCount = 0

        override val publicKey = FanboxPopPublicKey(x = ByteArray(32) { 1 }, y = ByteArray(32) { 2 })

        override suspend fun signDer(message: ByteArray): ByteArray {
            val currentSign = signCount++
            check(!isBroken && currentSign < failAfterSignCount) { "key is invalidated" }

            val component = ByteArray(32) { 3 }

            return byteArrayOf(0x30, 68, 0x02, 32) + component + byteArrayOf(0x02, 32) + component
        }
    }

    @Test
    fun performExplicitRegistersFreshKeyAndKeepsItOnSuccess() = runBlocking {
        val server = FakePopServer(firstPostInfoError = "pop_key_registration_required")
        val keyStore = FakeKeyStore()
        val handler = server.handler(keyStore, mutableListOf())

        val attempt = handler.performExplicit(endpoint = "login", timeout = 10.seconds)

        assertTrue(attempt.isAccepted)
        assertEquals(FanboxPopKeyState.CREATED, attempt.keyState)
        assertEquals(1, keyStore.createCount)
        assertEquals(0, keyStore.deleteCount)
    }

    @Test
    fun performExplicitDeletesFreshKeyOnDefiniteRejectionWithoutStartingCooldown() = runBlocking {
        val server = FakePopServer(
            firstPostInfoError = "pop_signature_required",
            registerStatus = HttpStatusCode.Unauthorized,
        )
        val keyStore = FakeKeyStore()
        val handler = server.handler(keyStore, mutableListOf())

        val attempt = handler.performExplicit(endpoint = "login", timeout = 10.seconds)

        assertFalse(attempt.isAccepted)
        assertEquals(1, keyStore.createCount)
        assertEquals(1, keyStore.deleteCount)
        assertNull(keyStore.load())

        val nextResolution = handler.resolve(
            endpoint = "post.info",
            requiredError = FanboxPopError.KEY_REGISTRATION_REQUIRED,
            observedGeneration = handler.generation,
        )
        assertTrue(nextResolution is FanboxPopResolution.Performed)
    }

    @Test
    fun performExplicitKeepsFreshKeyOnTimeout() = runBlocking {
        val server = FakePopServer(
            firstPostInfoError = "pop_key_registration_required",
            challengeDelay = 500.milliseconds,
        )
        val keyStore = FakeKeyStore()
        val handler = server.handler(keyStore, mutableListOf())

        val attempt = handler.performExplicit(endpoint = "login", timeout = 50.milliseconds)

        assertEquals(FanboxPopFailure.TIMEOUT, attempt.failure)
        assertEquals(1, keyStore.createCount)
        assertEquals(0, keyStore.deleteCount)
    }

    @Test
    fun performExplicitRethrowsCancellation() = runBlocking {
        val server = FakePopServer(
            firstPostInfoError = "pop_key_registration_required",
            challengeDelay = 5.seconds,
        )
        val keyStore = FakeKeyStore()
        val handler = server.handler(keyStore, mutableListOf())
        var caughtCancellation = false

        val job = launch {
            try {
                handler.performExplicit(endpoint = "login", timeout = 10.seconds)
            } catch (cancelled: CancellationException) {
                caughtCancellation = true
                throw cancelled
            }
        }
        delay(50.milliseconds)
        job.cancel()
        job.join()

        assertTrue(caughtCancellation)
        assertTrue(job.isCancelled)
    }

    @Test
    fun performExplicitFailureDoesNotAdvanceGenerationForConcurrentResolve() = runBlocking {
        val server = FakePopServer(
            firstPostInfoError = "pop_signature_required",
            registerStatus = HttpStatusCode.Unauthorized,
        )
        val keyStore = FakeKeyStore()
        val handler = server.handler(keyStore, mutableListOf())
        val observedGeneration = handler.generation

        val attempt = handler.performExplicit(endpoint = "login", timeout = 10.seconds)

        assertFalse(attempt.isAccepted)
        assertEquals(observedGeneration, handler.generation)

        val resolution = handler.resolve(
            endpoint = "post.info",
            requiredError = FanboxPopError.KEY_REGISTRATION_REQUIRED,
            observedGeneration = observedGeneration,
        )
        assertTrue(resolution is FanboxPopResolution.Performed)
    }

    @Test
    fun performExplicitDoesNotDeleteOrRecreateKeyOnLoadFailure() = runBlocking {
        val server = FakePopServer(firstPostInfoError = "pop_signature_required")
        val keyStore = FakeKeyStore(isLoadBroken = true)
        val handler = server.handler(keyStore, mutableListOf())

        val attempt = handler.performExplicit(endpoint = "login", timeout = 10.seconds)

        assertEquals(FanboxPopFailure.KEY_UNAVAILABLE, attempt.failure)
        assertEquals(FanboxPopKeyState.UNAVAILABLE, attempt.keyState)
        assertEquals(0, keyStore.createCount)
        assertEquals(0, keyStore.deleteCount)
    }

    @Test
    fun performExplicitDoesNotDeleteOrRecreateKeyOnSignFailure() = runBlocking {
        val verifyServer = FakePopServer(firstPostInfoError = "pop_signature_required")
        val verifyKeyStore = FakeKeyStore(storedKey = FakeKey(isBroken = true))
        val verifyAttempt = verifyServer.handler(verifyKeyStore, mutableListOf()).performExplicit(
            endpoint = "login",
            timeout = 10.seconds,
        )

        assertEquals(FanboxPopFailure.KEY_UNAVAILABLE, verifyAttempt.failure)
        assertEquals(0, verifyKeyStore.createCount)
        assertEquals(0, verifyKeyStore.deleteCount)

        val registerServer = FakePopServer(
            firstPostInfoError = "pop_signature_required",
            verifyStatus = HttpStatusCode.Forbidden,
        )
        val registerKeyStore = FakeKeyStore(storedKey = FakeKey(failAfterSignCount = 1))
        val registerAttempt = registerServer.handler(registerKeyStore, mutableListOf()).performExplicit(
            endpoint = "login",
            timeout = 10.seconds,
        )

        assertEquals(FanboxPopFailure.KEY_UNAVAILABLE, registerAttempt.failure)
        assertEquals(0, registerKeyStore.createCount)
        assertEquals(0, registerKeyStore.deleteCount)
    }

    @Test
    fun performExplicitDoesNotDeleteFreshKeyWhenChallengeIsRejected() = runBlocking {
        val server = FakePopServer(
            firstPostInfoError = "pop_signature_required",
            challengeStatus = HttpStatusCode.Unauthorized,
        )
        val keyStore = FakeKeyStore()
        val handler = server.handler(keyStore, mutableListOf())

        val attempt = handler.performExplicit(endpoint = "login", timeout = 10.seconds)

        assertFalse(attempt.isAccepted)
        assertEquals(listOf("pop.createChallenge"), server.paths)
        assertEquals(1, keyStore.createCount)
        assertEquals(0, keyStore.deleteCount)
    }

    @Test
    fun performExplicitKeepsFreshKeyWhenRegisterResponseIsLost() = runBlocking {
        val server = FakePopServer(
            firstPostInfoError = "pop_signature_required",
            isRegisterNetworkFailure = true,
        )
        val keyStore = FakeKeyStore()
        val handler = server.handler(keyStore, mutableListOf())

        val attempt = handler.performExplicit(endpoint = "login", timeout = 10.seconds)

        assertEquals(FanboxPopFailure.NETWORK, attempt.failure)
        assertEquals(1, keyStore.createCount)
        assertEquals(0, keyStore.deleteCount)
    }

    @Test
    fun performExplicitReturnsConfirmedRejectionAndReleasesLockWhenDeleteExceedsTimeout() = runBlocking {
        val server = FakePopServer(
            firstPostInfoError = "pop_signature_required",
            registerStatus = HttpStatusCode.Unauthorized,
        )
        val keyStore = FakeKeyStore(deleteDelay = 10.seconds)
        val handler = server.handler(keyStore, mutableListOf())

        val attempt = handler.performExplicit(endpoint = "login", timeout = 200.milliseconds)
        val nextResolution = withTimeout(1.seconds) {
            handler.resolve(
                endpoint = "post.info",
                requiredError = FanboxPopError.SIGNATURE_REQUIRED,
                observedGeneration = handler.generation,
            )
        }

        assertNull(attempt.failure)
        assertEquals(401, attempt.steps.last().statusCode)
        assertEquals(0, keyStore.deleteCount)
        assertTrue(nextResolution is FanboxPopResolution.Performed)
    }
}
