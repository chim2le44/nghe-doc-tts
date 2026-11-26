package com.local.ttsreader.ui.navigation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.local.ttsreader.AppContainer
import com.local.ttsreader.playback.TtsPlaybackService
import com.local.ttsreader.ui.components.MiniPlayerBar
import com.local.ttsreader.ui.library.LibraryScreen
import com.local.ttsreader.ui.player.PlayerScreen
import com.local.ttsreader.ui.queue.QueueScreen
import com.local.ttsreader.ui.settings.DiagnosticLogScreen
import com.local.ttsreader.ui.settings.DictionaryScreen
import com.local.ttsreader.ui.settings.SettingsScreen

private object Routes {
    const val LIBRARY = "library"
    const val QUEUE = "queue"
    const val SETTINGS = "settings"
    const val PLAYER = "player"
    const val DICTIONARY = "dictionary"
    const val DIAGNOSTICS = "diagnostics"
}

private data class TopTab(
    val route: String,
    val label: String,
    val icon: ImageVector
)

private val TOP_TABS = listOf(
    TopTab(Routes.LIBRARY, "Thư viện", Icons.AutoMirrored.Filled.LibraryBooks),
    TopTab(Routes.QUEUE, "Hàng đợi", Icons.AutoMirrored.Filled.QueueMusic),
    TopTab(Routes.SETTINGS, "Cài đặt", Icons.Default.Settings)
)

@Composable
fun AppNavHost(
    container: AppContainer,
    openPlayerTrigger: Int = 0
) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val playbackState by container.playbackController.state.collectAsState()

    val showBottomBar = currentRoute in setOf(Routes.LIBRARY, Routes.QUEUE, Routes.SETTINGS)

    LaunchedEffect(openPlayerTrigger) {
        if (openPlayerTrigger > 0) {
            navController.navigate(Routes.PLAYER) {
                launchSingleTop = true
            }
        }
    }

    fun openPlayer() {
        navController.navigate(Routes.PLAYER) {
            launchSingleTop = true
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (showBottomBar) {
                Column {
                    MiniPlayerBar(
                        state = playbackState,
                        onOpenPlayer = ::openPlayer,
                        onTogglePlayPause = {
                            val wasPlaying = playbackState.isPlaying
                            container.playbackController.togglePlayPause()
                            if (!wasPlaying) {
                                TtsPlaybackService.start(context)
                            }
                        }
                    )
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 0.dp
                    ) {
                        TOP_TABS.forEach { tab ->
                            NavigationBarItem(
                                selected = currentRoute == tab.route,
                                onClick = {
                                    navController.navigate(tab.route) {
                                        popUpTo(navController.graph.findStartDestination().id) {
                                            saveState = true
                                        }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                },
                                icon = { Icon(tab.icon, contentDescription = tab.label) },
                                label = { Text(tab.label) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Routes.LIBRARY,
            modifier = Modifier.padding(innerPadding)
        ) {
            composable(Routes.LIBRARY) {
                LibraryScreen(
                    container = container,
                    onOpenPlayer = ::openPlayer
                )
            }
            composable(Routes.QUEUE) {
                QueueScreen(
                    container = container,
                    onOpenPlayer = ::openPlayer
                )
            }
            composable(Routes.SETTINGS) {
                SettingsScreen(
                    container = container,
                    onOpenDictionary = {
                        navController.navigate(Routes.DICTIONARY) {
                            launchSingleTop = true
                        }
                    },
                    onOpenDiagnostics = {
                        navController.navigate(Routes.DIAGNOSTICS) {
                            launchSingleTop = true
                        }
                    }
                )
            }
            composable(Routes.PLAYER) {
                PlayerScreen(
                    container = container,
                    onBack = {
                        if (!navController.popBackStack()) {
                            navController.navigate(Routes.LIBRARY) {
                                launchSingleTop = true
                            }
                        }
                    }
                )
            }
            composable(Routes.DICTIONARY) {
                DictionaryScreen(
                    container = container,
                    onBack = { navController.popBackStack() }
                )
            }
            composable(Routes.DIAGNOSTICS) {
                DiagnosticLogScreen(
                    onBack = { navController.popBackStack() }
                )
            }
        }
    }
}
