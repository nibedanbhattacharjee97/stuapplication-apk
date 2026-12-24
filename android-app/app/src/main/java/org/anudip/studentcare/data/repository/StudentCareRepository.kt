package org.anudip.studentcare.data.repository

import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.anudip.studentcare.BuildConfig
import org.anudip.studentcare.data.local.FaqCatalog
import org.anudip.studentcare.data.local.SessionDataStore
import org.anudip.studentcare.data.model.ApiErrorResponse
import org.anudip.studentcare.data.model.ExistingStudentVerifyRequest
import org.anudip.studentcare.data.model.FaqsResponse
import org.anudip.studentcare.data.model.NewStudentRequest
import org.anudip.studentcare.data.model.PinLookupResponse
import org.anudip.studentcare.data.model.StudentSession
import org.anudip.studentcare.data.model.StudentType
import org.anudip.studentcare.data.model.SupportTicketRequest
import org.anudip.studentcare.data.model.SupportTicketResponse
import org.anudip.studentcare.data.model.TranslateRequest
import org.anudip.studentcare.data.model.TranslateResponse
import org.anudip.studentcare.data.remote.AnudipApiService
import org.anudip.studentcare.data.remote.NetworkModule
import retrofit2.Response
import java.io.IOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

sealed class RepoResult<out T> {
    data class Success<T>(val data: T) : RepoResult<T>()
    data class Error(val message: String, val isUnauthorized: Boolean = false) : RepoResult<Nothing>()
}

private sealed class WebhookResult {
    data object Success : WebhookResult()
    data class Rejected(val message: String) : WebhookResult()
    data object Unavailable : WebhookResult()
}

class StudentCareRepository(
    private val apiService: AnudipApiService?,
    private val sessionDataStore: SessionDataStore
) {
    private val gson = Gson()
    private val publicClient = NetworkModule.publicHttpClient

    val sessionFlow: Flow<StudentSession?> = sessionDataStore.sessionFlow

    suspend fun submitNewStudent(
        name: String,
        mobileNumber: String,
        pinCode: String,
        state: String
    ): RepoResult<StudentSession> {
        val cleanName = sanitizeForSpreadsheet(name)
        val cleanMobile = mobileNumber.trim()
        val cleanPin = pinCode.trim()
        val cleanState = sanitizeForSpreadsheet(state)

        val primary = safeCall(
            call = { service ->
                service.submitNewStudent(
                    NewStudentRequest(
                        name = cleanName,
                        mobileNumber = cleanMobile,
                        pinCode = cleanPin,
                        state = cleanState
                    )
                )
            },
            onSuccess = { body ->
                val session = StudentSession(
                    token = body.token,
                    expiresAtEpochMs = body.expiresAtEpochMs,
                    studentType = StudentType.NEW_STUDENT,
                    name = body.name,
                    mobileNumber = body.mobileNumber ?: cleanMobile,
                    pinCode = body.pinCode ?: cleanPin,
                    state = body.state ?: cleanState,
                    preferredLanguage = "English"
                )
                sessionDataStore.saveSession(session)
                session
            }
        )

        if (primary is RepoResult.Success) return primary

        // Preserve explicit backend validation errors (4xx); only fall back on unreachable/proxy-blocked backend
        if (primary is RepoResult.Error && !primary.message.startsWith(BACKEND_UNREACHABLE_PREFIX)) {
            return primary
        }

        // Optional direct Google Apps Script webhook sync if configured
        postToGoogleSheetsWebhook(
            mapOf(
                "eventType" to "NEW_STUDENT",
                "name" to cleanName,
                "mobileNumber" to cleanMobile,
                "pinCode" to cleanPin,
                "state" to cleanState,
                "consentAccepted" to true,
                "consentVersion" to "DPDP-2023-v1",
                "timestamp" to isoNowUtc()
            )
        )

        val localSession = StudentSession(
            token = "local-${UUID.randomUUID()}",
            expiresAtEpochMs = System.currentTimeMillis() + SESSION_TTL_MS,
            studentType = StudentType.NEW_STUDENT,
            name = cleanName,
            mobileNumber = cleanMobile,
            pinCode = cleanPin,
            state = cleanState,
            preferredLanguage = "English"
        )
        sessionDataStore.saveSession(localSession)
        return RepoResult.Success(localSession)
    }

    suspend fun verifyExistingStudent(
        name: String,
        mobileNumber: String?,
        studentId: String
    ): RepoResult<StudentSession> {
        val cleanName = sanitizeForSpreadsheet(name)
        val cleanMobile = mobileNumber?.trim()?.takeIf { it.isNotEmpty() }
        val cleanStudentId = studentId.trim().uppercase()

        val primary = safeCall(
            call = { service ->
                service.verifyExistingStudent(
                    ExistingStudentVerifyRequest(
                        name = cleanName,
                        mobileNumber = cleanMobile,
                        studentId = cleanStudentId
                    )
                )
            },
            onSuccess = { body ->
                val session = StudentSession(
                    token = body.token,
                    expiresAtEpochMs = body.expiresAtEpochMs,
                    studentType = StudentType.EXISTING_STUDENT,
                    name = body.name,
                    studentId = body.studentId ?: cleanStudentId,
                    mobileNumber = body.mobileNumber ?: cleanMobile.orEmpty(),
                    preferredLanguage = "English"
                )
                sessionDataStore.saveSession(session)
                session
            }
        )

        if (primary is RepoResult.Success) return primary

        if (primary is RepoResult.Error && !primary.message.startsWith(BACKEND_UNREACHABLE_PREFIX)) {
            return primary
        }

        when (
            val webhookRes = postToGoogleSheetsWebhook(
                mapOf(
                    "eventType" to "EXISTING_STUDENT",
                    "name" to cleanName,
                    "mobileNumber" to (cleanMobile ?: ""),
                    "studentId" to cleanStudentId,
                    "consentAccepted" to true,
                    "consentVersion" to "DPDP-2023-v1",
                    "timestamp" to isoNowUtc()
                )
            )
        ) {
            is WebhookResult.Rejected -> return RepoResult.Error(webhookRes.message)
            is WebhookResult.Unavailable -> {
                if (BuildConfig.GOOGLE_SHEETS_WEBHOOK_URL.isNotBlank()) {
                    return RepoResult.Error(
                        "Unable to verify your Student ID right now. Please check your internet connection and try again."
                    )
                }
            }
            is WebhookResult.Success -> Unit
        }

        val localSession = StudentSession(
            token = "local-${UUID.randomUUID()}",
            expiresAtEpochMs = System.currentTimeMillis() + SESSION_TTL_MS,
            studentType = StudentType.EXISTING_STUDENT,
            name = cleanName,
            studentId = cleanStudentId,
            mobileNumber = cleanMobile.orEmpty(),
            preferredLanguage = "English"
        )
        sessionDataStore.saveSession(localSession)
        return RepoResult.Success(localSession)
    }

    suspend fun fetchFaqs(): RepoResult<FaqsResponse> {
        val primary = safeCall(
            call = { service -> service.getFaqs() },
            onSuccess = { it }
        )
        if (primary is RepoResult.Success) return primary
        if (primary is RepoResult.Error && primary.isUnauthorized) return primary
        return RepoResult.Success(defaultFaqFallback())
    }

    suspend fun lookupPinCode(pinCode: String): RepoResult<PinLookupResponse> {
        val primary = safeCall(
            call = { service -> service.lookupPinCode(pinCode) },
            onSuccess = { it }
        )
        if (primary is RepoResult.Success) return primary

        val direct = lookupPinCodeFromIndiaPost(pinCode)
        if (direct != null) {
            return RepoResult.Success(direct)
        }

        val inferred = FaqCatalog.inferStateFromPinPrefix(pinCode)
        return if (inferred != null) {
            RepoResult.Success(PinLookupResponse(pinCode = pinCode, state = inferred, district = null))
        } else {
            RepoResult.Error("Unable to detect State from Pin Code.")
        }
    }

    suspend fun translateQa(
        question: String,
        answer: String,
        targetLanguage: String
    ): RepoResult<TranslateResponse> {
        if (targetLanguage == "English") {
            return RepoResult.Success(
                TranslateResponse(
                    targetLanguage = "English",
                    translatedQuestion = question,
                    translatedAnswer = answer
                )
            )
        }

        val primary = safeCall(
            call = { service ->
                service.translateQa(
                    TranslateRequest(
                        question = question,
                        answer = answer,
                        targetLanguage = targetLanguage
                    )
                )
            },
            onSuccess = { it }
        )
        if (primary is RepoResult.Success) return primary

        val directTranslated = translateDirectViaPublicEndpoint(question, answer, targetLanguage)
        return if (directTranslated != null) {
            RepoResult.Success(directTranslated)
        } else {
            RepoResult.Error("Unable to translate into $targetLanguage right now. Please check your internet connection.")
        }
    }

    suspend fun submitSupportTicket(
        subject: String,
        message: String,
        attachmentBase64: String?,
        attachmentMimeType: String?,
        studentName: String? = null,
        studentId: String? = null
    ): RepoResult<SupportTicketResponse> {
        val cleanSubject = sanitizeForSpreadsheet(subject)
        val cleanMessage = sanitizeForSpreadsheet(message)
        if (attachmentBase64 != null && attachmentBase64.length > MAX_ATTACHMENT_BASE64_CHARS) {
            return RepoResult.Error("Attached image is too large. Please choose a smaller image.")
        }

        val primary = safeCall(
            call = { service ->
                service.submitSupportTicket(
                    SupportTicketRequest(
                        subject = cleanSubject,
                        message = cleanMessage,
                        attachmentBase64 = attachmentBase64,
                        attachmentMimeType = attachmentMimeType
                    )
                )
            },
            onSuccess = { it }
        )
        if (primary is RepoResult.Success) return primary

        if (primary is RepoResult.Error && !primary.message.startsWith(BACKEND_UNREACHABLE_PREFIX)) {
            return primary
        }

        val ticketId = "ASC-${System.currentTimeMillis().toString(36).uppercase()}"
        val payload = buildMap<String, Any?> {
            put("eventType", "SUPPORT_TICKET")
            put("ticketId", ticketId)
            if (!studentName.isNullOrBlank()) put("studentName", sanitizeForSpreadsheet(studentName))
            if (!studentId.isNullOrBlank()) put("studentId", studentId.trim().uppercase())
            put("subject", cleanSubject)
            put("message", cleanMessage)
            put("hasAttachment", !attachmentBase64.isNullOrBlank())
            put("timestamp", isoNowUtc())
        }
        val webhookRes = postToGoogleSheetsWebhook(payload)

        return when (webhookRes) {
            is WebhookResult.Success -> RepoResult.Success(
                SupportTicketResponse(
                    success = true,
                    ticketId = ticketId,
                    message = "Your query has been submitted to Anudip Student Care."
                )
            )
            is WebhookResult.Rejected -> RepoResult.Error(webhookRes.message)
            is WebhookResult.Unavailable -> RepoResult.Error(
                "Support ticket sync is unavailable right now. Please use Chat on WhatsApp, Helpline (1800-120-5300), or Email Us (info@anudip.org)."
            )
        }
    }

    suspend fun updatePreferredLanguage(language: String) {
        sessionDataStore.updatePreferredLanguage(language)
    }

    suspend fun logout() {
        sessionDataStore.clearSession()
    }

    private suspend fun lookupPinCodeFromIndiaPost(pinCode: String): PinLookupResponse? =
        withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url("https://api.postalpincode.in/pincode/$pinCode")
                    .header("Accept", "application/json")
                    .get()
                    .build()
                publicClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string().orEmpty()
                    val root = JsonParser.parseString(body).asJsonArray
                    val first = root.firstOrNull()?.asJsonObject ?: return@use null
                    if (first.get("Status")?.asString != "Success") return@use null
                    val postOffices = first.getAsJsonArray("PostOffice") ?: return@use null
                    val po = postOffices.firstOrNull()?.asJsonObject ?: return@use null
                    val state = po.get("State")?.asString?.trim().orEmpty()
                    val district = po.get("District")?.asString?.trim()
                    if (state.isNotEmpty()) {
                        PinLookupResponse(pinCode = pinCode, state = state, district = district)
                    } else {
                        null
                    }
                }
            }.getOrNull()
        }

    private suspend fun translateDirectViaPublicEndpoint(
        question: String,
        answer: String,
        targetLanguage: String
    ): TranslateResponse? = withContext(Dispatchers.IO) {
        val code = LANGUAGE_CODES[targetLanguage] ?: return@withContext null
        val translatedQ = translateSingleText(question, code) ?: return@withContext null
        val translatedA = translateSingleText(answer, code) ?: return@withContext null
        TranslateResponse(
            targetLanguage = targetLanguage,
            translatedQuestion = translatedQ,
            translatedAnswer = translatedA
        )
    }

    private fun translateSingleText(text: String, targetCode: String): String? {
        val viaGoogle = runCatching {
            val encoded = URLEncoder.encode(text, "UTF-8")
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=$targetCode&dt=t&q=$encoded"
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
                .build()
            publicClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                val arr = JsonParser.parseString(body).asJsonArray
                val segments = arr.get(0)?.asJsonArray ?: return@use null
                val sb = StringBuilder()
                for (el in segments) {
                    val seg = el.asJsonArray
                    val piece = seg.get(0)?.asString
                    if (piece != null) sb.append(piece)
                }
                sb.toString().trim().takeIf { it.isNotEmpty() }
            }
        }.getOrNull()
        if (!viaGoogle.isNullOrBlank()) return viaGoogle

        return translateViaMyMemory(text, targetCode)
    }

    private fun translateViaMyMemory(text: String, targetCode: String): String? {
        val chunks = splitIntoChunks(text, 450)
        val out = mutableListOf<String>()
        for (chunk in chunks) {
            val translated = runCatching {
                val encoded = URLEncoder.encode(chunk, "UTF-8")
                val url = "https://api.mymemory.translated.net/get?q=$encoded&langpair=en|$targetCode"
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .get()
                    .build()
                publicClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string().orEmpty()
                    val obj = JsonParser.parseString(body).asJsonObject
                    val t = obj.getAsJsonObject("responseData")?.get("translatedText")?.asString?.trim()
                    if (t.isNullOrBlank() || t.uppercase().contains("MYMEMORY WARNING")) null else t
                }
            }.getOrNull() ?: return null
            out.add(translated)
        }
        return out.joinToString(" ").trim().takeIf { it.isNotEmpty() }
    }

    private fun splitIntoChunks(text: String, maxLen: Int): List<String> {
        if (text.length <= maxLen) return listOf(text)
        val chunks = mutableListOf<String>()
        var remaining = text.trim()
        while (remaining.length > maxLen) {
            var splitAt = remaining.lastIndexOf(". ", maxLen)
            if (splitAt < maxLen / 2) splitAt = remaining.lastIndexOf(' ', maxLen)
            if (splitAt <= 0) splitAt = maxLen else if (remaining[splitAt] == '.') splitAt += 1
            chunks.add(remaining.substring(0, splitAt).trim())
            remaining = remaining.substring(splitAt).trim()
        }
        if (remaining.isNotEmpty()) chunks.add(remaining)
        return chunks
    }

    private suspend fun postToGoogleSheetsWebhook(payload: Map<String, Any?>): WebhookResult =
        withContext(Dispatchers.IO) {
            val url = BuildConfig.GOOGLE_SHEETS_WEBHOOK_URL.trim()
            if (url.isBlank() || !url.startsWith("https://", ignoreCase = true)) {
                return@withContext WebhookResult.Unavailable
            }
            runCatching {
                val enrichedPayload = if (BuildConfig.GOOGLE_SHEETS_WEBHOOK_SECRET.isNotBlank()) {
                    payload + ("secret" to BuildConfig.GOOGLE_SHEETS_WEBHOOK_SECRET.trim())
                } else {
                    payload
                }
                val json = gson.toJson(enrichedPayload)
                val body = json.toRequestBody("application/json; charset=utf-8".toMediaType())
                val request = Request.Builder()
                    .url(url)
                    .post(body)
                    .build()
                publicClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return@use WebhookResult.Unavailable
                    val respText = resp.body?.string().orEmpty().trim()
                    if (respText.isBlank()) return@use WebhookResult.Unavailable
                    val jsonObj = runCatching { JsonParser.parseString(respText).asJsonObject }.getOrNull()
                        ?: return@use WebhookResult.Unavailable
                    if (jsonObj.get("ok")?.asBoolean == true) {
                        WebhookResult.Success
                    } else {
                        val errMsg = jsonObj.get("error")?.asString?.takeIf { it.isNotBlank() }
                        if (errMsg != null) {
                            WebhookResult.Rejected(errMsg)
                        } else {
                            WebhookResult.Unavailable
                        }
                    }
                }
            }.getOrDefault(WebhookResult.Unavailable)
        }

    private fun isoNowUtc(): String {
        return SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
    }

    private suspend fun <T, R> safeCall(
        call: suspend (AnudipApiService) -> Response<T>,
        onSuccess: suspend (T) -> R
    ): RepoResult<R> {
        val service = apiService
            ?: return RepoResult.Error("$BACKEND_UNREACHABLE_PREFIX Public API server not configured.")
        return try {
            val response = call(service)
            if (response.isSuccessful) {
                val body = response.body()
                if (body != null) {
                    RepoResult.Success(onSuccess(body))
                } else {
                    RepoResult.Error("$BACKEND_UNREACHABLE_PREFIX Empty response received from server.")
                }
            } else {
                val isUnauth = response.code() == 401 || response.code() == 403
                if (isUnauth) {
                    sessionDataStore.clearSession()
                }
                val errText = response.errorBody()?.string()
                val parsedMsg = runCatching {
                    gson.fromJson(errText, ApiErrorResponse::class.java)
                }.getOrNull()?.let { it.message ?: it.error }

                if (response.code() >= 500 || parsedMsg == null) {
                    RepoResult.Error("$BACKEND_UNREACHABLE_PREFIX HTTP ${response.code()}")
                } else {
                    RepoResult.Error(
                        message = parsedMsg,
                        isUnauthorized = isUnauth
                    )
                }
            }
        } catch (_: IOException) {
            RepoResult.Error("$BACKEND_UNREACHABLE_PREFIX Unable to reach server.")
        } catch (e: Exception) {
            RepoResult.Error("$BACKEND_UNREACHABLE_PREFIX ${e.localizedMessage ?: "Parse error"}")
        }
    }

    fun defaultFaqFallback(): FaqsResponse {
        return FaqsResponse(
            faqs = FaqCatalog.defaultFaqs,
            languages = FaqCatalog.supportedLanguages,
            whatsappPhone = FaqCatalog.WHATSAPP_PHONE,
            whatsappDefaultMessage = FaqCatalog.WHATSAPP_DEFAULT_TEXT,
            chatTiming = FaqCatalog.CHAT_TIMING,
            reviewUrl = FaqCatalog.REVIEW_URL
        )
    }

    companion object {
        private const val SESSION_TTL_MS = 24L * 60L * 60L * 1000L
        private const val BACKEND_UNREACHABLE_PREFIX = "[BACKEND_UNAVAILABLE]"
        private const val MAX_ATTACHMENT_BASE64_CHARS = 2_800_000

        /**
         * Neutralizes spreadsheet formula injection (=, +, -, @, tab, CR)
         * and strips control characters before forwarding text to Google Sheets.
         */
        fun sanitizeForSpreadsheet(raw: String): String {
            val cleaned = raw.replace(Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]"), "").trim()
            if (cleaned.isEmpty()) return ""
            return when (cleaned.first()) {
                '=', '+', '-', '@', '\t', '\r' -> "'$cleaned"
                else -> cleaned
            }
        }

        private val LANGUAGE_CODES = mapOf(
            "English" to "en",
            "Hindi" to "hi",
            "Bengali" to "bn",
            "Tamil" to "ta",
            "Telugu" to "te",
            "Marathi" to "mr",
            "Kannada" to "kn",
            "Gujarati" to "gu",
            "Malayalam" to "ml",
            "Punjabi" to "pa",
            "Urdu" to "ur"
        )
    }
}
