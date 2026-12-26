package com.pagepatch.core.crypto

import com.pagepatch.core.PdfError
import com.pagepatch.core.fonts.jsToInt32
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfBool
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfString
import java.security.MessageDigest
import java.text.Normalizer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Port of crypto/standard.ts: the standard security handler, RC4 and AES (V1, V2, V4, V5; R2 to R6). */
private val PASSWORD_PADDING = byteArrayOf(
    0x28, 0xbf, 0x4e, 0x5e, 0x4e, 0x75, 0x8a, 0x41, 0x64, 0x00, 0x4e, 0x56, 0xff, 0xfa, 0x01, 0x08,
    0x2e, 0x2e, 0x00, 0xb6, 0xd0, 0x68, 0x3e, 0x80, 0x2f, 0x0c, 0xa9, 0xfe, 0x64, 0x53, 0x69, 0x7a,
)

private fun byteArrayOf(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

enum class CipherMethod { NONE, RC4, AES128, AES256 }

fun rc4(key: ByteArray, data: ByteArray): ByteArray {
    val s = IntArray(256) { it }
    var j = 0
    for (i in 0 until 256) {
        j = (j + s[i] + (key[i % key.size].toInt() and 0xff)) and 0xff
        val t = s[i]; s[i] = s[j]; s[j] = t
    }
    val out = ByteArray(data.size)
    var a = 0
    var b = 0
    for (k in data.indices) {
        a = (a + 1) and 0xff
        b = (b + s[a]) and 0xff
        val t = s[a]; s[a] = s[b]; s[b] = t
        out[k] = (data[k].toInt() xor s[(s[a] + s[b]) and 0xff]).toByte()
    }
    return out
}

private fun digest(alg: String, vararg parts: ByteArray): ByteArray {
    val h = MessageDigest.getInstance(alg)
    for (p in parts) h.update(p)
    return h.digest()
}

private fun md5(vararg parts: ByteArray) = digest("MD5", *parts)

/** Uint8Array.subarray(0, n): n is truncated toward zero and clamped. */
private fun ByteArray.head(n: Double): ByteArray = copyOfRange(0, Math.max(0.0, Math.min(size.toDouble(), Math.floor(n))).toInt())
private fun ByteArray.sub(from: Int, to: Int): ByteArray = copyOfRange(Math.min(from, size), Math.min(to, size))
private fun ByteArray.xorAll(i: Int) = ByteArray(size) { (this[it].toInt() xor i).toByte() }

private fun aes(mode: Int, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
    // The key length picks AES-128 or AES-256, as 'aes-128-cbc' / 'aes-256-cbc' do in Node.
    val c = Cipher.getInstance("AES/CBC/NoPadding")
    c.init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
    return c.doFinal(data)
}

fun aesDecrypt(key: ByteArray, data: ByteArray): ByteArray {
    if (data.size < 16) return ByteArray(0)
    val iv = data.copyOfRange(0, 16)
    val body = data.copyOfRange(16, data.size)
    // PDF writers in the wild produce bad padding; decrypt raw and strip valid PKCS#7 padding only.
    val usable = body.copyOfRange(0, body.size - body.size % 16)
    val out = if (usable.isEmpty()) ByteArray(0) else aes(Cipher.DECRYPT_MODE, key, iv, usable)
    val pad = if (out.isEmpty()) 0 else out[out.size - 1].toInt() and 0xff
    if (pad in 1..16 && out.size >= pad && (out.size - pad until out.size).all { (out[it].toInt() and 0xff) == pad }) {
        return out.copyOfRange(0, out.size - pad)
    }
    return out
}

/** AES-CBC encryption without padding (`data` is a whole number of blocks), as hashR6 uses it. */
fun aesEncryptNoPad(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray = aes(Cipher.ENCRYPT_MODE, key, iv, data)

private fun padPassword(pw: ByteArray): ByteArray {
    val out = ByteArray(32)
    val n = Math.min(32, pw.size)
    System.arraycopy(pw, 0, out, 0, n)
    System.arraycopy(PASSWORD_PADDING, 0, out, n, 32 - n)
    return out
}

private fun le32(v: Int) = byteArrayOf(v and 0xff, (v shr 8) and 0xff, (v shr 16) and 0xff, (v ushr 24) and 0xff)

class EncryptParams(
    val v: Double,
    val r: Double,
    val lengthBytes: Double,
    val o: ByteArray,
    val u: ByteArray,
    val oe: ByteArray? = null,
    val ue: ByteArray? = null,
    val p: Int,
    val id0: ByteArray,
    val encryptMetadata: Boolean,
    val stmMethod: CipherMethod,
    val strMethod: CipherMethod,
)

/** Algorithm 2 (R2–R4). */
fun computeLegacyKey(params: EncryptParams, password: ByteArray): ByteArray {
    val parts = arrayListOf(padPassword(password), params.o, le32(params.p), params.id0)
    if (params.r >= 4 && !params.encryptMetadata) parts.add(byteArrayOf(0xff, 0xff, 0xff, 0xff))
    var h = md5(*parts.toTypedArray())
    val n = if (params.r == 2.0) 5.0 else params.lengthBytes
    if (params.r >= 3) for (i in 0 until 50) h = md5(h.head(n))
    return h.head(n)
}

/** Algorithms 4/5: the U value for a given key. */
fun computeLegacyU(params: EncryptParams, key: ByteArray): ByteArray {
    if (params.r == 2.0) return rc4(key, PASSWORD_PADDING)
    var x = rc4(key, md5(PASSWORD_PADDING, params.id0))
    for (i in 1..19) x = rc4(key.xorAll(i), x)
    return x + ByteArray(16)
}

/** Algorithm 3: the O value (also used to recover the user password from the owner password). */
private fun ownerRc4Key(r: Double, lengthBytes: Double, ownerPassword: ByteArray): ByteArray {
    var h = md5(padPassword(ownerPassword))
    if (r >= 3) for (i in 0 until 50) h = md5(h)
    return h.head(if (r == 2.0) 5.0 else lengthBytes)
}

fun computeLegacyO(r: Double, lengthBytes: Double, ownerPassword: ByteArray, userPassword: ByteArray): ByteArray {
    val key = ownerRc4Key(r, lengthBytes, ownerPassword)
    var x = rc4(key, padPassword(userPassword))
    if (r >= 3) for (i in 1..19) x = rc4(key.xorAll(i), x)
    return x
}

private fun checkLegacyUser(params: EncryptParams, password: ByteArray): ByteArray? {
    val key = computeLegacyKey(params, password)
    val u = computeLegacyU(params, key)
    val cmpLen = if (params.r == 2.0) 32 else 16
    return if (u.sub(0, cmpLen).contentEquals(params.u.sub(0, cmpLen))) key else null
}

private fun checkLegacyOwner(params: EncryptParams, password: ByteArray): ByteArray? {
    val key = ownerRc4Key(params.r, params.lengthBytes, password)
    var x = params.o.sub(0, 32)
    if (params.r == 2.0) x = rc4(key, x)
    else for (i in 19 downTo 0) x = rc4(key.xorAll(i), x)
    return checkLegacyUser(params, x)
}

/** Algorithm 2.B (R6); R5 uses a single SHA-256. */
fun hashR6(password: ByteArray, salt: ByteArray, udata: ByteArray, r: Double): ByteArray {
    var k = digest("SHA-256", password, salt, udata)
    if (r == 5.0) return k
    var i = 0
    while (true) {
        val k1 = password + k + udata
        val block = ByteArray(k1.size * 64)
        for (j in 0 until 64) System.arraycopy(k1, 0, block, j * k1.size, k1.size)
        val e = aesEncryptNoPad(k.copyOfRange(0, 16), k.copyOfRange(16, 32), block)
        var mod = 0
        for (j in 0 until 16) mod += e[j].toInt() and 0xff
        mod %= 3
        k = digest(if (mod == 0) "SHA-256" else if (mod == 1) "SHA-384" else "SHA-512", e)
        if (i >= 63 && (e[e.size - 1].toInt() and 0xff) <= i - 32) break
        i++
    }
    return k.copyOfRange(0, 32)
}

private fun checkAes256(params: EncryptParams, password: ByteArray): ByteArray? {
    val pw = password.sub(0, 127)
    val zeroIv = ByteArray(16)
    val u48 = params.u.sub(0, 48)
    fun decryptKey(wrapped: ByteArray?, k: ByteArray): ByteArray? {
        if (wrapped == null || wrapped.size < 32) return null
        return aes(Cipher.DECRYPT_MODE, k, zeroIv, wrapped.copyOfRange(0, 32))
    }
    if (hashR6(pw, params.o.sub(32, 40), u48, params.r).contentEquals(params.o.sub(0, 32))) {
        return decryptKey(params.oe, hashR6(pw, params.o.sub(40, 48), u48, params.r))
    }
    if (hashR6(pw, params.u.sub(32, 40), ByteArray(0), params.r).contentEquals(params.u.sub(0, 32))) {
        return decryptKey(params.ue, hashR6(pw, params.u.sub(40, 48), ByteArray(0), params.r))
    }
    return null
}

private fun bytesOf(obj: PdfObject?): ByteArray? = when (obj) {
    is PdfString -> obj.asBytes()
    is PdfHexString -> obj.asBytes()
    else -> null
}

private fun methodFromCfm(cfm: PdfObject?, v: Double): CipherMethod {
    if (cfm !is PdfName) return CipherMethod.NONE
    return when (cfm.decodeText()) {
        "V2" -> CipherMethod.RC4
        "AESV2" -> CipherMethod.AES128
        "AESV3" -> CipherMethod.AES256
        "None" -> CipherMethod.NONE
        else -> throw PdfError(PdfError.Code.UNSUPPORTED_ENCRYPTION, "Unsupported crypt filter method ${cfm.decodeText()} (V${com.pagepatch.core.pdf.JsNumber.toJsString(v)})")
    }
}

fun readEncryptParams(encrypt: PdfDict, idArray: PdfArray?): EncryptParams {
    val filter = encrypt.lookup("Filter")
    if (filter !is PdfName || filter.decodeText() != "Standard") {
        val name = if (filter is PdfName) filter.decodeText() else "unknown"
        throw PdfError(PdfError.Code.UNSUPPORTED_ENCRYPTION, "Unsupported security handler \"$name\" (only the standard password handler is supported)")
    }
    fun num(key: String, dflt: Double): Double = (encrypt.lookup(key) as? PdfNumber)?.value ?: dflt
    val v = num("V", 0.0)
    val r = num("R", 2.0)
    val o = bytesOf(encrypt.lookup("O"))
    val u = bytesOf(encrypt.lookup("U"))
    if (o == null || u == null) throw PdfError(PdfError.Code.INVALID_PDF, "Encrypt dictionary lacks /O or /U")
    val em = encrypt.lookup("EncryptMetadata")
    val id0 = if (idArray != null) bytesOf(if (idArray.size() > 0) idArray.lookup(0) else null) ?: ByteArray(0) else ByteArray(0)
    var stmMethod = CipherMethod.RC4
    var strMethod = CipherMethod.RC4
    var lengthBytes = if (v == 1.0) 5.0 else num("Length", 40.0) / 8
    if (v == 4.0 || v == 5.0) {
        val cf = encrypt.lookup("CF")
        fun resolve(key: String): CipherMethod {
            val name = encrypt.lookup(key)
            val n = if (name is PdfName) name.decodeText() else "Identity"
            if (n == "Identity") return CipherMethod.NONE
            val filterDict = (cf as? PdfDict)?.lookup(n) as? PdfDict ?: throw PdfError(PdfError.Code.INVALID_PDF, "Crypt filter $n not found")
            val len = filterDict.lookup("Length")
            if (len is PdfNumber && v == 4.0) lengthBytes = if (len.value > 32) len.value / 8 else len.value
            return methodFromCfm(filterDict.lookup("CFM"), v)
        }
        stmMethod = resolve("StmF")
        strMethod = resolve("StrF")
        if (v == 5.0) lengthBytes = 32.0
    } else if (v != 1.0 && v != 2.0) {
        throw PdfError(PdfError.Code.UNSUPPORTED_ENCRYPTION, "Unsupported encryption version V${com.pagepatch.core.pdf.JsNumber.toJsString(v)}")
    }
    if (lengthBytes < 5 || lengthBytes > 32) lengthBytes = 16.0
    return EncryptParams(
        v = v, r = r, lengthBytes = lengthBytes, o = o, u = u,
        oe = bytesOf(encrypt.lookup("OE")), ue = bytesOf(encrypt.lookup("UE")),
        p = jsToInt32(num("P", 0.0)), id0 = id0,
        encryptMetadata = em !is PdfBool || em.value,
        stmMethod = stmMethod, strMethod = strMethod,
    )
}

class StandardDecryptor private constructor(val params: EncryptParams, private val fileKey: ByteArray) {
    private fun objectKey(objNum: Int, gen: Int, method: CipherMethod): ByteArray {
        if (method == CipherMethod.AES256) return fileKey
        val extra = byteArrayOf(objNum and 0xff, (objNum shr 8) and 0xff, (objNum shr 16) and 0xff, gen and 0xff, (gen shr 8) and 0xff)
        val salt = if (method == CipherMethod.AES128) byteArrayOf(0x73, 0x41, 0x6c, 0x54) else ByteArray(0)
        return md5(fileKey, extra, salt).head(Math.min(fileKey.size + 5, 16).toDouble())
    }

    private fun run(method: CipherMethod, objNum: Int, gen: Int, data: ByteArray): ByteArray {
        if (method == CipherMethod.NONE) return data
        val key = objectKey(objNum, gen, method)
        return if (method == CipherMethod.RC4) rc4(key, data) else aesDecrypt(key, data)
    }

    fun decryptString(objNum: Int, gen: Int, data: ByteArray) = run(params.strMethod, objNum, gen, data)
    fun decryptStream(objNum: Int, gen: Int, data: ByteArray) = run(params.stmMethod, objNum, gen, data)

    companion object {
        /** Tries the password as user then owner password. Returns null when it doesn't match. */
        fun open(params: EncryptParams, password: String): StandardDecryptor? {
            val pw = if (params.r >= 5) Normalizer.normalize(password, Normalizer.Form.NFKC).toByteArray(Charsets.UTF_8)
            else ByteArray(password.length) { password[it].code.toByte() }
            val key = if (params.r >= 5) checkAes256(params, pw) else checkLegacyUser(params, pw) ?: checkLegacyOwner(params, pw)
            return key?.let { StandardDecryptor(params, it) }
        }
    }
}
