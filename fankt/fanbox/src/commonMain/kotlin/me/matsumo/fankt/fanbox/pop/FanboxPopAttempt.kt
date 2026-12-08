package me.matsumo.fankt.fanbox.pop

/**
 * PoP の手続き 1 回分の結果。
 *
 * challenge・署名・鍵・Cookie・CSRF token の値は含めない。値はすべて既知の列挙と HTTP status に限る。
 *
 * @property endpoint PoP を求められたリクエストの endpoint。
 * @property requiredError 最初の 403 が求めた PoP の種類。
 * @property keyState 手続きで使った鍵の状態。
 * @property isCsrfTokenRefreshed CSRF token が空だったため、手続きの前に取り直したか。
 * @property steps 送った `pop.*` リクエストの結果を、送った順に並べたもの。
 * @property failure 手続きを最後まで進められなかった理由。最後まで進めた場合は `null`。
 * @property hasSetCookie `pop.*` の応答のいずれかに Set-Cookie があったか。
 * @property retryStatusCode 手続きの後に再送した元のリクエストの HTTP status。再送しなかった場合や、応答を受け取れなかった場合は `null`。
 * @property fallback ネイティブの手続きが受け付けられなかったときに呼んだ予備の手続きの結果。呼ばなかった場合は `null`。
 */
data class FanboxPopAttempt(
    val endpoint: String,
    val requiredError: FanboxPopError,
    val keyState: FanboxPopKeyState,
    val isCsrfTokenRefreshed: Boolean,
    val steps: List<FanboxPopStepResult>,
    val failure: FanboxPopFailure?,
    val hasSetCookie: Boolean,
    val retryStatusCode: Int? = null,
    val fallback: FanboxPopFallbackResult? = null,
) {
    /** ネイティブの手続きか予備の手続きのどちらかが成功したか。 */
    val isAccepted: Boolean
        get() {
            val lastStep = steps.lastOrNull()
            val isKeyStep = lastStep != null && lastStep.step != FanboxPopStep.CREATE_CHALLENGE
            val isStepAccepted = isKeyStep && lastStep.isAccepted
            val isNativeAccepted = failure == null && isStepAccepted

            return isNativeAccepted || fallback == FanboxPopFallbackResult.SUCCEEDED
        }
}

/** ネイティブの PoP の手続きが受け付けられなかったときに呼ぶ予備の手続きの結果。 */
enum class FanboxPopFallbackResult {
    /** 予備の手続きに成功した。元のリクエストを 1 回再送する。 */
    SUCCEEDED,

    /** 予備の手続きに失敗した。クールダウンに入る。 */
    FAILED,

    /** 予備の手続きを試さなかった。クールダウンに入れない。 */
    SKIPPED,
}

/**
 * 送った `pop.*` リクエスト 1 件の結果。
 *
 * @property step 送ったリクエスト。
 * @property statusCode 応答の HTTP status。応答を受け取れなかった場合は `null`。
 * @property error 応答の `error` の値。`error` が無い場合は `null`。
 * @property errorCode 2xx 以外の応答で [error] が [FanboxPopError.OTHER] のときの、応答の `error` の値そのもの。
 * ユーザー名・ID・token のような任意の値を記録に載せないため、英小文字で始まり英小文字と `_` だけからなる 3〜32 文字の値に限り、それ以外は `null` にする。
 */
data class FanboxPopStepResult(
    val step: FanboxPopStep,
    val statusCode: Int?,
    val error: FanboxPopError?,
    val errorCode: String? = null,
) {
    /** FANBOX が 2xx で応答したか。 */
    val isAccepted: Boolean get() = statusCode in 200..299
}

/** PoP で送るリクエスト。 */
enum class FanboxPopStep {
    /** `pop.createChallenge`。 */
    CREATE_CHALLENGE,

    /** `pop.registerKey`。 */
    REGISTER_KEY,

    /** `pop.verifySignature`。 */
    VERIFY_SIGNATURE,
}

/** FANBOX の応答の `error` の値。 */
enum class FanboxPopError {
    /** `pop_key_registration_required`。鍵の登録を求めている。 */
    KEY_REGISTRATION_REQUIRED,

    /** `pop_signature_required`。登録済みの鍵による署名を求めている。 */
    SIGNATURE_REQUIRED,

    /** 上記以外の値。 */
    OTHER,
}

/** 手続きで使った鍵の状態。 */
enum class FanboxPopKeyState {
    /** 鍵を使う前に手続きが終わった。 */
    UNUSED,

    /** 保存済みの鍵を使った。 */
    LOADED,

    /** 保存済みの鍵が無かったため、新しく作った。 */
    CREATED,

    /** 保存済みの鍵を読めなかったか署名できなかったため、消して作り直した。 */
    RECREATED,

    /** 鍵を用意できなかった。 */
    UNAVAILABLE,
}

/** PoP の手続きを最後まで進められなかった理由。 */
enum class FanboxPopFailure {
    /** CSRF token を取得できなかった。 */
    CSRF_UNAVAILABLE,

    /** `pop.createChallenge` の応答から challenge を読めなかった。 */
    CHALLENGE_MISSING,

    /** 鍵を用意できなかったか、署名できなかった。 */
    KEY_UNAVAILABLE,

    /** 応答を受け取れなかった。 */
    NETWORK,

    /** 手続き全体が時間内に終わらなかった。 */
    TIMEOUT,
}
