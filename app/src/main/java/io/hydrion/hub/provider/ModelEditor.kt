package io.hydrion.hub.provider

import androidx.compose.ui.res.stringResource
import io.hydrion.hub.R

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel

@Composable
internal fun ModelEditor(
    provider: Provider, initial: ProviderModel, exists: Boolean, isDefault: Boolean,
    otherModels: List<ProviderModel>,
    onBack: () -> Unit, onSave: (ProviderModel, Boolean) -> Unit, onDelete: () -> Unit
) {
    val owner = viewModel<ModelFormOwner>()
    val draft = remember(initial.id, owner) { owner.open(initial, provider.mode, isDefault) }
    ModelEditor(draft, exists, otherModels, onlineChat = provider.chatProtocol() != null,
        onBack = { owner.close(); onBack() },
        onSave = { model, makeDefault -> owner.close(); onSave(model, makeDefault) },
        onDelete = { owner.close(); onDelete() })
}

@Composable
internal fun ModelEditor(
    draft: ModelEditDraft, exists: Boolean, otherModels: List<ProviderModel>, onlineChat: Boolean,
    onBack: () -> Unit, onSave: (ProviderModel, Boolean) -> Unit, onDelete: () -> Unit,
    fadeScrollEdges: Boolean = false,
    clearFocusOnExit: Boolean = true,
) {
    var error by rememberSaveable { mutableStateOf<Int?>(null) }
    var discard by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val pageStates = rememberSaveableStateHolder()
    fun releaseEditor() { if (clearFocusOnExit) focus.clearFocus() }
    val exit = { releaseEditor(); onBack() }
    val requestExit = { if (draft.dirty) discard = true else exit() }
    val save = {
        val problem = draft.error(otherModels)
        if (problem != null) {
            draft.page = problem.first
            error = problem.second
        } else {
            val edited = draft.buildModel()
            val default = draft.type != ModelType.Embedding && draft.makeDefault
            releaseEditor()
            onSave(edited, default)
        }
    }
    BackHandler(onBack = requestExit)
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = requestExit) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.settings_back)) }
        Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
            Text(stringResource(if (exists) R.string.model_edit else R.string.model_add),
                fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
            if (draft.profile.externalId.isNotBlank()) {
                Text(draft.profile.externalId, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val saveLabel = stringResource(R.string.model_save)
        TextButton(onClick = save, modifier = Modifier.semantics { contentDescription = saveLabel }) {
            Text(stringResource(if (exists) R.string.settings_save else R.string.model_add))
        }
    }
    Spacer(Modifier.height(8.dp))
    ModelSegments(ModelPage.entries.map { it to stringResource(it.title) }, draft.page, Role.Tab) { page ->
        focus.clearFocus()
        draft.page = page
    }
    Spacer(Modifier.height(8.dp))
    error?.let { Text(stringResource(it), Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    pageStates.SaveableStateProvider(draft.page.name) {
        val scroll = rememberScrollState()
        val edges = if (fadeScrollEdges) Modifier.modelConfigEdgeFades(scroll, MaterialTheme.colorScheme.background) else Modifier
        Column(Modifier.fillMaxWidth().then(edges).verticalScroll(scroll).padding(top = 4.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)) {
            when (draft.page) {
                ModelPage.Basic -> ModelBasicTab(draft)
                ModelPage.Reasoning -> ModelReasoningTab(draft.profile) { draft.profile = it; error = null }
                ModelPage.Advanced -> {
                    ModelAdvancedTab(draft.profile, draft.budget, draft.imageBudget, draft.headers, onlineChat,
                        onProfile = { draft.profile = it; error = null }, onBudget = { draft.budget = it },
                        onImageBudget = { draft.imageBudget = it }, onHeaders = { draft.headers = it })
                    ConfigurableParameters(draft)
                    if (exists) TextButton(onClick = { deleting = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.model_remove), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
    if (discard) DiscardChanges(onKeep = { discard = false }, onDiscard = {
        discard = false // The editor can remain composed during the return animation.
        exit()
    })
    if (deleting) ConfirmRemoval(stringResource(R.string.model_remove_named, draft.initial.name), { deleting = false }) {
        releaseEditor()
        onDelete()
    }
}

@Composable
private fun ConfigurableParameters(draft: ModelEditDraft) {
    ModelGroup(stringResource(R.string.model_params)) {
        draft.builtinOptions().forEach { option ->
            val selected = option.key in draft.checked
            ModelToggle(if (option.key == "speed") stringResource(R.string.model_speed) else chatCapabilityLabel(option), selected) {
                draft.checked = if (it) draft.checked + option.key else draft.checked - option.key
            }
        }
        draft.custom.forEach { field ->
            key(field.id) {
                val update: (CapabilityDraft) -> Unit = { new ->
                    draft.custom = draft.custom.map { if (it.id == field.id) new else it }
                }
                ModelField(stringResource(R.string.model_field_key), field.key, { update(field.copy(key = it)) })
                ModelField(stringResource(R.string.model_field_label), field.label, { update(field.copy(label = it)) })
                ModelField(stringResource(R.string.model_field_values), field.values, { update(field.copy(values = it)) })
                TextButton(onClick = { draft.custom = draft.custom.filterNot { it.id == field.id } }) { Text(stringResource(R.string.model_delete_param)) }
            }
        }
        TextButton(onClick = { draft.custom = draft.custom + CapabilityDraft() }) { Text(stringResource(R.string.model_add_param)) }
    }
}
