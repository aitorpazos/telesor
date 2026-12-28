package dev.telesor.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import dev.telesor.TelesorApp
import dev.telesor.data.DeviceRole
import dev.telesor.service.StreamingService
import dev.telesor.ui.screens.ConnectionScreen
import dev.telesor.ui.screens.PairingScreen
import dev.telesor.ui.screens.PermissionGateScreen
import dev.telesor.ui.screens.RoleSelectionScreen
import dev.telesor.ui.screens.SettingsScreen
import dev.telesor.ui.theme.TelesorTheme
import dev.telesor.util.PermissionHelper

class MainActivity : ComponentActivity() {

    private var serviceBound = false

    private val serviceState = mutableStateOf<StreamingService?>(null)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            serviceState.value = (binder as StreamingService.LocalBinder).service
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceState.value = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Start (so the session survives unbind) and bind (to read state / invoke actions).
        startService(StreamingService.createIntent(this))
        serviceBound = bindService(Intent(this, StreamingService::class.java), connection, Context.BIND_AUTO_CREATE)

        setContent {
            TelesorTheme {
                val boundService by serviceState
                val service = boundService
                if (service == null) {
                    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                        Text(
                            text = "Starting Telesor…",
                            modifier = Modifier.padding(innerPadding),
                        )
                    }
                } else {
                    TelesorNavigation(service)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        serviceState.value?.attachActivity(this)
    }

    override fun onResume() {
        super.onResume()
        serviceState.value?.attachActivity(this)
    }

    override fun onPause() {
        serviceState.value?.detachActivity()
        super.onPause()
    }

    override fun onDestroy() {
        // Unbinding is not a disconnect: an active session keeps running in the service.
        if (serviceBound) runCatching { unbindService(connection) }
        serviceBound = false
        serviceState.value = null
        super.onDestroy()
    }
}

object Routes {
    const val ROLE_SELECTION = "role_selection"
    const val PERMISSIONS = "permissions/{role}"
    const val PAIRING = "pairing/{role}"
    const val CONNECTION = "connection/{role}"
    const val SETTINGS = "settings"

    fun permissions(role: String) = "permissions/$role"
    fun pairing(role: String) = "pairing/$role"
    fun connection(role: String) = "connection/$role"
}

@Composable
fun TelesorNavigation(service: StreamingService) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val connectionState by service.connectionManager.connectionState.collectAsState()

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Routes.ROLE_SELECTION,
            modifier = Modifier.padding(innerPadding),
        ) {
            composable(Routes.ROLE_SELECTION) {
                RoleSelectionScreen(
                    onRoleSelected = { role ->
                        val perms = when (role) {
                            DeviceRole.PROVIDER -> PermissionHelper.providerPermissions(context)
                            DeviceRole.CONSUMER -> PermissionHelper.consumerPermissions(context)
                        }
                        if (PermissionHelper.allGranted(context, perms)) {
                            navController.navigate(Routes.pairing(role.name))
                        } else {
                            navController.navigate(Routes.permissions(role.name))
                        }
                    },
                    onSettings = {
                        navController.navigate(Routes.SETTINGS)
                    },
                )
            }

            composable(Routes.PERMISSIONS) { backStackEntry ->
                val roleName = backStackEntry.arguments?.getString("role") ?: "PROVIDER"
                PermissionGateScreen(
                    roleName = roleName,
                    onAllGranted = {
                        navController.navigate(Routes.pairing(roleName)) {
                            popUpTo(Routes.permissions(roleName)) { inclusive = true }
                        }
                    },
                    onBack = { navController.popBackStack() },
                )
            }

            composable(Routes.PAIRING) { backStackEntry ->
                val roleName = backStackEntry.arguments?.getString("role") ?: "PROVIDER"
                PairingScreen(
                    roleName = roleName,
                    connectionManager = service.connectionManager,
                    onPaired = {
                        navController.navigate(Routes.connection(roleName)) {
                            popUpTo(Routes.ROLE_SELECTION)
                        }
                    },
                    onBack = { navController.popBackStack() },
                )
            }

            composable(Routes.CONNECTION) { backStackEntry ->
                val roleName = backStackEntry.arguments?.getString("role") ?: "PROVIDER"
                val latencyMs by service.connectionManager.latencyMs.collectAsState()

                ConnectionScreen(
                    roleName = roleName,
                    latencyMs = latencyMs,
                    connectionState = connectionState,
                    cameraSessionManager = service.cameraSessionManager,
                    nfcSessionManager = service.nfcSessionManager,
                    onStartCamera = { useFront -> service.startCamera(useFront) },
                    onStopCamera = { service.stopCamera() },
                    onSurfaceAvailable = { surface -> service.setPreviewSurface(surface) },
                    onSurfaceDestroyed = { service.setPreviewSurface(null) },
                    onStartNfc = { service.startNfc() },
                    onStopNfc = { service.stopNfc() },
                    onDisconnect = {
                        service.disconnect()
                        navController.navigate(Routes.ROLE_SELECTION) {
                            popUpTo(Routes.ROLE_SELECTION) { inclusive = true }
                        }
                    },
                )
            }

            composable(Routes.SETTINGS) {
                SettingsScreen(
                    service = service,
                    onBack = { navController.popBackStack() },
                )
            }
        }
    }
}
