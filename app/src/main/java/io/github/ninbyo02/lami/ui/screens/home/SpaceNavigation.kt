package io.github.ninbyo02.lami.ui.screens.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.spaces.SpaceCatalog
import io.github.ninbyo02.lami.spaces.SpaceLocation
import io.github.ninbyo02.lami.spaces.SpaceMailProvider
import io.github.ninbyo02.lami.spaces.SpaceStore
import io.github.ninbyo02.lami.spaces.SpaceVersion
import io.github.ninbyo02.lami.spaces.resumeSpaceDeletions
import java.io.IOException
import kotlinx.coroutines.launch

internal class SpaceNavigation(
    private val catalog: State<SpaceCatalog?>,
    private val selection: MutableState<String?>,
    mailSelection: MutableState<String?>,
    mailProvider: MutableState<SpaceMailProvider>,
    driveSelection: MutableState<String?>,
    tasksSelection: MutableState<String?>,
) {
    val spaces: List<SpaceVersion> get() = catalog.value?.spaces.orEmpty()
    var placementId by mutableStateOf<String?>(null)
    var mailConnectionId by mailSelection
        private set
    var mailConnectionProvider by mailProvider
        private set
    var driveConnectionId by driveSelection
    var tasksConnectionId by tasksSelection
    val activeTab: SpaceVersion? get() = pinned(SpaceLocation.TAB).firstOrNull { it.id == selection.value }

    fun space(id: String): SpaceVersion? = catalog.value?.get(id)

    fun pinned(location: SpaceLocation): List<SpaceVersion> = catalog.value?.pinned(location).orEmpty()

    fun selectTab(id: String?) {
        selection.value = id
    }

    fun manageMail(id: String, provider: SpaceMailProvider) {
        mailConnectionProvider = provider
        mailConnectionId = id
    }

    fun closeMailConnection() {
        mailConnectionId = null
    }
}

@Composable
internal fun rememberSpaceNavigation(store: SpaceStore): SpaceNavigation {
    val catalog = store.catalog.collectAsStateWithLifecycle()
    val selection = rememberSaveable { mutableStateOf<String?>(null) }
    val mailSelection = rememberSaveable { mutableStateOf<String?>(null) }
    val mailProvider = rememberSaveable { mutableStateOf(SpaceMailProvider.GMAIL) }
    val driveSelection = rememberSaveable { mutableStateOf<String?>(null) }
    val tasksSelection = rememberSaveable { mutableStateOf<String?>(null) }
    val navigation = remember(catalog, selection, mailSelection, mailProvider, driveSelection, tasksSelection) {
        SpaceNavigation(catalog, selection, mailSelection, mailProvider, driveSelection, tasksSelection)
    }
    val context = LocalContext.current.applicationContext
    LaunchedEffect(store) {
        store.loadCatalog()
        resumeSpaceDeletions(context, store)
    }
    LaunchedEffect(catalog.value) {
        if (catalog.value != null && navigation.activeTab == null) navigation.selectTab(null)
    }
    return navigation
}

@Composable
internal fun SpaceHomeContent(
    navigation: SpaceNavigation,
    drawerState: DrawerState,
    canNavigate: Boolean,
    spaceContent: @Composable (SpaceVersion) -> Unit,
    chatContent: @Composable () -> Unit,
) {
    val active = navigation.activeTab
    val tabs = navigation.pinned(SpaceLocation.TAB)
    val chatState = rememberSaveableStateHolder()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    BackHandler(enabled = active != null) {
        if (!canNavigate) return@BackHandler
        if (drawerState.isOpen) scope.launch { drawerState.close() }
        else navigation.selectTab(null)
    }
    Column(Modifier.fillMaxSize()) {
        if (tabs.isNotEmpty()) {
            val selected = tabs.indexOfFirst { it.id == active?.id } + 1
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (active != null) {
                        IconButton(
                            onClick = { scope.launch { drawerState.open() } },
                            enabled = canNavigate,
                            modifier = Modifier.testTag("space-tab-open-sidebar"),
                        ) {
                            Icon(Icons.AutoMirrored.Filled.List, stringResource(R.string.space_open_sidebar))
                        }
                    }
                    // Recreate the subcomposed tab row when its order changes, including while Chat stays selected.
                    key(tabs.map(SpaceVersion::id)) {
                        ScrollableTabRow(
                            selectedTabIndex = selected,
                            modifier = Modifier.weight(1f).testTag("space-main-tabs"),
                            edgePadding = 0.dp,
                        ) {
                            Tab(
                                selected = active == null,
                                onClick = { navigation.selectTab(null) },
                                enabled = canNavigate,
                                modifier = Modifier.testTag("space-chat-tab"),
                                text = { Text(stringResource(R.string.space_chat_tab)) },
                            )
                            tabs.forEach { space ->
                                Tab(
                                    selected = space.id == active?.id,
                                    enabled = canNavigate,
                                    onClick = {
                                        focus.clearFocus()
                                        keyboard?.hide()
                                        navigation.selectTab(space.id)
                                    },
                                    modifier = Modifier.testTag("space-main-tab-${space.id}"),
                                    text = {
                                        Text(
                                            space.title,
                                            Modifier.widthIn(max = 144.dp),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            if (active == null) {
                chatState.SaveableStateProvider("chat") { chatContent() }
            } else {
                key(active.id) { spaceContent(active) }
            }
        }
    }
}

@Composable
internal fun SpaceSidebarShortcut(space: SpaceVersion, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().testTag("space-sidebar-${space.id}"),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Dashboard, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(space.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun SpacePlacementButton(space: SpaceVersion, navigation: SpaceNavigation, enabled: Boolean = true) {
    IconButton(
        onClick = { navigation.placementId = space.id },
        enabled = enabled,
        modifier = Modifier.testTag("space-placement-${space.id}"),
    ) {
        Icon(Icons.Outlined.PushPin, stringResource(R.string.space_placement_title, space.title))
    }
}

@Composable
internal fun SpacePlacementDialog(navigation: SpaceNavigation, store: SpaceStore, space: SpaceVersion) {
    val scope = rememberCoroutineScope()
    var busy by remember(space.id) { mutableStateOf(false) }
    var failed by remember(space.id) { mutableStateOf(false) }
    fun update(change: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try {
                change()
            } catch (_: IOException) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) navigation.placementId = null },
        title = { Text(stringResource(R.string.space_placement_title, space.title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SpaceLocation.entries.forEach { location ->
                    val order = navigation.pinned(location)
                    val index = order.indexOfFirst { it.id == space.id }
                    SpacePlacementOption(
                        location = location,
                        pinned = index >= 0,
                        enabled = !busy,
                        canMoveEarlier = index > 0,
                        canMoveLater = index in 0 until order.lastIndex,
                        onToggle = { pinned -> update { store.setPinned(space.id, location, pinned) } },
                        onMove = { offset -> update { store.movePin(space.id, location, offset) } },
                    )
                }
                if (failed) {
                    Text(stringResource(R.string.space_placement_failed), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { navigation.placementId = null },
                enabled = !busy,
                modifier = Modifier.testTag("space-close-placement"),
            ) { Text(stringResource(R.string.space_close)) }
        },
    )
}

@Composable
private fun SpacePlacementOption(
    location: SpaceLocation,
    pinned: Boolean,
    enabled: Boolean,
    canMoveEarlier: Boolean,
    canMoveLater: Boolean,
    onToggle: (Boolean) -> Unit,
    onMove: (Int) -> Unit,
) {
    val sidebar = location == SpaceLocation.SIDEBAR
    val tag = if (sidebar) "space-place-sidebar" else "space-place-tab"
    val label = stringResource(if (sidebar) R.string.space_placement_sidebar else R.string.space_placement_tab)
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag(tag)
                .toggleable(value = pinned, enabled = enabled, role = Role.Switch, onValueChange = onToggle),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, Modifier.weight(1f).padding(end = 12.dp))
            Switch(checked = pinned, onCheckedChange = null, enabled = enabled)
        }
        if (canMoveEarlier || canMoveLater) {
            Row(Modifier.align(Alignment.End)) {
                IconButton(
                    onClick = { onMove(-1) },
                    enabled = enabled && canMoveEarlier,
                    modifier = Modifier.testTag("$tag-earlier"),
                ) {
                    Icon(
                        if (sidebar) Icons.Filled.ArrowUpward else Icons.AutoMirrored.Filled.ArrowBack,
                        stringResource(R.string.space_placement_earlier, label),
                    )
                }
                IconButton(
                    onClick = { onMove(1) },
                    enabled = enabled && canMoveLater,
                    modifier = Modifier.testTag("$tag-later"),
                ) {
                    Icon(
                        if (sidebar) Icons.Filled.ArrowDownward else Icons.AutoMirrored.Filled.ArrowForward,
                        stringResource(R.string.space_placement_later, label),
                    )
                }
            }
        }
    }
}
