package me.matsumo.fankt.fanbox.pop

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.io.encoding.Base64

/** FANBOX の応答 `{"error": ...}` から PoP の `error` を読む。`error` が無いか JSON でない場合は `null` を返す。 */
internal fun popErrorOf(body: String?): FanboxPopError? {
    val code = errorValueOf(body) ?: return null

    return when (code) {
        "pop_key_registration_required" -> FanboxPopError.KEY_REGISTRATION_REQUIRED
        "pop_signature_required" -> FanboxPopError.SIGNATURE_REQUIRED
        else -> FanboxPopError.OTHER
    }
}

/**
 * PoP の種類でない `error` の値を、記録に載せられる形で読む。
 *
 * FANBOX の `error` の値の形（`general_error` など）に合う、英小文字で始まり英小文字と `_` だけからなる 3〜32 文字の値だけを返す。
 * `error` が無いか文字列でない、PoP の種類である、この形に合わない場合は `null` を返す。
 */
internal fun popOtherErrorCodeOf(body: String?): String? {
    // 真偽値や数値の `error` は FANBOX のエラーコードでないため、文字列だけを読む。
    val primitive = jsonObjectOf(body)?.get("error") as? JsonPrimitive
    val code = primitive?.takeIf { it.isString }?.content ?: return null

    if (code == "pop_key_registration_required" || code == "pop_signature_required") return null

    return code.takeIf { Regex("[a-z][a-z_]{2,31}").matches(it) }
}

/** `pop.createChallenge` の応答 `{"body": {"challenge": ...}}` から challenge を読む。読めない場合は `null` を返す。 */
internal fun popChallengeOf(body: String?): String? {
    val payload = jsonObjectOf(body)?.get("body") as? JsonObject

    return (payload?.get("challenge") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
}

/**
 * challenge を署名する対象のバイト列にする。
 *
 * Web 版は `Uint8Array.from(challenge, c => c.charCodeAt(0))` で、各文字のコードの下位 8 bit を 1 バイトにする。
 * UTF-8 で符号化すると、ASCII 以外の文字を含む challenge で Web 版と違うバイト列になる。
 */
internal fun popSigningMessageOf(challenge: String): ByteArray = ByteArray(challenge.length) { index -> challenge[index].code.toByte() }

/** DER 形式の ECDSA P-256 の署名を、Web Crypto と同じ r‖s（64 バイト）の形式にする。 */
internal fun derToRawEcdsaSignature(der: ByteArray): ByteArray {
    require(der.size >= 8 && der[0] == 0x30.toByte()) { "Not a DER ECDSA signature" }

    // SEQUENCE の長さは P-256 では 1 バイトに収まるが、長形式（0x81）にも備える。
    val sequenceStart = if (der[1] == 0x81.toByte()) 3 else 2
    val (rComponent, sOffset) = readDerInteger(der, sequenceStart)
    val (sComponent, _) = readDerInteger(der, sOffset)

    return rComponent.toFixedSize() + sComponent.toFixedSize()
}

/** `pop.registerKey` と `pop.verifySignature` の本文を組み立てる。[publicKey] がある場合だけ鍵の登録の本文にする。 */
internal fun popRequestBodyOf(
    signature: ByteArray,
    publicKey: FanboxPopPublicKey?,
): String = buildJsonObject {
    // Web 版が exportKey("jwk") で送る形に合わせる。
    if (publicKey != null) {
        putJsonObject("publicKey") {
            put("crv", "P-256")
            put("ext", true)
            putJsonArray("key_ops") { add("verify") }
            put("kty", "EC")
            put(
                key = "x",
                value = publicKey.x.toBase64Url(),
            )
            put(
                key = "y",
                value = publicKey.y.toBase64Url(),
            )
        }
    }
    put(
        key = "signature",
        value = signature.toBase64Url(),
    )
    // Web 版は自分が開いているページを return_to に足すが、403 の redirectTo には含まれない。アプリにはページが無いため、トップページにする。
    put("returnTo", "https://www.fanbox.cc/")
}.toString()

private fun readDerInteger(der: ByteArray, offset: Int): Pair<ByteArray, Int> {
    require(offset + 2 <= der.size) { "DER INTEGER header overruns the signature" }
    require(der[offset] == 0x02.toByte()) { "Expected DER INTEGER at $offset" }

    val length = der[offset + 1].toInt() and 0xFF
    val start = offset + 2

    require(start + length <= der.size) { "DER INTEGER overruns the signature" }

    return der.copyOfRange(start, start + length) to start + length
}

// DER の INTEGER は符号のための先頭の 0 を付け、上位の 0 を省くため、32 バイトに揃える。
private fun ByteArray.toFixedSize(): ByteArray {
    val trimmed = dropWhile { it == 0.toByte() }.toByteArray()

    require(trimmed.size <= 32) { "ECDSA component too large: ${trimmed.size}" }

    return ByteArray(32 - trimmed.size) + trimmed
}

private fun ByteArray.toBase64Url(): String = Base64.UrlSafe
    .withPadding(Base64.PaddingOption.ABSENT)
    .encode(this)

private fun errorValueOf(body: String?): String? = jsonObjectOf(body)?.let { root -> (root["error"] as? JsonPrimitive)?.contentOrNull }

private fun jsonObjectOf(body: String?): JsonObject? {
    if (body == null) return null

    return try {
        Json.parseToJsonElement(body) as? JsonObject
    } catch (_: SerializationException) {
        // HTML のエラーページなど、JSON でない応答は PoP の応答として扱わない
        null
    }
}
