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
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.service.ScreenCaptureService
import com.example.ui.DexStreamScreen
import com.example.ui.DexStreamViewModel
import com.example.ui.theme.DexLinkTheme

class MainActivity : ComponentActivity() {

    private val viewModel: DexStreamViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )

        setContent {
            DexLinkTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()

                val projectionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    val data = result.data
                    val displayId = uiState.effectiveSelectedDisplayId
                    if (result.resultCode == Activity.RESULT_OK && data != null && displayId != null) {
                        viewModel.reportValidationError(null)
                        val serviceIntent = ScreenCaptureService.createStartIntent(
                            context = this,
                            resultCode = result.resultCode,
                            resultData = data,
                            wssUrl = uiState.settings.wssUrl,
                            roomPin = uiState.settings.roomPin,
                            resolution = uiState.settings.resolution,
                            jpegQuality = uiState.settings.jpegQuality,
                            displayId = displayId
                        )
                        ContextCompat.startForegroundService(this, serviceIntent)
                    } else {
                        viewModel.reportValidationError(getString(R.string.error_projection_denied))
                    }
                }

                val launchMediaProjectionConsent: () -> Unit = {
                    val selectedDisplayId = uiState.effectiveSelectedDisplayId
                    if (selectedDisplayId == null || !uiState.isSelectedDisplayAllowed) {
                        viewModel.reportValidationError(getString(R.string.error_primary_blocked))
                    } else if (!uiState.isWssUrlValid) {
                        viewModel.reportValidationError(getString(R.string.error_invalid_wss))
                    } else if (!uiState.isPinValid) {
                        viewModel.reportValidationError(getString(R.string.error_invalid_pin))
                    } else {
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

                        // Target the selected Samsung DeX secondary displayId when supported by One UI / Android
                        val options: ActivityOptionsCompat? =
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                                selectedDisplayId != Display.DEFAULT_DISPLAY
                            ) {
                                try {
                                    ActivityOptionsCompat.makeBasic().setLaunchDisplayId(selectedDisplayId)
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
                }

                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { _ ->
                    // Proceed with screen capture consent even if notification is denied; FGS still runs
                    launchMediaProjectionConsent()
                }

                DexStreamScreen(
                    uiState = uiState,
                    onWssUrlChange = viewModel::updateWssUrl,
                    onRoomPinChange = viewModel::updateRoomPin,
                    onResolutionSelect = viewModel::selectResolution,
                    onJpegQualityChange = viewModel::updateJpegQuality,
                    onDisplaySelect = viewModel::selectDisplay,
                    onAllowPrimaryToggle = viewModel::setAllowPrimaryForTest,
                    onRefreshDisplays = viewModel::refreshDisplays,
                    onStartStreaming = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            ContextCompat.checkSelfPermission(
                                this,
                                Manifest.permission.POST_NOTIFICATIONS
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            launchMediaProjectionConsent()
                        }
                    },
                    onStopStreaming = {
                        startService(ScreenCaptureService.createStopIntent(this))
                    }
                )
            }
        }
    }
}
