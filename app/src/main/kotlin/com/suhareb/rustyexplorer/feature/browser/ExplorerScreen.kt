package com.suhareb.rustyexplorer.feature.browser

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.suhareb.rustyexplorer.R
import com.suhareb.rustyexplorer.data.Prefs
import com.suhareb.rustyexplorer.data.StorageAccess
import java.io.File
import kotlinx.coroutines.launch

@Composable
fun ExplorerScreen(vm: ExplorerViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val prefs by vm.prefs.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val compact = LocalConfiguration.current.screenWidthDp < 840

    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) vm.onResume()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    val legacyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        vm.onResume()
    }
    val requestAccess: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                context.startActivity(StorageAccess.settingsIntent(context))
            } catch (_: Exception) {
                context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            legacyPermission.launch(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            )
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.openSaf(uri)
    }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    LaunchedEffect(Unit) {
        vm.effects.collect { e ->
            when (e) {
                is UiEffect.OpenFile -> if (!openWithOtherApp(context, e.path)) vm.showMessage("No app can open this file")
                is UiEffect.Share -> if (!shareFiles(context, e.paths)) vm.showMessage("Could not share these files")
                UiEffect.RequestNotifications ->
                    if (Build.VERSION.SDK_INT >= 33 &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                UiEffect.RequestInstallPermission -> context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                )
            }
        }
    }
    LaunchedEffect(state.message?.id) {
        state.message?.let {
            snackbar.showSnackbar(it.text)
            vm.consumeMessage(it.id)
        }
    }

    BackHandler(enabled = state.destination != Destination.HOME) { vm.back() }
    BackHandler(enabled = state.preview != null || state.archive != null) { vm.closeOverlay() }
    BackHandler(enabled = compact && drawerState.isOpen) { scope.launch { drawerState.close() } }

    val openMenu: () -> Unit = { scope.launch { drawerState.open() } }
    val navigate: (Destination) -> Unit = { d ->
        when (d) {
            Destination.ANALYZER -> vm.openAnalyzer()
            Destination.DUPLICATES -> vm.openDuplicates()
            else -> vm.setDestination(d)
        }
        scope.launch { drawerState.close() }
    }
    val openPath: (String) -> Unit = { p ->
        vm.openPath(p)
        scope.launch { drawerState.close() }
    }
    val pickSaf: () -> Unit = {
        scope.launch { drawerState.close() }
        picker.launch(null)
    }

    val content: @Composable () -> Unit = {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            snackbarHost = { SnackbarHost(snackbar, Modifier.navigationBarsPadding()) },
        ) { _ ->
            Box(Modifier.fillMaxSize()) {
                when (state.destination) {
                    Destination.HOME -> HomeScreen(state, prefs, vm, compact, openMenu, requestAccess)
                    Destination.BROWSE -> BrowseScreen(state, prefs, vm, compact, openMenu)
                    Destination.RECENT -> RecentScreen(state, vm, compact, openMenu)
                    Destination.ANALYZER -> AnalyzerScreen(state, vm, compact, openMenu)
                    Destination.DUPLICATES -> DuplicatesScreen(state, vm, compact, openMenu)
                    Destination.NETWORK -> NetworkScreen(state, vm, compact, openMenu)
                    Destination.TRANSFERS -> TransfersScreen(vm, compact, openMenu)
                    Destination.SETTINGS -> SettingsScreen(state, prefs, vm, compact, openMenu)
                }
                state.archive?.let { ArchiveScreen(it, vm) }
                state.preview?.let { PreviewScreen(it, vm) }
            }
        }
    }

    if (compact) {
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                ModalDrawerSheet {
                    SidebarContent(Modifier, state, prefs, navigate, openPath, pickSaf)
                }
            },
            content = content,
        )
    } else {
        Row(Modifier.fillMaxSize()) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.width(264.dp).fillMaxHeight()) {
                SidebarContent(
                    Modifier.statusBarsPadding().navigationBarsPadding(),
                    state, prefs, navigate, openPath, pickSaf,
                )
            }
            Box(Modifier.weight(1f)) { content() }
        }
    }

    DialogHost(state, vm)
}

@Composable
private fun SidebarContent(
    modifier: Modifier,
    state: ExplorerState,
    prefs: Prefs,
    onDestination: (Destination) -> Unit,
    onOpenPath: (String) -> Unit,
    onPickSaf: () -> Unit,
) {
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text("Rusty Explorer", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(16.dp, 14.dp))
        NavItem(R.drawable.ic_home, "Home", state.destination == Destination.HOME) { onDestination(Destination.HOME) }
        NavItem(R.drawable.ic_folder, "Browse", state.destination == Destination.BROWSE) { onDestination(Destination.BROWSE) }
        NavItem(R.drawable.ic_history, "Recent", state.destination == Destination.RECENT) { onDestination(Destination.RECENT) }
        NavItem(R.drawable.ic_analytics, "Storage analysis", state.destination == Destination.ANALYZER) { onDestination(Destination.ANALYZER) }
        NavItem(R.drawable.ic_copy, "Duplicate finder", state.destination == Destination.DUPLICATES) { onDestination(Destination.DUPLICATES) }
        NavItem(R.drawable.ic_cloud, "Network", state.destination == Destination.NETWORK) { onDestination(Destination.NETWORK) }
        NavItem(
            R.drawable.ic_swap,
            if (state.activeTransfers > 0) "Transfers (${state.activeTransfers})" else "Transfers",
            state.destination == Destination.TRANSFERS,
        ) { onDestination(Destination.TRANSFERS) }
        NavItem(R.drawable.ic_settings, "Settings", state.destination == Destination.SETTINGS) { onDestination(Destination.SETTINGS) }
        HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
        SidebarLabel("Locations")
        state.roots.forEach { r -> NavItem(R.drawable.ic_folder_outline, r.label, false) { onOpenPath(r.path) } }
        NavItem(R.drawable.ic_new_folder, "Open granted folder…", false, onPickSaf)
        if (prefs.favourites.isNotEmpty()) {
            SidebarLabel("Favourites")
            prefs.favourites.forEach { p -> NavItem(R.drawable.ic_star, File(p).name.ifEmpty { p }, false) { onOpenPath(p) } }
        }
    }
}

@Composable
private fun SidebarLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp),
    )
}

@Composable
private fun NavItem(@DrawableRes icon: Int, label: String, selected: Boolean, onClick: () -> Unit) {
    NavigationDrawerItem(
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        selected = selected,
        onClick = onClick,
        icon = { Icon(painterResource(icon), contentDescription = null) },
        modifier = Modifier.padding(vertical = 1.dp),
    )
}
