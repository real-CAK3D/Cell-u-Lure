package com.cellyoulure.app

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Talks to the cly-pair Supabase edge function. Call from a background thread. */
object PairingApi {
    private val http = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()

    data class Created(val code: String, val expiresAt: Long)
    data class Redeemed(val primaryId: String, val primaryName: String, val pairKey: String)

    private fun post(body: JSONObject): JSONObject {
        val req = Request.Builder()
            .url("${BuildConfig.SUPABASE_URL}/functions/v1/cly-pair")
            .header("Authorization", "Bearer ${BuildConfig.SUPABASE_ANON_KEY}")
            .header("apikey", BuildConfig.SUPABASE_ANON_KEY)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse { JSONObject() }
            if (!resp.isSuccessful) throw IOException(json.optString("error").ifEmpty { "Server error ${resp.code}" })
            return json
        }
    }

    fun create(primaryId: String, primaryName: String, pairKey: String): Created {
        val j = post(
            JSONObject().put("action", "create").put("primary_id", primaryId)
                .put("primary_name", primaryName).put("pair_key", pairKey)
        )
        return Created(j.getString("code"), Instant.parse(j.getString("expires_at")).toEpochMilli())
    }

    fun redeem(code: String): Redeemed {
        val j = post(JSONObject().put("action", "redeem").put("code", code.trim()))
        return Redeemed(j.getString("primary_id"), j.getString("primary_name"), j.getString("pair_key"))
    }
}
