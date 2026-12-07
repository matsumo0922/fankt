package me.matsumo.fankt.fanbox.pop

/**
 * FANBOX の Proof-of-Possession（PoP）で使う ECDSA P-256 の鍵の保存先。
 *
 * 鍵は端末の外へ出さない形（Android Keystore、iOS Keychain など）で保存する。
 * [Fanbox][me.matsumo.fankt.fanbox.Fanbox] は API が PoP を求めて 403 を返したときにだけ、この保存先を使う。
 * 各操作は失敗したときに例外を投げてよい。例外は PoP の失敗として記録され、元の 403 が呼び出し元へ返る。
 */
interface FanboxPopKeyStore {
    /** 保存済みの鍵を返す。保存されていない場合は `null` を返す。 */
    suspend fun load(): FanboxPopKey?

    /** 新しい鍵を作って保存し、それを返す。保存済みの鍵があれば置き換える。 */
    suspend fun create(): FanboxPopKey

    /** 保存済みの鍵を消す。保存されていない場合は何もしない。 */
    suspend fun delete()
}

/** [FanboxPopKeyStore] が保存する ECDSA P-256 の鍵。 */
interface FanboxPopKey {
    /** 公開鍵。 */
    val publicKey: FanboxPopPublicKey

    /** [message] を SHA-256 の ECDSA で署名し、DER 形式の署名を返す。 */
    suspend fun signDer(message: ByteArray): ByteArray
}

/**
 * ECDSA P-256 の公開鍵の座標。
 *
 * [x] と [y] は 32 バイトの big-endian で持つ。
 */
class FanboxPopPublicKey(
    val x: ByteArray,
    val y: ByteArray,
) {
    init {
        require(x.size == COORDINATE_SIZE) { "x must be $COORDINATE_SIZE bytes: ${x.size}" }
        require(y.size == COORDINATE_SIZE) { "y must be $COORDINATE_SIZE bytes: ${y.size}" }
    }

    private companion object {
        const val COORDINATE_SIZE = 32
    }
}
