package com.madeforu.sales.data

import com.madeforu.sales.core.ApiResult
import com.madeforu.sales.core.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * The one place that talks HTTP.
 *
 * Every response the API sends is an envelope: {"ok":true, ...} or
 * {"ok":false,"error":{"code","message"}}. Unwrapping it here means no
 * screen ever has to think about transport — a screen gets either the
 * payload it asked for or a message it can show.
 */
class ApiClient(private val prefs: Prefs) {

    private val json = Json {
        ignoreUnknownKeys = true      // the server may grow fields; old builds keep working
        coerceInputValues = true      // a null where a number is expected becomes 0, not a crash
        isLenient = true
        encodeDefaults = true
    }

    private val http = OkHttpClient.Builder()
        // A stall runs on patchy mobile data. These are long enough to ride
        // out a bad moment and short enough that a partner is not left
        // staring at a spinner wondering whether to tap again.
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        // Shared hosting sits behind a web firewall that decides what to
        // answer partly on who is asking, and OkHttp's own "okhttp/4.x" is
        // on more than one blocklist. A request carrying it is refused with
        // a 403 HTML page before PHP ever runs -- which is exactly what it
        // looks like when the very same address opens fine in the browser
        // and fails in the app. So ask the way a phone browser asks.
        .addInterceptor(
            object : Interceptor {
                override fun intercept(chain: Interceptor.Chain): Response =
                    chain.proceed(
                        chain.request().newBuilder()
                            .header("User-Agent", USER_AGENT)
                            .header("Accept-Language", "en-IN,en;q=0.9")
                            .build(),
                    )
            },
        )
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    /** GET endpoint.php?action=…&extra… */
    suspend fun get(endpoint: String, action: String, params: Map<String, String> = emptyMap()): ApiResult<JsonObject> =
        withContext(Dispatchers.IO) {
            val base = prefs.currentBaseUrl()
            val query = buildString {
                append("action=").append(encode(action))
                params.forEach { (k, v) ->
                    if (v.isNotBlank()) append("&").append(encode(k)).append("=").append(encode(v))
                }
            }
            val request = Request.Builder()
                .url("$base$endpoint?$query")
                .get()
                .applyAuth()
                .build()
            execute(request)
        }

    /** POST endpoint.php?action=… with a JSON body. */
    suspend fun post(endpoint: String, action: String, body: JsonObject = JsonObject(emptyMap())): ApiResult<JsonObject> =
        withContext(Dispatchers.IO) {
            val base = prefs.currentBaseUrl()
            val request = Request.Builder()
                .url("$base$endpoint?action=${encode(action)}")
                .post(json.encodeToString(JsonObject.serializer(), body).toRequestBody(jsonMedia))
                .applyAuth()
                .build()
            execute(request)
        }

    /**
     * POST endpoint.php?action=… as multipart: plain fields plus one file,
     * the way a browser form uploads. Used for receipts.
     */
    suspend fun upload(
        endpoint: String,
        action: String,
        fields: Map<String, String>,
        fileField: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
    ): ApiResult<JsonObject> =
        withContext(Dispatchers.IO) {
            val base = prefs.currentBaseUrl()
            val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            fields.forEach { (k, v) -> form.addFormDataPart(k, v) }
            form.addFormDataPart(fileField, fileName, bytes.toRequestBody(mimeType.toMediaType()))
            val request = Request.Builder()
                .url("$base$endpoint?action=${encode(action)}")
                .post(form.build())
                .applyAuth()
                .build()
            execute(request)
        }

    /**
     * GET endpoint.php?action=… for a file rather than JSON: the bytes and
     * their content type. An error still comes back as the usual envelope,
     * so its message reads the same as any other failure.
     */
    suspend fun download(endpoint: String, action: String, params: Map<String, String>): ApiResult<Pair<ByteArray, String>> =
        withContext(Dispatchers.IO) {
            val base = prefs.currentBaseUrl()
            val query = params.entries.joinToString("") { "&" + encode(it.key) + "=" + encode(it.value) }
            val request = Request.Builder()
                .url("$base$endpoint?action=${encode(action)}$query")
                .get()
                .applyAuth()
                .build()
            try {
                http.newCall(request).execute().use { response ->
                    val type = response.header("Content-Type").orEmpty()
                    val bytes = response.body?.bytes() ?: ByteArray(0)
                    if (response.isSuccessful && !type.startsWith("application/json")) {
                        ApiResult.Success(bytes to type.substringBefore(';').trim())
                    } else {
                        when (val r = parseEnvelope(String(bytes), response.code, request.url.toString())) {
                            is ApiResult.Failure -> r
                            is ApiResult.Success -> ApiResult.Failure("bad_response", "The server sent no file.")
                        }
                    }
                }
            } catch (e: IOException) {
                ApiResult.Failure(ApiResult.CODE_NETWORK, "Could not reach the server. Check the connection.")
            }
        }

    /**
     * PUT a body to a pre-signed storage link (the photo library's uploads).
     * No sign-in header: the link carries its own permission. Long write
     * timeouts, because a video on mobile data takes minutes, not seconds.
     */
    suspend fun putFile(url: String, body: okhttp3.RequestBody): ApiResult<Unit> =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url).put(body).build()
            try {
                uploadHttp.newCall(request).execute().use { response ->
                    if (response.isSuccessful) ApiResult.Success(Unit)
                    else ApiResult.Failure("storage", "The photo storage refused the file (HTTP ${response.code}).")
                }
            } catch (e: IOException) {
                ApiResult.Failure(ApiResult.CODE_NETWORK, "The upload was cut off. Check the connection and try again.")
            }
        }

    private val uploadHttp: OkHttpClient by lazy {
        http.newBuilder()
            .writeTimeout(2, TimeUnit.MINUTES)
            .readTimeout(2, TimeUnit.MINUTES)
            .build()
    }

    /** Decode a successful envelope into a typed model. */
    inline fun <reified T> decode(payload: JsonObject): T = jsonParser.decodeFromJsonElement<T>(payload)

    @PublishedApi
    internal val jsonParser: Json get() = json

    /** The absolute URL of a bill page, for the WebView preview and printing. */
    suspend fun billUrl(orderId: Int, thermal: Boolean): String {
        val base = prefs.currentBaseUrl()
        val token = prefs.currentToken().orEmpty()
        val size = if (thermal) "&size=thermal" else ""
        // Auth rides in the query because a WebView load cannot carry a
        // header — but as `auth`, never `token`. On bills.php `token` means
        // a bill's own public link token, so sending a session token there
        // looked up a bill that does not exist and the printer rendered
        // {"ok":false,...} instead of the document.
        return "${base}bills.php?action=html&order_id=$orderId$size&auth=${encode(token)}"
    }

    private suspend fun Request.Builder.applyAuth(): Request.Builder {
        val token = prefs.currentToken()
        if (!token.isNullOrBlank()) header("Authorization", "Bearer $token")
        header("Accept", "application/json")
        return this
    }

    private fun execute(request: Request): ApiResult<JsonObject> = try {
        http.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            parseEnvelope(raw, response.code, request.url.toString())
        }
    } catch (e: UnknownHostException) {
        ApiResult.Failure(ApiResult.CODE_NETWORK, "No internet connection.")
    } catch (e: SocketTimeoutException) {
        ApiResult.Failure(ApiResult.CODE_NETWORK, "The server took too long to answer. Try again.")
    } catch (e: IOException) {
        ApiResult.Failure(ApiResult.CODE_NETWORK, "Could not reach the server. Check the connection.")
    }

    /**
     * Turn a reply into the payload, or into a sentence worth reading.
     *
     * The message now names the URL that was actually called. "Check the
     * server address in Settings" on its own sent somebody to look at an
     * address that read perfectly correctly, because the fault was in
     * what the app appended to it, not in what they had typed. The URL
     * is the one thing they cannot see and the one thing that settles it.
     */
    private fun parseEnvelope(raw: String, code: Int, url: String): ApiResult<JsonObject> {
        if (raw.isBlank()) {
            return ApiResult.Failure(
                "empty",
                if (code == 403) {
                    // A refusal with nothing in the body is still a refusal,
                    // and blaming a half-finished upload for it would send
                    // somebody to re-upload files that are already there.
                    "$url was refused by the server (HTTP 403) with an empty reply. " +
                        "That is the host's firewall or the permissions on api/, not the " +
                        "address and not the app."
                } else {
                    "$url returned HTTP $code with an empty reply. That is usually a PHP " +
                        "fatal error with error display switched off — a file that is missing " +
                        "or half-uploaded. Re-upload the api/ folder."
                },
            )
        }
        val element: JsonElement = try {
            json.parseToJsonElement(raw)
        } catch (e: Exception) {
            // Shared hosting loves to prepend a warning or an HTML error
            // page. Say so plainly instead of "Unexpected character".
            val body = raw.trim()
            return ApiResult.Failure(
                "bad_response",
                when {
                    // 404 is worth its own sentence: it is not the address
                    // being wrong, it is one file not being on the server,
                    // which is what a part-finished upload looks like.
                    body.startsWith("<") && code == 404 ->
                        "$url is not on the server (HTTP 404). Upload the api/ folder again — " +
                            "that file is missing from it."
                    // 403 is the server refusing to run the file at all, so
                    // nothing the app sent is at fault and the address is
                    // not the thing to go and check. Quoting the page is
                    // the whole point: a host firewall, mod_security and a
                    // plain file permission all return 403 and read quite
                    // differently, and the words are what say which.
                    code == 403 ->
                        "$url was refused by the server (HTTP 403) before it reached the app. " +
                            "The address is right — the browser opens the same one. This is the " +
                            "host's firewall, or the permissions on the api/ folder. The page " +
                            "says: " + pageText(body)
                    body.startsWith("<") ->
                        "$url returned a web page instead of data (HTTP $code). " +
                            "Either the address is wrong or that file is not on the server."
                    else ->
                        "$url replied with something that is not data (HTTP $code). " +
                            "It begins: " + body.lineSequence().first().take(160)
                },
            )
        }
        val obj = element as? JsonObject
            ?: return ApiResult.Failure(
                "bad_response",
                "$url replied with data the app could not use (HTTP $code).",
            )

        val ok = (obj["ok"] as? JsonPrimitive)?.content == "true"
        if (ok) return ApiResult.Success(obj)

        val error = obj["error"]?.jsonObject
        return ApiResult.Failure(
            error?.get("code")?.jsonPrimitive?.content ?: "failed",
            error?.get("message")?.jsonPrimitive?.content
                ?: "Something went wrong (HTTP $code) at $url.",
        )
    }

    /**
     * The readable sentence out of an HTML error page.
     *
     * A 403 from a host's bot firewall, one from mod_security and one from
     * plain file permissions are the same status code and three different
     * sentences — and the sentence is the part that says which of the
     * three to go and fix.
     */
    private fun pageText(html: String): String {
        val stripped = html
            .replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
            .replace(Regex("<[^>]*>"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (stripped.isEmpty()) "(nothing readable)" else stripped.take(200)
    }

    private fun encode(v: String): String = java.net.URLEncoder.encode(v, "UTF-8")

    companion object {
        /**
         * What the app calls itself on the wire.
         *
         * Browser-shaped on purpose, with the app's own name on the end so
         * the access log still shows which requests are ours. The default
         * OkHttp agent is what a shared host's firewall blocks.
         */
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/122.0.0.0 Mobile Safari/537.36 MadeForU/1.0"

        /** Small helper so call sites read as `body { "id" to 4 }`. */
        fun body(build: MutableMap<String, JsonElement>.() -> Unit): JsonObject {
            val map = LinkedHashMap<String, JsonElement>()
            map.build()
            return JsonObject(map)
        }

        fun str(v: String?): JsonElement = if (v == null) JsonPrimitive("") else JsonPrimitive(v)
        fun num(v: Number): JsonElement = JsonPrimitive(v)
        fun bool(v: Boolean): JsonElement = JsonPrimitive(v)
        fun empty(): JsonObject = buildJsonObject { }
    }
}
