package com.example

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.Display
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.service.ScreenCaptureService
import com.example.ui.DexStreamScreen
import com.example.ui.DexStreamViewModel
import com.example.ui.theme.DexLinkTheme

class MainActivity : ComponentActivity() {

    private val viewModel: DexStreamViewModel by viewModels()

    override fun onResume() {
        super.onResume()
        viewModel.refreshShizukuStatus()
        viewModel.refreshDisplays()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )

        setContent {
            DexLinkTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                var pendingDisplayId by remember { mutableStateOf<Int?>(null) }
                var pendingCreatedVirtualDisplay by remember { mutableStateOf(false) }

                val projectionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    val data = result.data
                    val targetDisplayId = pendingDisplayId ?: uiState.effectiveSelectedDisplayId
                    val createdByOneClick = pendingCreatedVirtualDisplay
                    pendingDisplayId = null
                    pendingCreatedVirtualDisplay = false

                    if (result.resultCode == Activity.RESULT_OK && data != null && targetDisplayId != null) {
                        viewModel.reportValidationError(null)
                        val serviceIntent = ScreenCaptureService.createStartIntent(
                            context = this,
                            resultCode = result.resultCode,
                            resultData = data,
                            roomPin = uiState.settings.roomPin,
                            resolution = uiState.settings.resolution,
                            displayId = targetDisplayId
                        )
                        ContextCompat.startForegroundService(this, serviceIntent)
                    } else {
                        if (createdByOneClick) {
                            viewModel.cleanupVirtualDisplayIfNeeded()
                        }
                        viewModel.reportValidationError(getString(R.string.error_projection_denied))
                    }
                }

                val launchMediaProjectionForDisplay: (Int, Boolean) -> Unit = { displayId, createdVirtualDisplay ->
                    pendingDisplayId = displayId
                    pendingCreatedVirtualDisplay = createdVirtualDisplay

                    val projectionManager =
                        getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    val captureIntent =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            projectionManager.createScreenCaptureIntent(
                                MediaProjectionConfig.createConfigForUserChoice()
                            )
                        } else {
                            projectionManager.createScreenCaptureIntent()
                        }

                    val options: ActivityOptionsCompat? =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                            displayId != Display.DEFAULT_DISPLAY
                        ) {
                            try {
                                ActivityOptionsCompat.makeBasic().setLaunchDisplayId(displayId)
                            } catch (_: Throwable) {
                                null
                            }
                        } else {
                            null
                        }

                    try {
                        projectionLauncher.launch(captureIntent, options)
                    } catch (_: Throwable) {
                        projectionLauncher.launch(captureIntent)
                    }
                }

                val triggerOneClickStart: () -> Unit = {
                    viewModel.prepareOneClickStart { resolvedDisplayId, createdVirtualDisplay ->
                        launchMediaProjectionForDisplay(resolvedDisplayId, createdVirtualDisplay)
                    }
                }

                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { _ ->
                    triggerOneClickStart()
                }

                DexStreamScreen(
                    uiState = uiState,
                    onRoomPinChange = viewModel::updateRoomPin,
                    onResolutionSelect = viewModel::selectResolution,
                    onDisplaySelect = viewModel::selectDisplay,
                    onAllowPrimaryToggle = viewModel::setAllowPrimaryForTest,
                    onRefreshDisplays = viewModel::refreshDisplays,
                    onShizukuBadgeClick = { viewModel.handleShizukuBadgeClick(this) },
                    onStartStreaming = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            ContextCompat.checkSelfPermission(
                                this,
                                Manifest.permission.POST_NOTIFICATIONS
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            triggerOneClickStart()
                        }
                    },
                    onStopStreaming = {
                        startService(ScreenCaptureService.createStopIntent(this))
                        viewModel.cleanupVirtualDisplayIfNeeded()
                    }
                )
            }
        }
    }
}
