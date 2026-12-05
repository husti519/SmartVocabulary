package com.smartvocabulary.app

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.annotations.SupabaseExperimental
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.MemoryCodeVerifierCache
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.auth.OtpType
import io.github.jan.supabase.auth.SignOutScope
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.functions.Functions
import io.github.jan.supabase.functions.functions
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Columns
import io.github.jan.supabase.postgrest.query.Count
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.postgrest.result.PostgrestResult
import io.github.jan.supabase.postgrest.postgrest
import io.ktor.client.engine.android.Android
import io.ktor.client.plugins.timeout
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
internal data class StudySet(val id: String, val title: String?, val description: String?)

@Serializable
internal data class WordSearchHit(
    val id: String,
    val word: String?,
    val definition: String?,
    @SerialName("study_set") val studySet: StudySet,
)

@Serializable
internal data class VocabularyCard(
    val id: String,
    val word: String?,
    val definition: String?,
    val starred: Boolean? = null,
) {
    val isStarred: Boolean get() = starred == true
}

@Serializable
private data class RowId(val id: String)

@Serializable
private data class AccountProfile(val id: String, val username: String)

@Serializable
private data class AutofillResult(@SerialName("formatted_definition") val definition: String)

internal class VocabularyRepository(private val client: SupabaseClient) {
    private var temporaryAuth = false
    val sessionStatus get() = client.auth.sessionStatus
    val accountId get() = client.auth.currentUserOrNull()?.id?.takeUnless { temporaryAuth }
    val hasSession get() = accountId != null

    suspend fun signIn(emailAddress: String, loginPassword: String) {
        if (temporaryAuth) signOut()
        client.auth.signInWith(Email) {
            email = emailAddress
            password = loginPassword
        }
    }

    suspend fun signOut() {
        try {
            client.auth.signOut(SignOutScope.LOCAL)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            client.auth.clearSession()
        } finally {
            if (client.auth.currentSessionOrNull() == null) temporaryAuth = false
        }
    }

    suspend fun requestSignup(emailAddress: String, loginPassword: String, username: String): Boolean {
        if (temporaryAuth) signOut()
        temporaryAuth = true
        client.auth.signUpWith(Email) {
            email = emailAddress
            password = loginPassword
            data = buildJsonObject { put("username", username) }
        }
        return client.auth.currentSessionOrNull() != null
    }

    suspend fun resendSignupCode(email: String) {
        client.auth.resendEmail(OtpType.Email.SIGNUP, email)
    }

    suspend fun requestPasswordReset(email: String) {
        client.auth.resetPasswordForEmail(email)
    }

    suspend fun verifyAccountCode(email: String, code: String, recovery: Boolean) {
        temporaryAuth = true
        val type = if (recovery) OtpType.Email.RECOVERY else OtpType.Email.SIGNUP
        client.auth.verifyEmailOtp(type = type, email = email, token = code)
        check(client.auth.currentSessionOrNull() != null)
    }

    suspend fun createSignupProfile(username: String) {
        check(temporaryAuth)
        val id = requireNotNull(client.auth.currentUserOrNull()?.id)
        client.from("profiles").upsert(AccountProfile(id, username))
    }

    suspend fun changeRecoveredPassword(newPassword: String) {
        check(temporaryAuth && client.auth.currentSessionOrNull() != null)
        client.auth.updateUser { password = newPassword }
    }

    suspend fun autofill(word: String, geminiKey: String): String {
        check(hasSession)
        val body = buildJsonObject {
            put("word", word)
            put("gemini_api_key", geminiKey)
        }
        val response = client.functions("vocabulary-autofill") {
            timeout {
                requestTimeoutMillis = 45_000
                socketTimeoutMillis = 42_000
            }
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        return Json.decodeFromString<AutofillResult>(response.bodyAsText()).definition
            .also { check(it.isNotBlank()) }
    }

    suspend fun studySets(): List<StudySet> {
        val userId = requireNotNull(client.auth.currentUserOrNull()).id
        return readPages<StudySet> { offset ->
            client.from("card_sets").select(Columns.list("id", "title", "description")) {
                filter { eq("user_id", userId) }
                order("created_at", Order.DESCENDING)
                order("id", Order.ASCENDING)
                count(Count.EXACT)
                range(offset, offset + PAGE_SIZE - 1)
            }
        }.distinctBy(StudySet::id)
    }

    suspend fun deleteStudySet(setId: String) {
        val userId = requireNotNull(accountId)
        val table = client.from("card_sets")
        val idColumn = Columns.list("id")
        val deleted = table.delete {
            filter {
                eq("id", setId)
                eq("user_id", userId)
            }
            select(idColumn)
        }.decodeList<RowId>()
        if (deleted.isNotEmpty()) {
            check(deleted.single().id == setId)
            return
        }

        // A different device or a previous attempt may already have removed the set.
        val remaining = table.select(idColumn) {
            filter {
                eq("id", setId)
                eq("user_id", userId)
            }
        }.decodeList<RowId>()
        check(remaining.isEmpty())
    }

    suspend fun cards(setId: String): List<VocabularyCard> {
        val userId = requireNotNull(client.auth.currentUserOrNull()).id
        return readPages<VocabularyCard> { offset ->
            client.from("cards").select(Columns.list("id", "word", "definition", "starred")) {
                filter {
                    eq("user_id", userId)
                    eq("cardset_id", setId)
                }
                order("position", Order.ASCENDING)
                order("id", Order.ASCENDING)
                count(Count.EXACT)
                range(offset, offset + PAGE_SIZE - 1)
            }
        }.distinctBy(VocabularyCard::id)
    }

    suspend fun setCardStarred(setId: String, cardId: String, starred: Boolean) {
        val userId = requireNotNull(client.auth.currentUserOrNull()).id
        val response = client.from("cards").update({ set("starred", starred) }) {
            filter {
                eq("id", cardId)
                eq("cardset_id", setId)
                eq("user_id", userId)
            }
            select(Columns.list("id"))
        }
        check(response.decodeList<RowId>().singleOrNull()?.id == cardId)
    }

    suspend fun searchWords(query: String): List<WordSearchHit> {
        val userId = requireNotNull(client.auth.currentUserOrNull()).id
        return readPages<WordSearchHit> { offset ->
            client.from("cards").select(
                Columns.raw("id,word,definition,study_set:card_sets!inner(id,title,description)"),
            ) {
                filter {
                    eq("user_id", userId)
                    ilike("word", "%$query%")
                }
                order("word", Order.ASCENDING)
                order("id", Order.ASCENDING)
                count(Count.EXACT)
                range(offset, offset + PAGE_SIZE - 1)
            }
        }.distinctBy(WordSearchHit::id)
    }

    suspend fun editSnapshot(setId: String): EditSnapshot? =
        client.postgrest.rpc("get_card_set_for_edit", buildJsonObject {
            put("p_set_id", setId)
        }).decodeAs<EditSnapshot?>()

    suspend fun saveSet(request: SetSaveRequest): StudySet =
        client.postgrest.rpc("save_card_set", buildJsonObject {
            put("p_set_id", request.setId?.let(::JsonPrimitive) ?: JsonNull)
            put("p_expected_version", request.version?.let(::JsonPrimitive) ?: JsonNull)
            put("p_title", request.title)
            put("p_description", request.description)
            put("p_deleted_ids", JsonArray(request.deletedIds.map(::JsonPrimitive)))
            put("p_cards", JsonArray(request.cards.map { card ->
                buildJsonObject {
                    put(if (card.existing) "id" else "new_id", card.id)
                    put("word", card.word?.let(::JsonPrimitive) ?: JsonNull)
                    put("definition", card.definition?.let(::JsonPrimitive) ?: JsonNull)
                }
            }))
        }).decodeAs<StudySet>()

    private suspend inline fun <reified T> readPages(
        query: (offset: Long) -> PostgrestResult,
    ): List<T> {
        val items = mutableListOf<T>()
        while (true) {
            val response = query(items.size.toLong())
            val page = response.decodeList<T>()
            items.addAll(page)
            val total = response.countOrNull()
            if (page.isEmpty() || (total?.let { items.size >= it } ?: (page.size < PAGE_SIZE))) {
                return items
            }
        }
    }

    companion object {
        private const val PAGE_SIZE = 250L

        @OptIn(SupabaseExperimental::class)
        val forApp: VocabularyRepository? by lazy {
            if (BuildConfig.SUPABASE_URL.isEmpty()) {
                return@lazy null
            }
            VocabularyRepository(
                createSupabaseClient(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_PUBLISHABLE_KEY) {
                    httpEngine = Android.create()
                    install(Auth) {
                        sessionManager = MemorySessionManager()
                        codeVerifierCache = MemoryCodeVerifierCache()
                        autoLoadFromStorage = false
                    }
                    install(Postgrest) {
                        requireValidSession = true
                    }
                    install(Functions) {
                        requireValidSession = true
                    }
                },
            )
        }
    }
}
