package com.smartvocabulary.app

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.annotations.SupabaseExperimental
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.MemoryCodeVerifierCache
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.functions.Functions
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.exception.PostgrestRestException
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodedPath
import io.ktor.http.headersOf
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VocabularyRepositoryTest {
    @Test
    fun `auth email requests surface recipient restrictions and server limits`() = runBlocking {
        val engine = MockEngine { request ->
            val (status, code) = when (request.url.encodedPath) {
                "/auth/v1/signup" -> HttpStatusCode.BadRequest to "email_address_not_authorized"
                "/auth/v1/resend" -> HttpStatusCode.TooManyRequests to "over_email_send_rate_limit"
                "/auth/v1/recover" -> HttpStatusCode.InternalServerError to "unexpected_failure"
                else -> error("Unexpected request path ${request.url.encodedPath}")
            }
            respond(
                """{"error_code":"$code","msg":"Email request failed"}""",
                status = status,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = testClient(engine)
        try {
            withTimeout(5_000) {
                val repository = VocabularyRepository(client)
                val email = "tester@example.com"
                val signup = runCatching { repository.requestSignup(email, "example-password", "tester") }
                val resend = runCatching { repository.resendSignupCode(email) }
                val recovery = runCatching { repository.requestPasswordReset(email) }

                assertEquals(R.string.auth_email_recipient_restricted, authEmailRequestError(requireNotNull(signup.exceptionOrNull())))
                assertEquals(R.string.auth_email_rate_limit, authEmailRequestError(requireNotNull(resend.exceptionOrNull())))
                assertEquals(R.string.auth_email_server_error, authEmailRequestError(requireNotNull(recovery.exceptionOrNull())))
                assertFalse(repository.hasSession)
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `a fresh login reads ordered cards and updates only the selected card star`() = runBlocking {
        val requests = mutableListOf<String>()
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            val query = request.url.parameters
            requests += path
            assertEquals("sb_publishable_test", request.headers["apikey"])
            if (path != "/auth/v1/token") {
                assertEquals("Bearer test-access-token", request.headers[HttpHeaders.Authorization])
            }

            val json = HttpHeaders.ContentType to listOf("application/json")
            when (path) {
                "/auth/v1/token" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals("password", query["grant_type"])
                    respond(
                        AUTH_RESPONSE,
                        headers = headersOf(json),
                    )
                }
                "/rest/v1/card_sets" -> {
                    assertEquals("eq.owner-1", query["user_id"])
                    assertEquals("created_at.desc.nullslast,id.asc.nullslast", query["order"])
                    respond(
                        """[{"id":"set-1","title":"My set","description":null}]""",
                        headers = headersOf(json, HttpHeaders.ContentRange to listOf("0-0/1")),
                    )
                }
                "/rest/v1/cards" -> {
                    assertEquals("eq.owner-1", query["user_id"])
                    assertEquals("eq.set-1", query["cardset_id"])
                    if (request.method == HttpMethod.Patch) {
                        assertEquals("eq.card-0", query["id"])
                        assertEquals("id", query["select"])
                        assertEquals("return=representation", request.headers["Prefer"])
                        val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                        assertEquals("""{"starred":true}""", body)
                        respond("""[{"id":"card-0"}]""", headers = headersOf(json))
                    } else {
                        assertEquals("id,word,definition,starred", query["select"])
                        assertEquals("position.asc.nullslast,id.asc.nullslast", query["order"])
                        val offset = query["offset"]?.toInt() ?: 0
                        val starred = if (offset == 0) "null" else "true"
                        respond(
                            """[{"id":"card-$offset","word":"word-$offset","definition":"뜻","starred":$starred}]""",
                            headers = headersOf(json, HttpHeaders.ContentRange to listOf("$offset-$offset/2")),
                        )
                    }
                }
                "/auth/v1/logout" -> {
                    assertEquals("local", query["scope"])
                    respond("", status = HttpStatusCode.NoContent)
                }
                else -> error("Unexpected request path $path")
            }
        }
        val client = testClient(engine)

        try {
            withTimeout(5_000) {
                val repository = VocabularyRepository(client)
                repository.signIn("tester@example.com", "example-password")
                val set = repository.studySets().single()
                assertEquals("My set", set.title)
                val cards = repository.cards(set.id)
                assertEquals(listOf("card-0" to false, "card-1" to true), cards.map { it.id to it.isStarred })
                repository.setCardStarred(set.id, cards.first().id, true)
                repository.signOut()
                assertFalse(repository.hasSession)
                assertEquals(
                    listOf(
                        "/auth/v1/token", "/rest/v1/card_sets", "/rest/v1/cards",
                        "/rest/v1/cards", "/rest/v1/cards", "/auth/v1/logout",
                    ),
                    requests,
                )
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `deleting a set is owner scoped and retries recognize a set already gone`() = runBlocking {
        var deleted = false
        val engine = MockEngine { request ->
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            when (request.url.encodedPath) {
                "/auth/v1/token" -> respond(AUTH_RESPONSE, headers = json)
                "/rest/v1/card_sets" -> {
                    val query = request.url.parameters
                    val target = query["id"]
                    assertTrue(target == "eq.set-1" || target == "eq.blocked")
                    assertEquals("eq.owner-1", query["user_id"])
                    assertEquals("id", query["select"])
                    assertEquals("Bearer test-access-token", request.headers[HttpHeaders.Authorization])
                    val result = when (request.method) {
                        HttpMethod.Delete -> {
                            assertEquals("return=representation", request.headers["Prefer"])
                            if (target == "eq.set-1" && !deleted) {
                                deleted = true
                                """[{"id":"set-1"}]"""
                            } else {
                                "[]"
                            }
                        }
                        HttpMethod.Get -> if (target == "eq.blocked") """[{"id":"blocked"}]""" else "[]"
                        else -> error("Unexpected HTTP method ${request.method}")
                    }
                    respond(result, headers = json)
                }
                else -> error("Unexpected request path ${request.url.encodedPath}")
            }
        }
        val client = testClient(engine)
        try {
            withTimeout(5_000) {
                val repository = VocabularyRepository(client)
                repository.signIn("tester@example.com", "example-password")
                repository.deleteStudySet("set-1")
                assertTrue(deleted)
                repository.deleteStudySet("set-1")
                val rejected = runCatching { repository.deleteStudySet("blocked") }
                assertTrue(rejected.exceptionOrNull() is IllegalStateException)
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `search and editor RPCs use the existing server contract`() = runBlocking {
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            val query = request.url.parameters
            val json = HttpHeaders.ContentType to listOf("application/json")
            if (path != "/auth/v1/token") {
                assertEquals("Bearer test-access-token", request.headers[HttpHeaders.Authorization])
            }
            when (path) {
                "/auth/v1/token" -> respond(AUTH_RESPONSE, headers = headersOf(json))
                "/rest/v1/cards" -> {
                    assertEquals("eq.owner-1", query["user_id"])
                    assertEquals("ilike.%App%", query["word"])
                    assertTrue(query["select"].orEmpty().contains("study_set:card_sets!inner("))
                    respond(
                        """[{"id":"card-1","word":"apple","definition":"사과",
                            "study_set":{"id":"set-1","title":"Words","description":null}}]""",
                        headers = headersOf(json, HttpHeaders.ContentRange to listOf("0-0/1")),
                    )
                }
                "/rest/v1/rpc/get_card_set_for_edit" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    assertEquals("""{"p_set_id":"set-1"}""", body)
                    respond(
                        """{"set":{"id":"set-1","title":"Words","description":null,"edit_version":9,"user_id":"owner-1"},
                            "cards":[{"id":"card-1","word":"apple","definition":"사과","starred":true,"position":0}]}""",
                        headers = headersOf(json),
                    )
                }
                "/rest/v1/rpc/save_card_set" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    val payload = Json.parseToJsonElement(body).jsonObject
                    val cards = payload.getValue("p_cards").jsonArray
                    if (payload["p_set_id"] == JsonNull) {
                        assertEquals(JsonNull, payload["p_expected_version"])
                        assertEquals("new-1", cards.single().jsonObject.getValue("new_id").jsonPrimitive.content)
                        respond(
                            """{"id":"set-2","title":"New set","description":"","edit_version":1}""",
                            headers = headersOf(json),
                        )
                    } else {
                        assertEquals("set-1", payload.getValue("p_set_id").jsonPrimitive.content)
                        assertEquals("9", payload.getValue("p_expected_version").jsonPrimitive.content)
                        assertEquals("card-1", payload.getValue("p_deleted_ids").jsonArray.single().jsonPrimitive.content)
                        respond(
                            """{"code":"PT409","message":"Study set changed","hint":null,"details":null}""",
                            status = HttpStatusCode.Conflict,
                            headers = headersOf(json),
                        )
                    }
                }
                else -> error("Unexpected request path $path")
            }
        }
        val client = testClient(engine)
        try {
            withTimeout(5_000) {
                val repository = VocabularyRepository(client)
                repository.signIn("tester@example.com", "example-password")
                val result = repository.searchWords("App").single()
                assertEquals("set-1", result.studySet.id)
                val original = checkNotNull(repository.editSnapshot(result.studySet.id))
                assertEquals(9L, original.metadata.version)
                assertTrue(original.cards.single().isStarred)
                val newDraft = SetDraft("New set", cards = listOf(DraftCard("new-1", word = "pear", definition = "배")))
                assertEquals("set-2", repository.saveSet(newDraft.prepareSave(null)).id)
                val update = newDraft.copy(title = "Words").prepareSave(original)
                val failure = runCatching { repository.saveSet(update) }.exceptionOrNull() as PostgrestRestException
                assertEquals("PT409", failure.code)
            }
        } finally {
            client.close()
        }
    }

    @OptIn(SupabaseExperimental::class, SupabaseInternal::class)
    private fun testClient(engine: MockEngine): SupabaseClient =
        createSupabaseClient("https://test.supabase.co", "sb_publishable_test") {
            httpEngine = engine
            install(Auth) {
                sessionManager = MemorySessionManager()
                codeVerifierCache = MemoryCodeVerifierCache()
                autoLoadFromStorage = false
                alwaysAutoRefresh = false
                autoSetupPlatform = false
            }
            install(Postgrest) { requireValidSession = true }
            install(Functions) { requireValidSession = true }
        }

    @Test
    fun `account OTP flows stay separate from normal sign in and autofill`() = runBlocking {
        val account = "tester@example.com"
        val key = "AIza_example_gemini_key_only_for_tests"
        val user = """{"id":"owner-1","aud":"authenticated"}"""
        val verifiedTypes = mutableListOf<String>()
        val engine = MockEngine { request ->
            fun payload() = Json.parseToJsonElement(
                (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString(),
            )
            fun body() = payload().jsonObject

            val json = headersOf(HttpHeaders.ContentType, "application/json")
            when (val path = request.url.encodedPath) {
                "/auth/v1/signup" -> {
                    val metadata = body().getValue("data").jsonObject
                    assertEquals("Tester", metadata.getValue("username").jsonPrimitive.content)
                    respond(user, headers = json)
                }
                "/auth/v1/resend" -> {
                    assertEquals("signup", body().getValue("type").jsonPrimitive.content)
                    respond("{}", headers = json)
                }
                "/auth/v1/recover" -> {
                    assertEquals(account, body().getValue("email").jsonPrimitive.content)
                    respond("{}", headers = json)
                }
                "/auth/v1/verify" -> {
                    val params = body()
                    verifiedTypes += params.getValue("type").jsonPrimitive.content
                    assertEquals("12345678", params.getValue("token").jsonPrimitive.content)
                    respond(AUTH_RESPONSE, headers = json)
                }
                "/rest/v1/profiles" -> {
                    val profile = payload().jsonArray.single().jsonObject
                    assertEquals("owner-1", profile.getValue("id").jsonPrimitive.content)
                    assertEquals("Tester", profile.getValue("username").jsonPrimitive.content)
                    respond("", status = HttpStatusCode.Created)
                }
                "/auth/v1/user" -> {
                    assertEquals(HttpMethod.Put, request.method)
                    assertEquals("new-test-password", body().getValue("password").jsonPrimitive.content)
                    respond(user, headers = json)
                }
                "/auth/v1/logout" -> {
                    assertEquals("local", request.url.parameters["scope"])
                    respond("", status = HttpStatusCode.NoContent)
                }
                "/auth/v1/token" -> respond(AUTH_RESPONSE, headers = json)
                "/functions/v1/vocabulary-autofill" -> {
                    assertEquals("Bearer test-access-token", request.headers[HttpHeaders.Authorization])
                    assertEquals("sb_publishable_test", request.headers["apikey"])
                    assertEquals("apple", body().getValue("word").jsonPrimitive.content)
                    assertEquals(key, body().getValue("gemini_api_key").jsonPrimitive.content)
                    respond("""{"formatted_definition":"사과"}""", headers = json)
                }
                else -> error("Unexpected request path $path")
            }
        }
        val client = testClient(engine)
        try {
            withTimeout(5_000) {
                val repository = VocabularyRepository(client)
                assertFalse(repository.requestSignup(account, "test-password", "Tester"))
                repository.resendSignupCode(account)
                repository.verifyAccountCode(account, "12345678", recovery = false)
                assertNull(repository.accountId)
                repository.createSignupProfile("Tester")
                repository.signOut()
                repository.requestPasswordReset(account)
                repository.verifyAccountCode(account, "12345678", recovery = true)
                assertFalse(repository.hasSession)
                assertTrue(runCatching { repository.autofill("apple", key) }.exceptionOrNull() is IllegalStateException)
                repository.changeRecoveredPassword("new-test-password")
                repository.signOut()
                repository.signIn(account, "new-test-password")
                assertEquals("owner-1", repository.accountId)
                assertEquals("사과", repository.autofill("apple", key))
                assertEquals(listOf("signup", "recovery"), verifiedTypes)
            }
        } finally {
            client.close()
        }
    }

    private companion object {
        const val AUTH_RESPONSE = """{
            "access_token":"test-access-token", "refresh_token":"test-refresh-token",
            "expires_in":3600, "token_type":"bearer",
            "user":{"id":"owner-1", "aud":"authenticated"}
        }"""
    }
}
