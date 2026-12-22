package com.mumaomeme.bilidanmaku.core

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

object SyncCrypto {
    private fun keygen() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
    fun parse(encoded: String): ECPublicKey {
        val key = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.getDecoder().decode(encoded))) as ECPublicKey
        val ref = (keygen().generateKeyPair().public as ECPublicKey).params
        require(key.params.run { curve == ref.curve && order == ref.order && generator == ref.generator && cofactor == ref.cofactor })
        return key
    }

    fun encrypt(peer: ECPublicKey, token: String, id: String, payload: JSONObject): JSONObject {
        val pair = keygen().generateKeyPair()
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(peer, true)
            generateSecret()
        }
        fun mac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }
        val prk = mac(token.toByteArray(), secret)
        val key = mac(prk, "pocket-sync-v3".toByteArray() + 1.toByte())
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
        val plain = payload.toString().toByteArray()
        try {
            val ciphertext = Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(id.toByteArray())
                doFinal(plain)
            }
            val b64 = Base64.getEncoder()
            return JSONObject().put("state","approved").put("server_pub_spki",b64.encodeToString(pair.public.encoded))
                .put("nonce",b64.encodeToString(nonce)).put("ciphertext",b64.encodeToString(ciphertext))
        } finally {
            listOf(secret, prk, key, plain).forEach { it.fill(0) }
        }
    }
}

class PhoneSync(private val token: String, private val clock: () -> Long = { System.nanoTime()/1000000 }) {
    class Request(val id: String, val key: ECPublicKey, val pc: String, val rooms: Boolean, val cookie: Boolean)
    private var request: Request? = null
    private var deadline = 0L
    private var result: JSONObject? = null
    private val used = mutableSetOf<String>()
    private var closed = false

    @Synchronized fun begin(body: JSONObject): Request? {
        val id = body.get("request_id") as String
        val pc = (body.get("computer_name") as String).trim()
        val rooms = body.get("want_rooms") as Boolean
        val cookie = body.get("want_cookie") as Boolean
        require(id.matches(Regex("[a-zA-Z0-9_-]{1,96}")) && pc.length in 1..80 && pc.none { it.isISOControl() } && (rooms || cookie))
        if (closed || id in used || used.size >= 1024 || request != null && clock() < deadline && result?.optString("state") != "denied") return null
        val key = SyncCrypto.parse(body.get("client_pub_spki") as String)
        used.add(id)
        deadline = clock() + 90000
        result = null
        return Request(id, key, pc, rooms, cookie).also { request = it }
    }

    @Synchronized fun pending(r: Request) = request === r && result == null && clock() < deadline
    @Synchronized fun decide(r: Request, payload: JSONObject?) {
        if (!pending(r)) return
        result = if (payload == null) JSONObject().put("state","denied") else SyncCrypto.encrypt(r.key,token,r.id,payload)
    }
    @Synchronized fun poll(id: String): Pair<String,JSONObject> {
        fun state(name: String) = JSONObject().put("state",name)
        if (request?.id != id) return "404 Not Found" to state("expired")
        if (clock() >= deadline) {
            result = null
            return "410 Gone" to state("expired")
        }
        val bundle = result ?: return "202 Accepted" to state("pending")
        if (bundle.optString("state") == "denied") return "403 Forbidden" to bundle
        request = null
        result = null
        return "200 OK" to bundle
    }
    @Synchronized fun expire(r: Request) {
        if (request === r && clock() >= deadline) result = null
    }
    @Synchronized fun close() { closed = true; request = null; result = null }
}
