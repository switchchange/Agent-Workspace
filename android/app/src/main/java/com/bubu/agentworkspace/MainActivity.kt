package com.bubu.agentworkspace

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.bubu.agentworkspace.ai.adapter.AdapterFactory
import com.bubu.agentworkspace.data.local.SeedDataInitializer
import com.bubu.agentworkspace.data.local.dao.AgentDao
import com.bubu.agentworkspace.data.local.dao.AgentSettingsDao
import com.bubu.agentworkspace.data.local.dao.AuditLogDao
import com.bubu.agentworkspace.data.local.dao.RoomDao
import com.bubu.agentworkspace.data.local.dao.TicketDao
import com.bubu.agentworkspace.data.local.entity.RoomEntity
import com.bubu.agentworkspace.di.AdapterRegistry
import com.bubu.agentworkspace.domain.model.Agent
import com.bubu.agentworkspace.domain.model.AgentDetail
import com.bubu.agentworkspace.domain.model.AgentStatus
import com.bubu.agentworkspace.domain.model.AgentUsageSummary
import com.bubu.agentworkspace.domain.model.AttachmentKind
import com.bubu.agentworkspace.domain.model.ChannelType
import com.bubu.agentworkspace.domain.model.ComposerAttachment
import com.bubu.agentworkspace.domain.model.OfficeChannel
import com.bubu.agentworkspace.domain.model.Provider
import com.bubu.agentworkspace.domain.model.Role
import com.bubu.agentworkspace.domain.model.TicketState
import com.bubu.agentworkspace.domain.usecase.AuditLogger
import com.bubu.agentworkspace.domain.model.UsageRange
import com.bubu.agentworkspace.domain.usecase.KeepAliveUseCase
import com.bubu.agentworkspace.domain.usecase.MonitorUseCase
import com.bubu.agentworkspace.domain.usecase.WorkingTracker
import com.bubu.agentworkspace.security.ApiKeyStore
import com.bubu.agentworkspace.security.AppLockManager
import com.bubu.agentworkspace.security.AppLockState
import com.bubu.agentworkspace.security.LockMethod
import com.bubu.agentworkspace.security.StoragePermissions
import com.bubu.agentworkspace.service.OrchestratorService
import com.bubu.agentworkspace.ui.agent.AgentDetailScreen
import com.bubu.agentworkspace.ui.agent.AgentDetailViewModel
import com.bubu.agentworkspace.ui.dashboard.DashboardScreen
import com.bubu.agentworkspace.ui.dashboard.DashboardViewModel
import com.bubu.agentworkspace.ui.lock.AppLockScreen
import com.bubu.agentworkspace.ui.lock.LockSetupScreen
import com.bubu.agentworkspace.ui.lock.PinCreateForm
import com.bubu.agentworkspace.ui.monitor.MonitorScreen
import com.bubu.agentworkspace.ui.monitor.MonitorViewModel
import com.bubu.agentworkspace.ui.office.OfficeScreen
import com.bubu.agentworkspace.ui.office.OfficeViewModel
import com.bubu.agentworkspace.ui.session.SessionScreen
import com.bubu.agentworkspace.ui.settings.AppLanguage
import com.bubu.agentworkspace.ui.settings.LanguageSettings
import com.bubu.agentworkspace.ui.settings.NotebookScreen
import com.bubu.agentworkspace.ui.settings.NotebookViewModel
import com.bubu.agentworkspace.ui.settings.SettingsScreen
import com.bubu.agentworkspace.ui.settings.SettingsViewModel
import com.bubu.agentworkspace.ui.settings.SkillsScreen
import com.bubu.agentworkspace.ui.enterprise.EnterpriseScreen
import com.bubu.agentworkspace.ui.enterprise.EnterpriseViewModel
import com.bubu.agentworkspace.ui.settings.SkillsViewModel
import com.bubu.agentworkspace.ai.webview.WebViewSessionManager
import com.bubu.agentworkspace.domain.model.WebSessionStatus
import com.bubu.agentworkspace.ui.wallpaper.WallpaperBackground
import com.bubu.agentworkspace.ui.webview.WebLoginDialog
import dagger.hilt.android.AndroidEntryPoint
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Single-activity app shell. Bottom navigation:
 * Dashboard (agents), Office (rooms / chat / tasks), Monitor (usage),
 * Session (app lock + keep-alive), and Settings (ID/EN, Solo/Remote/Custom,
 * Proxy/VPN check, Morning Briefing, Seed data, Audit Log).
 */
@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    @Inject lateinit var agentDao: AgentDao
    @Inject lateinit var agentSettingsDao: AgentSettingsDao
    @Inject lateinit var roomDao: RoomDao
    @Inject lateinit var ticketDao: TicketDao
    @Inject lateinit var auditLogDao: AuditLogDao
    @Inject lateinit var workingTracker: WorkingTracker
    @Inject lateinit var auditLogger: AuditLogger
    @Inject lateinit var keepAliveUseCase: KeepAliveUseCase
    @Inject lateinit var monitorUseCase: MonitorUseCase
    @Inject lateinit var adapterRegistry: AdapterRegistry
    @Inject lateinit var adapterFactory: AdapterFactory
    @Inject lateinit var apiKeyStore: ApiKeyStore
    @Inject lateinit var webViewSessionManager: WebViewSessionManager
    @Inject lateinit var seedDataInitializer: SeedDataInitializer
    @Inject lateinit var dataStore: DataStore<Preferences>

    private lateinit var appLock: AppLockManager
    private lateinit var biometricPrompt: BiometricPrompt
    private var biometricCallback: ((Boolean) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appLock = AppLockManager(dataStore)
        biometricPrompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    biometricCallback?.invoke(true)
                    biometricCallback = null
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    biometricCallback?.invoke(false)
                    biometricCallback = null
                }
            },
        )
        val deps = MainDeps(
            agentDao = agentDao,
            agentSettingsDao = agentSettingsDao,
            roomDao = roomDao,
            ticketDao = ticketDao,
            auditLogDao = auditLogDao,
            keepAliveUseCase = keepAliveUseCase,
            monitorUseCase = monitorUseCase,
            adapterRegistry = adapterRegistry,
            adapterFactory = adapterFactory,
            apiKeyStore = apiKeyStore,
            webViewSessionManager = webViewSessionManager,
            seedDataInitializer = seedDataInitializer,
            workingTracker = workingTracker,
            auditLogger = auditLogger,
            dataStore = dataStore,
        )
        setContent {
            MaterialTheme(
                typography = Typography(
                    bodyMedium = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
                    bodySmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
                    titleSmall = TextStyle(fontSize = 15.sp, lineHeight = 20.sp),
                    labelMedium = TextStyle(fontSize = 13.sp, lineHeight = 16.sp),
                    labelSmall = TextStyle(fontSize = 12.sp, lineHeight = 16.sp),
                ),
            ) {
                val language by LanguageSettings.languageFlow(dataStore)
                    .collectAsState(initial = LanguageSettings.INDONESIAN)
                LaunchedEffect(language) { LanguageSettings.apply(language) }
                WallpaperBackground(dataStore) {
                    AppLockGate(
                        appLock = appLock,
                        onRequestBiometric = ::requestBiometricAuth,
                        deps = deps,
                    )
                }
            }
        }
    }

    fun requestBiometricAuth(onResult: (Boolean) -> Unit) {
        biometricCallback = onResult
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(AppLanguage.t("Buka kunci Agent Workspace", "Unlock Agent Workspace"))
            .setSubtitle(
                AppLanguage.t(
                    "Pakai sidik jari, wajah, atau PIN / pola / sandi perangkat",
                    "Use your fingerprint, face, or device PIN / pattern / password",
                ),
            )
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            .build()
        biometricPrompt.authenticate(info)
    }
}

private class MainDeps(
    val agentDao: AgentDao,
    val agentSettingsDao: AgentSettingsDao,
    val roomDao: RoomDao,
    val ticketDao: TicketDao,
    val auditLogDao: AuditLogDao,
    val keepAliveUseCase: KeepAliveUseCase,
    val monitorUseCase: MonitorUseCase,
    val adapterRegistry: AdapterRegistry,
    val adapterFactory: AdapterFactory,
    val apiKeyStore: ApiKeyStore,
    val webViewSessionManager: WebViewSessionManager,
    val seedDataInitializer: SeedDataInitializer,
    val workingTracker: WorkingTracker,
    val auditLogger: AuditLogger,
    val dataStore: DataStore<Preferences>,
)

private enum class Gate { Loading, Setup, Locked, Unlocked }

private enum class LockOverlay {
    None, Setup, VerifyDisable, VerifyChangePin, ChangePinForm, VerifyToBiometric, VerifyToPin
}

@Composable
private fun AppLockGate(
    appLock: AppLockManager,
    onRequestBiometric: ((Boolean) -> Unit) -> Unit,
    deps: MainDeps,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lockState by appLock.state.collectAsState(initial = null)
    // v1.2.1: lock screens follow the ID/EN toggle; default Indonesian,
    // same default as AppNav below.
    val language by LanguageSettings.languageFlow(deps.dataStore)
        .collectAsState(initial = LanguageSettings.INDONESIAN)
    val isId = LanguageSettings.isIndonesian(language)
    val biometricAvailable = remember { AppLockManager.isBiometricAvailable(context) }
    var sessionUnlocked by remember { mutableStateOf(false) }
    var overlay by remember { mutableStateOf(LockOverlay.None) }

    val unlockedRef = rememberUpdatedState(sessionUnlocked)
    val lockEnabledRef = rememberUpdatedState(lockState?.enabled == true)
    val lifecycleOwner = LocalLifecycleOwner.current
    var backgroundedAt by remember { mutableStateOf(0L) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> backgroundedAt = System.currentTimeMillis()
                Lifecycle.Event.ON_RESUME -> {
                    if (unlockedRef.value && lockEnabledRef.value && backgroundedAt > 0L &&
                        System.currentTimeMillis() - backgroundedAt > AppLockManager.BACKGROUND_RELOCK_MILLIS
                    ) {
                        sessionUnlocked = false
                    }
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val currentLock = lockState
    val gate = when {
        currentLock == null -> Gate.Loading
        sessionUnlocked -> Gate.Unlocked
        !currentLock.isSetup -> Gate.Setup
        currentLock.enabled -> Gate.Locked
        else -> Gate.Unlocked
    }

    Box(Modifier.fillMaxSize()) {
        when (gate) {
            Gate.Loading -> Box(Modifier.fillMaxSize()) { Text(if (isId) "Memuat…" else "Loading…", Modifier.padding(24.dp)) }
            Gate.Setup -> LockSetupScreen(
                isIndonesian = isId,
                biometricAvailable = biometricAvailable,
                onUseBiometric = {
                    scope.launch { appLock.enableBiometric(); sessionUnlocked = true }
                },
                onPinCreated = { pin ->
                    scope.launch { if (appLock.setPin(pin)) sessionUnlocked = true }
                },
                onSkip = { scope.launch { appLock.markSetupSkipped() } },
            )
            Gate.Locked -> AppLockScreen(
                isIndonesian = isId,
                method = lockState?.method ?: LockMethod.PIN,
                onRequestBiometric = onRequestBiometric,
                manager = appLock,
                onUnlocked = { sessionUnlocked = true },
            )
            Gate.Unlocked -> AppNav(
                deps = deps,
                lockState = lockState,
                biometricAvailable = biometricAvailable,
                onLockOverlayChange = { overlay = it },
            )
        }

        if (gate == Gate.Unlocked) {
            when (overlay) {
                LockOverlay.None -> {}
                LockOverlay.Setup -> Surface(Modifier.fillMaxSize(), color = Color.Transparent) {
                    LockSetupScreen(
                        isIndonesian = isId,
                        biometricAvailable = biometricAvailable,
                        onUseBiometric = {
                            scope.launch { appLock.enableBiometric(); overlay = LockOverlay.None }
                        },
                        onPinCreated = { pin ->
                            scope.launch { if (appLock.setPin(pin)) overlay = LockOverlay.None }
                        },
                        onSkip = { overlay = LockOverlay.None },
                    )
                }
                LockOverlay.VerifyDisable -> Surface(Modifier.fillMaxSize(), color = Color.Transparent) {
                    AppLockScreen(
                        isIndonesian = isId,
                        method = lockState?.method ?: LockMethod.PIN,
                        onRequestBiometric = onRequestBiometric,
                        manager = appLock,
                        onUnlocked = { scope.launch { appLock.disable(); overlay = LockOverlay.None } },
                        onCancel = { overlay = LockOverlay.None },
                    )
                }
                LockOverlay.VerifyChangePin -> Surface(Modifier.fillMaxSize(), color = Color.Transparent) {
                    AppLockScreen(
                        isIndonesian = isId,
                        method = lockState?.method ?: LockMethod.PIN,
                        onRequestBiometric = onRequestBiometric,
                        manager = appLock,
                        onUnlocked = { overlay = LockOverlay.ChangePinForm },
                        onCancel = { overlay = LockOverlay.None },
                    )
                }
                LockOverlay.ChangePinForm -> Surface(Modifier.fillMaxSize(), color = Color.Transparent) {
                    Column(Modifier.fillMaxSize().padding(24.dp)) {
                        PinCreateForm(
                            title = if (isId) "Atur PIN aplikasi baru" else "Set a new app PIN",
                            isIndonesian = isId,
                            onPinCreated = { pin ->
                                scope.launch { appLock.setPin(pin); overlay = LockOverlay.None }
                            },
                            onCancel = { overlay = LockOverlay.None },
                        )
                    }
                }
                LockOverlay.VerifyToBiometric -> Surface(Modifier.fillMaxSize(), color = Color.Transparent) {
                    AppLockScreen(
                        isIndonesian = isId,
                        method = lockState?.method ?: LockMethod.PIN,
                        onRequestBiometric = onRequestBiometric,
                        manager = appLock,
                        onUnlocked = { scope.launch { appLock.enableBiometric(); overlay = LockOverlay.None } },
                        onCancel = { overlay = LockOverlay.None },
                    )
                }
                LockOverlay.VerifyToPin -> Surface(Modifier.fillMaxSize(), color = Color.Transparent) {
                    AppLockScreen(
                        isIndonesian = isId,
                        method = lockState?.method ?: LockMethod.PIN,
                        onRequestBiometric = onRequestBiometric,
                        manager = appLock,
                        onUnlocked = { overlay = LockOverlay.ChangePinForm },
                        onCancel = { overlay = LockOverlay.None },
                    )
                }
            }
        }
    }
}

private data class NavItem(val route: String, val label: String, val icon: ImageVector)

@Composable
private fun AppNav(
    deps: MainDeps,
    lockState: AppLockState?,
    biometricAvailable: Boolean,
    onLockOverlayChange: (LockOverlay) -> Unit,
) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var showCreateChannel by remember { mutableStateOf(false) }
    var pendingAttachment by remember { mutableStateOf<ComposerAttachment?>(null) }

    val language by LanguageSettings.languageFlow(deps.dataStore)
        .collectAsState(initial = LanguageSettings.INDONESIAN)
    val isId = LanguageSettings.isIndonesian(language)

    // Ensure seed data + Keystore adapters + Keep-Alive service sync on unlock
    LaunchedEffect(Unit) {
        deps.seedDataInitializer.ensureSeededOnce()
        deps.adapterFactory.restoreAll()
        if (deps.keepAliveUseCase.globalEnabled().first()) {
            OrchestratorService.setRunning(context, true)
        }
    }

    val pickFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (_: SecurityException) {
                // One-off read grant is sufficient.
            }
            val (name, size) = resolveFileInfo(context, uri)
            if (size != null && size > ComposerAttachment.MAX_FILE_BYTES) {
                snackbarHostState.showSnackbar(AppLanguage.t("File lebih besar dari 20 MB.", "File is larger than 20 MB."))
            } else {
                pendingAttachment = ComposerAttachment(
                    kind = AttachmentKind.FILE,
                    ref = uri.toString(),
                    displayName = name,
                    sizeBytes = size,
                )
            }
        }
    }
    val storagePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.values.any { it }) {
            if (StoragePermissions.isPartialPhotoAccess(grants)) {
                scope.launch {
                    snackbarHostState.showSnackbar(
                        AppLanguage.t(
                            "Hanya foto terpilih yang bisa diakses — pemilih file tetap bisa memilih file apa pun.",
                            "Only selected photos are accessible — the file picker still lets you choose any single file.",
                        ),
                    )
                }
            }
            pickFileLauncher.launch(arrayOf("*/*"))
        } else {
            scope.launch {
                snackbarHostState.showSnackbar(
                    AppLanguage.t(
                        "Izin penyimpanan ditolak — lampiran file membutuhkannya di Android 12 ke bawah.",
                        "Storage permission denied — file attach needs it on Android 12 and below.",
                    ),
                )
            }
        }
    }

    Scaffold(
        containerColor = Color.Transparent,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            val backStackEntry by navController.currentBackStackEntryAsState()
            val currentRoute = backStackEntry?.destination?.route
            val items = listOf(
                NavItem("dashboard", stringResource(R.string.nav_dashboard), Icons.Filled.Home),
                NavItem("office", stringResource(R.string.nav_office), Icons.Filled.List),
                NavItem("monitor", stringResource(R.string.nav_monitor), Icons.Filled.Person),
                NavItem("session", stringResource(R.string.nav_session), Icons.Filled.Lock),
                NavItem("settings", stringResource(R.string.nav_settings), Icons.Filled.Settings),
            )
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f)) {
                items.forEach { item ->
                    NavigationBarItem(
                        selected = currentRoute == item.route,
                        onClick = { navController.navigate(item.route) { launchSingleTop = true } },
                        icon = { Icon(rememberVectorPainter(item.icon), contentDescription = item.label) },
                        label = { Text(item.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }
        },
    ) { padding ->
        NavHost(navController, startDestination = "dashboard", Modifier.padding(padding)) {
            composable("dashboard") {
                val vm: DashboardViewModel = hiltViewModel()
                DashboardScreen(
                    viewModel = vm,
                    onOpenAgent = { navController.navigate("agent/$it") },
                    onOpenOffice = { navController.navigate("office") { launchSingleTop = true } },
                    isIndonesian = isId,
                )
            }
            composable("office") {
                val vm: OfficeViewModel = hiltViewModel()
                LaunchedEffect(Unit) { vm.setIdentity(SeedDataInitializer.OWNER_USER_ID, Role.ADMIN) }
                OfficeScreen(
                    viewModel = vm,
                    isIndonesian = isId,
                    onCreateChannel = { showCreateChannel = true },
                    onAttachFile = {
                        if (StoragePermissions.needsRuntimeRequestBeforePicker() &&
                            !StoragePermissions.hasLegacyReadPermission(context)
                        ) {
                            storagePermLauncher.launch(StoragePermissions.requiredPermissions())
                        } else {
                            pickFileLauncher.launch(arrayOf("*/*"))
                        }
                    },
                    onAttachTicket = { scope.launch { snackbarHostState.showSnackbar(AppLanguage.t("Belum ada tiket — buat tugas dulu.", "No tickets yet — create a task first.")) } },
                    onOpenAgentDetail = { navController.navigate("agent/$it") },
                    pendingAttachment = pendingAttachment,
                    onPendingAttachmentConsumed = { pendingAttachment = null },
                )
            }
            composable("monitor") {
                val vm: MonitorViewModel = hiltViewModel()
                LaunchedEffect(Unit) { vm.load("all") }
                MonitorScreen(viewModel = vm, roomId = "all", isIndonesian = isId)
            }
            composable("session") {
                SessionTab(
                    deps = deps,
                    isIndonesian = isId,
                    onShowSnackbar = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
                    lockState = lockState,
                    biometricAvailable = biometricAvailable,
                    onLockOverlayChange = onLockOverlayChange,
                )
            }
            composable("settings") {
                val vm: SettingsViewModel = hiltViewModel()
                SettingsScreen(
                    viewModel = vm,
                    onOpenNotebook = { navController.navigate("settings/notebook") },
                    onOpenSkills = { navController.navigate("settings/skills") },
                    onOpenEnterprise = { navController.navigate("settings/enterprise") },
                    onOpenSession = { navController.navigate("session") },
                )
            }
            composable("settings/notebook") {
                val vm: NotebookViewModel = hiltViewModel()
                LaunchedEffect(Unit) { vm.load() }
                NotebookScreen(viewModel = vm, isIndonesian = isId)
            }
            composable("settings/skills") {
                val vm: SkillsViewModel = hiltViewModel()
                LaunchedEffect(Unit) { vm.load("owner") }
                SkillsScreen(viewModel = vm, isIndonesian = isId)
            }
            composable("settings/enterprise") {
                val vm: EnterpriseViewModel = hiltViewModel()
                EnterpriseScreen(viewModel = vm, isIndonesian = isId)
            }
            composable("agent/{agentId}") { backStackEntry ->
                val agentId = backStackEntry.arguments?.getString("agentId") ?: ""
                AgentDetailTab(
                    agentId = agentId,
                    deps = deps,
                    isIndonesian = isId,
                    onTokenUnavailable = {
                        scope.launch {
                            snackbarHostState.showSnackbar(
                                AppLanguage.t(
                                    "Token agen butuh server Remote yang aktif",
                                    "Agent tokens require active Remote server",
                                ),
                            )
                        }
                    },
                )
            }
        }
    }

    if (showCreateChannel) {
        CreateChannelDialog(
            isIndonesian = isId,
            onDismiss = { showCreateChannel = false },
            onCreate = { name ->
                scope.launch {
                    val roomId = UUID.randomUUID().toString()
                    val defaultMod = deps.agentDao.allAgentsOnce().firstOrNull { it.isModerator }?.id
                    deps.roomDao.insert(
                        RoomEntity(
                            id = roomId,
                            name = name,
                            coManagerAgentId = defaultMod,
                        ),
                    )
                    deps.auditLogger.log("channel.created", "owner", roomId, "room", "Channel #$name dibuat")
                    showCreateChannel = false
                }
            },
        )
    }
}

private fun resolveFileInfo(context: Context, uri: Uri): Pair<String?, Long?> {
    context.contentResolver.query(
        uri,
        arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
        null,
        null,
        null,
    )?.use { cursor ->
        if (cursor.moveToFirst()) {
            val name = cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else null
            return name to size
        }
    }
    return null to null
}

@Composable
private fun SessionTab(
    deps: MainDeps,
    isIndonesian: Boolean,
    onShowSnackbar: (String) -> Unit,
    lockState: AppLockState?,
    biometricAvailable: Boolean,
    onLockOverlayChange: (LockOverlay) -> Unit,
) {
    val context = LocalContext.current
    val agents by deps.agentDao.allAgents().collectAsState(initial = emptyList())
    val settingsList by deps.agentSettingsDao.allSettingsFlow().collectAsState(initial = emptyList())
    val settingsMap = remember(settingsList) { settingsList.associateBy { it.agentId } }
    val globalEnabled by deps.keepAliveUseCase.globalEnabled().collectAsState(initial = false)
    val globalInterval by deps.keepAliveUseCase.globalIntervalMinutes().collectAsState(initial = 0)
    val scope = rememberCoroutineScope()
    val webSessions by deps.webViewSessionManager.sessions.collectAsState()
    var webSessionAgentId by remember { mutableStateOf<String?>(null) }

    SessionScreen(
        isIndonesian = isIndonesian,
        agents = agents.map { entity ->
            entity.toDomainAgent(
                keepAliveEnabled = settingsMap[entity.id]?.keepAliveEnabled == true,
                hasKey = deps.apiKeyStore.hasApiKey(entity.id),
                webStatus = webSessions[entity.id]?.effectiveStatus
                    ?: WebSessionStatus.LOGIN_REQUIRED,
                webPaused = webSessions[entity.id]?.isPaused == true,
            )
        },
        onOpenWebSession = { agentId -> webSessionAgentId = agentId },
        globalEnabled = globalEnabled,
        globalIntervalMinutes = globalInterval,
        onGlobalChange = { enabled, minutes ->
            scope.launch {
                deps.keepAliveUseCase.setGlobal(enabled, minutes)
                OrchestratorService.setRunning(context, enabled)
            }
        },
        onPerAgentChange = { agentId, enabled, minutes ->
            scope.launch {
                val effectiveMin = if (enabled) (if (minutes > 0) minutes else 15) else 0
                deps.keepAliveUseCase.setPerAgent(agentId, enabled, effectiveMin)
            }
        },
        onLogout = { agentId ->
            scope.launch {
                val name = deps.agentDao.byId(agentId)?.name ?: agentId.take(8)
                deps.adapterRegistry.unregister(agentId)
                deps.apiKeyStore.deleteApiKey(agentId)
                deps.webViewSessionManager.clearAccountSession(agentId, removeMetadata = false)
                deps.agentDao.updateStatus(agentId, AgentStatus.OFFLINE.name)
                deps.auditLogger.log("agent.logout", "owner", agentId, "agent", "Sesi, cookie WebView & API key $name dihapus")
                onShowSnackbar(AppLanguage.t("Sesi $name di-logout", "Session for $name logged out"))
            }
        },
        lockEnabled = lockState?.enabled == true,
        lockMethodLabel = when (lockState?.method) {
            LockMethod.BIOMETRIC -> "Fingerprint / face" // kanonis; tampilan dilokalkan di SessionScreen
            LockMethod.PIN -> "PIN"
            null -> null
        },
        biometricAvailable = biometricAvailable,
        onLockToggle = { enabled ->
            onLockOverlayChange(if (enabled) LockOverlay.Setup else LockOverlay.VerifyDisable)
        },
        onChangePin = { onLockOverlayChange(LockOverlay.VerifyChangePin) },
        onSwitchToBiometric = { onLockOverlayChange(LockOverlay.VerifyToBiometric) },
        onSwitchToPin = { onLockOverlayChange(LockOverlay.VerifyToPin) },
    )

    // v1.7.1 interactive per-agent session dialog (login / close banner
    // manually, without wiping any session).
    webSessionAgentId?.let { agentId ->
        val entity = agents.firstOrNull { it.id == agentId }
        WebLoginDialog(
            agentId = agentId,
            agentName = entity?.name ?: "Agent",
            initialUrl = entity?.webhookUrl ?: Provider.MUSE_WEB.defaultEndpoint(),
            sessionManager = deps.webViewSessionManager,
            isIndonesian = isIndonesian,
            onLoginSaved = { loadedUrl ->
                scope.launch {
                    deps.webViewSessionManager.completeInteractiveLogin(
                        agentId,
                        entity?.webhookUrl ?: Provider.MUSE_WEB.defaultEndpoint(),
                        loadedUrl,
                    )
                    deps.agentDao.updateStatus(agentId, AgentStatus.IDLE.name)
                    deps.agentDao.updateLastSeen(agentId, System.currentTimeMillis())
                    deps.agentDao.byId(agentId)?.let { deps.adapterFactory.registerForEntity(it) }
                    deps.auditLogger.log("agent.web_login", "owner", agentId, "agent", "Sesi WebView disimpan dari Session")
                    webSessionAgentId = null
                }
            },
            onDismiss = { webSessionAgentId = null },
        )
    }
}

@Composable
private fun AgentDetailTab(
    agentId: String,
    deps: MainDeps,
    isIndonesian: Boolean,
    onTokenUnavailable: () -> Unit,
) {
    val vm: AgentDetailViewModel = hiltViewModel()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var reloadTick by remember { mutableStateOf(0) }
    var showWebLogin by remember { mutableStateOf(false) }
    var currentAgentName by remember { mutableStateOf("Agent") }
    var currentWebUrl by remember { mutableStateOf(Provider.MUSE_WEB.defaultEndpoint()) }

    val pickAvatarLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = runCatching {
                val dir = java.io.File(context.filesDir, "avatars").apply { mkdirs() }
                val file = java.io.File(dir, "$agentId.jpg")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                } ?: error("Could not open image")
                file.absolutePath
            }.getOrNull()
            if (saved != null) {
                deps.agentDao.updateAvatarUri(agentId, saved)
                deps.auditLogger.log("avatar.changed", "owner", agentId, "agent", "")
                reloadTick++
            }
        }
    }
    val workingIds by deps.workingTracker.working.collectAsState()
    val waitingIds by deps.workingTracker.waiting.collectAsState()
    val webSessions by deps.webViewSessionManager.sessions.collectAsState()
    val workspaceMode by remember(deps.dataStore) {
        deps.dataStore.data.map { it[SettingsViewModel.KEY_MODE] ?: "SOLO" }
    }.collectAsState(initial = "SOLO")

    LaunchedEffect(agentId, reloadTick, webSessions) {
        val entity = deps.agentDao.byId(agentId)
        if (entity == null) {
            vm.loadError(AppLanguage.t("Agen tidak ditemukan", "Agent not found"))
        } else {
            currentAgentName = entity.name
            currentWebUrl = deps.webViewSessionManager.normalizeUrl(entity.webhookUrl)
            val webSession = webSessions[agentId] ?: deps.webViewSessionManager.sessionFor(agentId, entity.webhookUrl)
            val agent = entity.toDomainAgent(
                hasKey = deps.apiKeyStore.hasApiKey(agentId),
                webStatus = webSession.effectiveStatus,
                webPaused = webSession.isPaused,
            )
            val tickets = deps.ticketDao.forAssignee(agentId)
            val byState = tickets.groupingBy {
                runCatching { TicketState.valueOf(it.state) }.getOrDefault(TicketState.OPEN)
            }.eachCount()
            val usageToday = deps.monitorUseCase.usageFor(agentId, UsageRange.TODAY)
            val usage7d = deps.monitorUseCase.usageFor(agentId, UsageRange.LAST_7_DAYS)
            val allRooms = deps.roomDao.allRoomsOnce()
            val coManaged = allRooms.filter { it.coManagerAgentId == agentId }
            val ticketRooms = tickets.map { it.roomId }.distinct()
                .mapNotNull { roomId -> allRooms.firstOrNull { it.id == roomId } }
            val assignedChannels = (coManaged + ticketRooms).distinctBy { it.id }.map { room ->
                OfficeChannel(
                    id = room.id,
                    name = room.name,
                    channelType = runCatching { ChannelType.valueOf(room.channelType) }
                        .getOrDefault(ChannelType.GENERAL),
                    isDm = room.isDm,
                    coManagerAgentId = room.coManagerAgentId,
                )
            }
            val dateFormat = java.text.DateFormat.getDateTimeInstance()
            val recentActivity = deps.auditLogDao.recentFor(agentId, 10).map { row ->
                val whenText = dateFormat.format(java.util.Date(row.createdAtMillis))
                "${row.action} — ${row.detail.ifBlank { row.targetType }} — $whenText"
            }
            val webOnline = agent.provider.isWebBased && webSession.effectiveStatus == WebSessionStatus.LOGGED_IN
            vm.load(
                AgentDetail(
                    agent = agent,
                    isOnline = vm.isOnline(agent.lastSeenAtMillis) || agent.hasApiKey || webOnline,
                    assignedChannels = assignedChannels,
                    ticketsByState = byState,
                    ticketsCompleted = byState[TicketState.DONE] ?: 0,
                    ticketsInReview = byState[TicketState.REVIEW] ?: 0,
                    ticketsBlocked = byState[TicketState.BLOCKED] ?: 0,
                    avgResponseMillis = usage7d.avgResponseMillis.takeIf { usage7d.apiCalls > 0 },
                    avgOpenToDoneMillis = deps.ticketDao.avgOpenToDoneMillis(agentId),
                    usageToday = AgentUsageSummary(usageToday.messagesSent, usageToday.messagesReceived, usageToday.tokensIn, usageToday.tokensOut, usageToday.apiCalls, usageToday.errors),
                    usage7d = AgentUsageSummary(usage7d.messagesSent, usage7d.messagesReceived, usage7d.tokensIn, usage7d.tokensOut, usage7d.apiCalls, usage7d.errors),
                    recentActivity = recentActivity,
                    hasServerToken = false,
                    webhookUrl = entity.webhookUrl,
                    canSelfApprove = entity.canSelfApprove,
                ),
            )
        }
    }
    AgentDetailScreen(
        viewModel = vm,
        isIndonesian = isIndonesian,
        isRemoteMode = workspaceMode == "REMOTE" || workspaceMode == "CUSTOM",
        onIssueToken = { onTokenUnavailable() },
        onRevokeToken = { onTokenUnavailable() },
        isWorking = workingIds.contains(agentId),
        isWaiting = waitingIds.containsKey(agentId),
        onToggleSelfApprove = { allowed ->
            scope.launch {
                deps.agentDao.updateCanSelfApprove(agentId, allowed)
                deps.auditLogger.log("self_approve.changed", "owner", agentId, "agent", if (allowed) "enabled" else "disabled")
                reloadTick++
            }
        },
        onSaveRolePrompt = { text ->
            scope.launch {
                deps.agentDao.updateRolePrompt(agentId, text)
                deps.auditLogger.log("role_prompt.changed", "owner", agentId, "agent", "")
                reloadTick++
            }
        },
        onPickAvatar = { pickAvatarLauncher.launch("image/*") },
        onRemoveAvatar = {
            scope.launch {
                runCatching { java.io.File(context.filesDir, "avatars/$agentId.jpg").delete() }
                deps.agentDao.updateAvatarUri(agentId, null)
                deps.auditLogger.log("avatar.removed", "owner", agentId, "agent", "")
                reloadTick++
            }
        },
        onOpenWebLogin = { showWebLogin = true },
        onToggleWebPause = {
            scope.launch {
                val nextPaused = !deps.webViewSessionManager.isPaused(agentId)
                deps.webViewSessionManager.setPaused(agentId, nextPaused)
                deps.auditLogger.log(
                    if (nextPaused) "agent.web_paused" else "agent.web_resumed",
                    "owner",
                    agentId,
                    "agent",
                    "",
                )
                reloadTick++
            }
        },
        webProfileLabel = if (deps.webViewSessionManager.isMultiProfileSupported()) {
            if (isIndonesian) "Profil Chromium Terisolasi: ${deps.webViewSessionManager.profileNameFor(agentId)}"
            else "Isolated Chromium Profile: ${deps.webViewSessionManager.profileNameFor(agentId)}"
        } else {
            if (isIndonesian) "Vault Cookie Keystore Terisolasi per Akun"
            else "Isolated Keystore Per-Account Cookie Vault"
        },
    )

    if (showWebLogin) {
        WebLoginDialog(
            agentId = agentId,
            agentName = currentAgentName,
            initialUrl = currentWebUrl,
            sessionManager = deps.webViewSessionManager,
            isIndonesian = isIndonesian,
            onLoginSaved = { loadedUrl ->
                scope.launch {
                    deps.webViewSessionManager.completeInteractiveLogin(agentId, currentWebUrl, loadedUrl)
                    val now = System.currentTimeMillis()
                    deps.agentDao.updateStatus(agentId, AgentStatus.IDLE.name)
                    deps.agentDao.updateLastSeen(agentId, now)
                    deps.agentDao.byId(agentId)?.let { deps.adapterFactory.registerForEntity(it) }
                    deps.auditLogger.log("agent.web_login", "owner", agentId, "agent", "Sesi WebView disimpan")
                    showWebLogin = false
                    reloadTick++
                }
            },
            onDismiss = { showWebLogin = false },
        )
    }
}

private fun com.bubu.agentworkspace.data.local.entity.AgentEntity.toDomainAgent(
    keepAliveEnabled: Boolean = false,
    hasKey: Boolean = false,
    webStatus: WebSessionStatus = WebSessionStatus.LOGIN_REQUIRED,
    webPaused: Boolean = false,
): Agent = Agent(
    id = id,
    name = name,
    emailOrId = emailOrId,
    provider = runCatching { Provider.valueOf(provider) }.getOrDefault(Provider.CUSTOM),
    status = runCatching { AgentStatus.valueOf(status) }.getOrDefault(AgentStatus.OFFLINE),
    avatarUri = avatarUri,
    rolePrompt = rolePrompt,
    proxyHost = proxyHost,
    proxyPort = proxyPort,
    proxyUsername = proxyUsername,
    quotaLimit = quotaLimit,
    quotaUsed = quotaUsed,
    quotaResetsAtMillis = quotaResetsAtMillis,
    lastSeenAtMillis = lastSeenAtMillis,
    keepAliveEnabled = keepAliveEnabled,
    modelName = modelName,
    proxyUrl = proxyUrl,
    isModerator = isModerator,
    canSelfApprove = canSelfApprove,
    webhookUrl = webhookUrl,
    hasApiKey = hasKey,
    webSessionStatus = webStatus,
    isWebPaused = webPaused,
)

@Composable
private fun CreateChannelDialog(isIndonesian: Boolean, onDismiss: () -> Unit, onCreate: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isIndonesian) "Channel Baru" else "New Channel") },
        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = com.bubu.agentworkspace.ui.wallpaper.LocalDialogAlpha.current),
        text = {
            Column {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text(if (isIndonesian) "Nama channel" else "Channel name") })
            }
        },
        confirmButton = {
            TextButton(onClick = { if (name.isNotBlank()) onCreate(name.trim()) }, enabled = name.isNotBlank()) { Text(if (isIndonesian) "Buat" else "Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (isIndonesian) "Batal" else "Cancel") } },
    )
}
