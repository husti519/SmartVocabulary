package com.smartvocabulary.app

import android.app.Application
import android.content.Context
import androidx.annotation.StringRes
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.jan.supabase.auth.exception.AuthRestException
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.exceptions.RestException
import io.github.jan.supabase.postgrest.exception.PostgrestRestException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class LibraryState(
    val configured: Boolean,
    val signedIn: Boolean = false,
    val busy: Boolean = false,
    val sets: List<StudySet> = emptyList(),
    val setSort: StudySetSort = StudySetSort.Latest,
    val selectedSet: StudySet? = null,
    val deletingSet: Boolean = false,
    val cards: List<VocabularyCard> = emptyList(),
    val study: StudySession? = null,
    val savingStar: Boolean = false,
    val search: WordSearchState? = null,
    val focusCardId: String? = null,
    val editor: SetEditorState? = null,
    val accountForm: AccountForm? = null,
    val loginEmail: String = "",
    val rememberEmail: Boolean = false,
    @param:StringRes val accountNotice: Int? = null,
    val geminiSettings: GeminiSettings? = null,
    val autofillCardId: String? = null,
    @param:StringRes val autofillError: Int? = null,
    @param:StringRes val error: Int? = null,
)

internal enum class AccountStep { Signup, SignupCode, Recovery, RecoveryCode, NewPassword }

internal data class AccountForm(
    val step: AccountStep,
    val email: String,
    val username: String = "",
)

@StringRes
internal fun authEmailRequestError(error: Throwable): Int? {
    val response = error as? RestException ?: return null
    when ((response as? AuthRestException)?.error) {
        "email_address_not_authorized" -> return R.string.auth_email_recipient_restricted
        "over_email_send_rate_limit" -> return R.string.auth_email_rate_limit
        "email_address_invalid" -> return R.string.auth_email_invalid
        "weak_password" -> return R.string.auth_weak_password
        "signup_disabled", "email_provider_disabled" -> return R.string.auth_email_signup_disabled
    }
    return when (response.statusCode) {
        429 -> R.string.auth_email_request_rate_limit
        in 500..599 -> R.string.auth_email_server_error
        else -> null
    }
}

internal data class GeminiSettings(
    val busy: Boolean = false,
    val hasKey: Boolean = false,
    @param:StringRes val error: Int? = null,
)

internal data class WordSearchState(
    val query: String = "",
    val submitted: Boolean = false,
    val hits: List<WordSearchHit> = emptyList(),
)

internal class LibraryViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = VocabularyRepository.forApp
    private val geminiKeys = GeminiKeyStore(application)
    private val loginPreferences = application.getSharedPreferences("login", Context.MODE_PRIVATE)
    private val libraryPreferences = application.getSharedPreferences("library", Context.MODE_PRIVATE)
    private val mutableState = MutableStateFlow(
        initialState(signedIn = repository?.hasSession == true),
    )
    val state = mutableState.asStateFlow()
    private var request: Job? = null
    private var starWrite: Job? = null
    private var keyOperation: Job? = null
    private var autofillRequest: Job? = null

    init {
        if (mutableState.value.signedIn) refresh()
        if (repository != null) {
            viewModelScope.launch {
                repository.sessionStatus.collect { status ->
                    if (status is SessionStatus.NotAuthenticated && mutableState.value.signedIn) {
                        request?.cancel()
                        starWrite?.cancel()
                        keyOperation?.cancel()
                        autofillRequest?.cancel()
                        mutableState.value = initialState(
                            error = if (status.isSignOut) null else R.string.session_ended,
                        )
                    }
                }
            }
        }
    }

    private fun initialState(signedIn: Boolean = false, @StringRes error: Int? = null): LibraryState {
        val rememberedEmail = loginPreferences.getString(REMEMBERED_EMAIL, null).orEmpty()
        val savedSort = libraryPreferences.getString(SET_SORT, null)
        return LibraryState(
            configured = repository != null,
            signedIn = signedIn,
            setSort = StudySetSort.entries.firstOrNull { it.name == savedSort } ?: StudySetSort.Latest,
            loginEmail = rememberedEmail,
            rememberEmail = rememberedEmail.isNotBlank(),
            error = error,
        )
    }

    fun setRememberEmail(remember: Boolean) {
        mutableState.update { it.copy(rememberEmail = remember) }
    }

    fun signIn(email: String, password: String) {
        val repo = repository ?: return
        if (mutableState.value.busy || email.isBlank() || password.isEmpty()) return
        val loginEmail = email.trim()
        val emailToRemember = loginEmail.takeIf { mutableState.value.rememberEmail }
        startRequest(R.string.login_unavailable) {
            try {
                repo.signIn(loginEmail, password)
            } catch (error: RestException) {
                if (error.statusCode !in setOf(400, 401, 403, 422)) throw error
                mutableState.update { it.copy(error = R.string.login_rejected) }
                return@startRequest
            }
            loginPreferences.edit { putString(REMEMBERED_EMAIL, emailToRemember) }
            mutableState.update { it.copy(signedIn = true, accountNotice = null, loginEmail = "") }
            refresh()
        }
    }

    fun openAccountForm(step: AccountStep, email: String) {
        if (mutableState.value.busy || mutableState.value.signedIn) return
        mutableState.update { it.copy(accountForm = AccountForm(step, email.trim()), accountNotice = null, error = null) }
    }

    fun closeAccountForm() {
        val current = mutableState.value
        val form = current.accountForm ?: return
        if (current.busy) return
        if (form.step == AccountStep.NewPassword) {
            val repo = repository ?: return
            startRequest(R.string.logout_unavailable) {
                repo.signOut()
                mutableState.update { it.copy(accountForm = null, loginEmail = form.email) }
            }
        } else {
            mutableState.update { it.copy(accountForm = null, loginEmail = form.email, accountNotice = null, error = null) }
        }
    }

    fun signUp(email: String, password: String, username: String) {
        val repo = repository ?: return
        val account = email.trim()
        val name = username.trim()
        if (mutableState.value.busy || account.isBlank() || password.length < 6 || name.isBlank()) return
        startEmailRequest(R.string.signup_failed) {
            if (repo.requestSignup(account, password, name)) {
                finishSignup(repo, account, name)
            } else {
                mutableState.update {
                    it.copy(accountForm = AccountForm(AccountStep.SignupCode, account, name), accountNotice = R.string.signup_code_entry_hint)
                }
            }
        }
    }

    fun sendRecoveryCode(email: String) {
        val repo = repository ?: return
        val account = email.trim()
        if (mutableState.value.busy || account.isBlank()) return
        startEmailRequest(R.string.code_send_failed) {
            repo.requestPasswordReset(account)
            mutableState.update {
                it.copy(accountForm = AccountForm(AccountStep.RecoveryCode, account), accountNotice = R.string.code_entry_hint)
            }
        }
    }

    fun resendAccountCode() {
        val repo = repository ?: return
        val form = mutableState.value.accountForm ?: return
        if (mutableState.value.busy) return
        when (form.step) {
            AccountStep.SignupCode -> startEmailRequest(R.string.code_send_failed) {
                repo.resendSignupCode(form.email)
                mutableState.update { it.copy(accountNotice = R.string.signup_code_entry_hint) }
            }
            AccountStep.RecoveryCode -> sendRecoveryCode(form.email)
            else -> Unit
        }
    }

    fun verifyAccountCode(value: String) {
        val repo = repository ?: return
        val form = mutableState.value.accountForm ?: return
        val recovery = form.step == AccountStep.RecoveryCode
        if (mutableState.value.busy || (!recovery && form.step != AccountStep.SignupCode) ||
            value.length !in 6..10 || value.any { it !in '0'..'9' }) return
        startRequest(R.string.code_verify_failed) {
            repo.verifyAccountCode(form.email, value, recovery)
            if (recovery) {
                mutableState.update { it.copy(accountForm = form.copy(step = AccountStep.NewPassword), accountNotice = null) }
            } else {
                finishSignup(repo, form.email, form.username)
            }
        }
    }

    fun changeRecoveredPassword(password: String) {
        val repo = repository ?: return
        val current = mutableState.value
        val form = current.accountForm ?: return
        if (current.busy || form.step != AccountStep.NewPassword || password.length < 6) return
        startRequest(R.string.password_change_failed) {
            repo.changeRecoveredPassword(password)
            repo.signOut()
            mutableState.update {
                it.copy(accountForm = null, loginEmail = form.email, accountNotice = R.string.password_changed)
            }
        }
    }

    private suspend fun finishSignup(repo: VocabularyRepository, email: String, username: String) {
        val message = try {
            repo.createSignupProfile(username)
            R.string.signup_complete
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            R.string.signup_profile_failed
        }
        repo.signOut()
        mutableState.update { it.copy(accountForm = null, loginEmail = email, accountNotice = message) }
    }

    fun openGeminiSettings() {
        val account = repository?.accountId ?: return
        if (mutableState.value.geminiSettings != null) return
        mutableState.update { it.copy(geminiSettings = GeminiSettings()) }
        changeGeminiKey { geminiKeys.hasKey(account) }
    }

    fun closeGeminiSettings() {
        if (mutableState.value.geminiSettings?.busy == true) return
        mutableState.update { it.copy(geminiSettings = null) }
    }

    fun saveGeminiKey(value: String) {
        val account = repository?.accountId ?: return
        val apiKey = value.trim()
        if (!GeminiKeyFormat.matches(apiKey)) {
            mutableState.update { it.copy(geminiSettings = it.geminiSettings?.copy(error = R.string.gemini_key_format)) }
            return
        }
        changeGeminiKey {
            geminiKeys.write(account, apiKey)
            true
        }
    }

    fun removeGeminiKey() {
        val account = repository?.accountId ?: return
        changeGeminiKey {
            geminiKeys.remove(account)
            false
        }
    }

    private fun changeGeminiKey(change: () -> Boolean) {
        val dialog = mutableState.value.geminiSettings ?: return
        if (dialog.busy || mutableState.value.autofillCardId != null) return
        mutableState.update { it.copy(geminiSettings = dialog.copy(busy = true, error = null)) }
        keyOperation = viewModelScope.launch {
            try {
                val hasKey = withContext(Dispatchers.IO) { change() }
                mutableState.update { it.copy(geminiSettings = GeminiSettings(hasKey = hasKey), autofillError = null) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                mutableState.update { it.copy(geminiSettings = dialog.copy(error = R.string.gemini_key_storage_error)) }
            }
        }
    }

    fun autofillCard(cardId: String) {
        val repo = repository ?: return
        val account = repo.accountId ?: return
        val current = mutableState.value
        if (current.busy || current.autofillCardId != null || current.geminiSettings != null) return
        val editor = current.editor ?: return
        if (!editor.ready || editor.review != null || editor.needsReview) return
        val card = editor.draft.cards.firstOrNull { it.id == cardId } ?: return
        if (card.word.isBlank()) return
        mutableState.update { it.copy(autofillCardId = cardId, autofillError = null) }
        autofillRequest = viewModelScope.launch {
            try {
                val apiKey = try {
                    withContext(Dispatchers.IO) { geminiKeys.read(account) }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    mutableState.update { it.copy(autofillError = R.string.gemini_key_storage_error) }
                    return@launch
                }
                if (apiKey == null) {
                    mutableState.update { it.copy(autofillCardId = null, autofillError = R.string.gemini_key_needed) }
                    openGeminiSettings()
                    return@launch
                }
                val definition = repo.autofill(card.word.trim(), apiKey)
                mutableState.update { state ->
                    val active = state.editor ?: return@update state
                    if (state.autofillCardId != cardId || repo.accountId != account) return@update state
                    val cards = active.draft.cards.map { if (it == card) it.copy(definition = definition) else it }
                    state.copy(editor = active.copy(draft = active.draft.copy(cards = cards)))
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: RestException) {
                val message = when (error.statusCode) {
                    400 -> R.string.autofill_word_invalid
                    401 -> R.string.session_ended
                    404 -> R.string.autofill_not_deployed
                    422 -> R.string.gemini_key_rejected
                    429 -> R.string.autofill_rate_limited
                    else -> R.string.autofill_failed
                }
                if (isActive) mutableState.update { it.copy(autofillError = message) }
            } catch (_: Exception) {
                if (isActive) mutableState.update { it.copy(autofillError = R.string.autofill_failed) }
            } finally {
                if (isActive) mutableState.update { it.copy(autofillCardId = null) }
            }
        }
    }

    private fun cancelAutofill() {
        autofillRequest?.cancel()
        mutableState.update { it.copy(autofillCardId = null, autofillError = null) }
    }

    fun openSet(studySet: StudySet, focusCardId: String? = null) {
        mutableState.update {
            it.copy(selectedSet = studySet, cards = emptyList(), study = null, focusCardId = focusCardId)
        }
        refresh()
    }

    fun closeSet() {
        if (mutableState.value.deletingSet) return
        request?.cancel()
        mutableState.update {
            it.copy(selectedSet = null, cards = emptyList(), study = null, focusCardId = null, busy = false, error = null)
        }
        if (mutableState.value.search?.submitted == true) submitWordSearch()
    }

    fun setStudySetSort(sort: StudySetSort) {
        libraryPreferences.edit { putString(SET_SORT, sort.name) }
        mutableState.update { it.copy(setSort = sort) }
    }

    fun deleteSelectedSet() {
        val repo = repository ?: return
        val current = mutableState.value
        val setId = current.selectedSet?.id ?: return
        if (current.busy || current.savingStar || current.editor != null || current.study != null) return

        mutableState.update { it.copy(deletingSet = true) }
        startRequest(R.string.delete_set_failed) {
            try {
                repo.deleteStudySet(setId)
                mutableState.update { state ->
                    state.copy(
                        sets = state.sets.filterNot { it.id == setId },
                        selectedSet = null,
                        cards = emptyList(),
                        focusCardId = null,
                        search = state.search?.let { search ->
                            search.copy(hits = search.hits.filterNot { it.studySet.id == setId })
                        },
                    )
                }
            } finally {
                mutableState.update { it.copy(deletingSet = false) }
            }
        }
    }

    fun openWordSearch() {
        request?.cancel()
        mutableState.update { it.copy(search = WordSearchState(), busy = false, error = null) }
    }

    fun closeWordSearch() {
        request?.cancel()
        mutableState.update { it.copy(search = null, busy = false, error = null) }
        refresh()
    }

    fun updateWordQuery(query: String) {
        if (mutableState.value.search?.query == query) return
        request?.cancel()
        mutableState.update { it.copy(search = WordSearchState(query = query), busy = false, error = null) }
    }

    fun submitWordSearch() {
        val repo = repository ?: return
        val query = mutableState.value.search?.query?.trim().orEmpty()
        if (query.isEmpty()) return
        mutableState.update { it.copy(search = it.search?.copy(submitted = true)) }
        startRequest(R.string.search_failed) {
            val hits = repo.searchWords(query)
            mutableState.update { it.copy(search = it.search?.copy(hits = hits)) }
        }
    }

    fun createSet() {
        mutableState.update {
            it.copy(editor = SetEditorState(draft = SetDraft(cards = listOf(DraftCard()))), error = null)
        }
    }

    fun editSelectedSet() {
        val current = mutableState.value
        val id = current.selectedSet?.id ?: return
        if (current.busy) return
        mutableState.update { it.copy(editor = SetEditorState(setId = id), error = null) }
        loadEditor()
    }

    fun loadEditor() {
        val repo = repository ?: return
        val id = mutableState.value.editor?.setId ?: return
        startRequest(R.string.edit_load_failed) {
            val snapshot = repo.editSnapshot(id)
            if (snapshot == null) {
                mutableState.update { it.copy(error = R.string.edit_set_missing) }
            } else {
                mutableState.update { it.copy(editor = SetEditorState(id, snapshot, snapshot.toDraft())) }
            }
        }
    }

    fun closeEditor() {
        if (mutableState.value.busy) return
        cancelAutofill()
        mutableState.update { it.copy(editor = null, error = null) }
    }

    fun editFields(title: String? = null, description: String? = null) = changeDraft {
        it.copy(title = title ?: it.title, description = description ?: it.description)
    }

    fun addDraftCard() = changeDraft { it.copy(cards = it.cards + DraftCard()) }

    fun editDraftCard(id: String, word: String? = null, definition: String? = null) {
        if (mutableState.value.autofillCardId == id) cancelAutofill()
        changeDraft { draft ->
            draft.copy(cards = draft.cards.map { card ->
                if (card.id == id) card.copy(word = word ?: card.word, definition = definition ?: card.definition)
                else card
            })
        }
    }

    fun removeDraftCard(id: String) {
        if (mutableState.value.autofillCardId == id) cancelAutofill()
        changeDraft { it.copy(cards = it.cards.filterNot { card -> card.id == id }) }
    }

    private fun changeDraft(change: (SetDraft) -> SetDraft) {
        mutableState.update { state ->
            val editor = state.editor ?: return@update state
            if (state.busy || !editor.ready || editor.review != null) return@update state
            state.copy(editor = editor.copy(draft = change(editor.draft)), error = null)
        }
    }

    fun saveEditor() {
        val repo = repository ?: return
        val current = mutableState.value
        val editor = current.editor ?: return
        if (current.busy || current.autofillCardId != null || !editor.ready || editor.needsReview) return
        val payload = try {
            editor.draft.prepareSave(editor.original)
        } catch (error: DraftValidationException) {
            val message = when (error.problem) {
                DraftProblem.MissingTitle -> R.string.edit_title_required
                DraftProblem.IncompleteCard -> R.string.edit_card_incomplete
                DraftProblem.NoCards -> R.string.edit_card_required
            }
            mutableState.update { it.copy(error = message) }
            return
        }
        startRequest(R.string.edit_save_failed) {
            starWrite?.join()
            val saved = try {
                repo.saveSet(payload)
            } catch (error: PostgrestRestException) {
                when (error.code) {
                    "PT409" -> mutableState.update {
                        it.copy(editor = editor.copy(needsReview = true, reviewed = false))
                    }
                    "PT404" -> mutableState.update { it.copy(error = R.string.edit_set_missing) }
                    "23505" -> mutableState.update { it.copy(error = R.string.edit_duplicate) }
                    else -> throw error
                }
                return@startRequest
            }
            mutableState.update { state ->
                val sets = if (state.sets.any { it.id == saved.id }) {
                    state.sets.map { if (it.id == saved.id) saved else it }
                } else {
                    listOf(saved) + state.sets
                }
                state.copy(
                    sets = sets, selectedSet = saved, cards = emptyList(), focusCardId = null, editor = null,
                )
            }
            refresh()
        }
    }

    fun reviewLatest() {
        val repo = repository ?: return
        val editor = mutableState.value.editor ?: return
        val id = editor.setId ?: return
        if (mutableState.value.busy || !editor.needsReview || editor.original == null) return
        startRequest(R.string.edit_review_failed) {
            val latest = repo.editSnapshot(id)
            if (latest == null) {
                mutableState.update { it.copy(error = R.string.edit_set_missing) }
            } else {
                applyReview(editor, latest, emptyMap())
            }
        }
    }

    fun chooseConflict(choice: ConflictChoice) {
        val editor = mutableState.value.editor ?: return
        val review = editor.review ?: return
        applyReview(editor, review.latest, review.choices + (review.conflict.key to choice))
    }

    fun cancelReview() {
        mutableState.update { it.copy(editor = it.editor?.copy(review = null)) }
    }

    private fun applyReview(
        editor: SetEditorState,
        latest: EditSnapshot,
        choices: Map<String, ConflictChoice>,
    ) {
        val original = editor.original ?: return
        val merged = mergeDraft(original, editor.draft, latest, choices)
        val conflict = merged.conflict
        val updated = if (conflict == null) {
            editor.copy(original = latest, draft = merged.draft, needsReview = false, review = null, reviewed = true)
        } else {
            editor.copy(review = EditReview(latest, choices, conflict))
        }
        mutableState.update { it.copy(editor = updated, error = null) }
    }

    fun startStudy() {
        mutableState.update {
            if (it.selectedSet == null || it.busy || it.cards.isEmpty()) it
            else it.copy(study = StudySession().withCards(it.cards), error = null)
        }
    }

    fun endStudy() {
        mutableState.update { it.copy(study = null, error = null) }
    }

    fun flipCard() = changeStudy { study, _ -> study.flip() }

    fun moveCard(step: Int) = changeStudy { study, _ -> study.moveBy(step) }

    fun toggleShuffle() = changeStudy { study, cards -> study.toggleShuffle(cards) }

    fun toggleStarFilter() = changeStudy { study, cards -> study.toggleStarFilter(cards) }

    private fun changeStudy(change: (StudySession, List<VocabularyCard>) -> StudySession) {
        mutableState.update { state ->
            val study = state.study ?: return@update state
            state.copy(study = change(study, state.cards))
        }
    }

    fun toggleCurrentStar() {
        val repo = repository ?: return
        val current = mutableState.value
        if (current.savingStar) return
        val setId = current.selectedSet?.id ?: return
        val card = current.cards.firstOrNull { it.id == current.study?.currentId } ?: return
        val target = !card.isStarred

        mutableState.update { it.copy(savingStar = true, error = null) }
        starWrite = viewModelScope.launch {
            try {
                repo.setCardStarred(setId, card.id, target)
                mutableState.update { state ->
                    if (state.selectedSet?.id != setId) return@update state
                    val updatedCards = state.cards.map {
                        if (it.id == card.id) it.copy(starred = target) else it
                    }
                    state.copy(cards = updatedCards, study = state.study?.withCards(updatedCards))
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (isActive) {
                    mutableState.update {
                        if (it.selectedSet?.id == setId) it.copy(error = R.string.star_save_failed) else it
                    }
                }
            } finally {
                if (isActive) mutableState.update { it.copy(savingStar = false) }
            }
        }
    }

    fun refresh() {
        val repo = repository ?: return
        val current = mutableState.value
        if (current.deletingSet) return
        val selected = current.selectedSet
        if (selected == null) {
            startRequest(R.string.sets_unavailable) {
                val sets = repo.studySets()
                mutableState.update { it.copy(sets = sets) }
            }
        } else {
            startRequest(R.string.cards_unavailable) {
                starWrite?.join()
                val cards = repo.cards(selected.id)
                mutableState.update { it.copy(cards = cards, study = it.study?.withCards(cards)) }
            }
        }
    }

    fun signOut() {
        val repo = repository ?: return
        if (mutableState.value.savingStar) return
        startRequest(R.string.logout_unavailable) {
            repo.signOut()
            mutableState.value = initialState()
        }
    }

    private fun startEmailRequest(@StringRes fallbackError: Int, action: suspend () -> Unit) {
        startRequest(fallbackError, ::authEmailRequestError, action)
    }

    private fun startRequest(
        @StringRes fallbackError: Int,
        resolveError: (Exception) -> Int? = { null },
        action: suspend () -> Unit,
    ) {
        request?.cancel()
        mutableState.update { it.copy(busy = true, error = null) }
        request = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (isActive) mutableState.update { it.copy(error = resolveError(error) ?: fallbackError) }
            } finally {
                if (isActive) mutableState.update { it.copy(busy = false) }
            }
        }
        request?.start()
    }

    private companion object {
        const val REMEMBERED_EMAIL = "remembered_email"
        const val SET_SORT = "set_sort"
    }
}
