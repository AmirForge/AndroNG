package com.v2ray.ang.handler

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

internal object ContentProof : Interceptor {
    const val EXITS = "/api/v2/exits"
    const val PATH = "/api/v2/content"
    private const val ALIAS = "andro.content.v2"
    private val json = "application/json".toMediaType()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.encodedPath !in setOf(PATH, EXITS)) return chain.proceed(request)
        if (!request.url.isHttps) throw IOException("HTTPS required")
        try {
            val challenge = chain.proceed(request.newBuilder()
                .url(request.url.resolve("$PATH/challenge")!!)
                .post("{}".toRequestBody(json)).build()).use {
                if (it.code != 200) throw IOException("Content challenge unavailable")
                JSONObject(it.body!!.string())
            }
            val payload = if (request.url.encodedPath == EXITS) requireNotNull(request.tag(String::class.java)) else null
            val proof = sign(challenge.getString("nonce"), challenge.getString("enrollment"), payload)
            return chain.proceed(request.newBuilder().header("X-Exit-Api","1").post(proof.toRequestBody(json)).build())
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Android key attestation unavailable", e)
        }
    }

    private fun encode(data: ByteArray) = Base64.encodeToString(data, Base64.NO_WRAP)

    @Synchronized
    private fun sign(nonce: String, enrollment: String, payload: String?): String {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(ALIAS)) {
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            generator.initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setAttestationChallenge(enrollment.toByteArray())
                .build())
            generator.generateKeyPair()
        }
        val certificates = JSONArray()
        store.getCertificateChain(ALIAS).forEach { certificates.put(encode(it.encoded)) }
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(store.getKey(ALIAS, null) as PrivateKey)
            val message = if (payload == null) "POST $PATH\n$nonce" else "POST $EXITS\n$nonce\n$payload"
            update(message.toByteArray())
            sign()
        }
        return JSONObject().put("chain", certificates).put("nonce", nonce)
            .put("signature", encode(signature)).put("payload", payload).toString()
    }
}
