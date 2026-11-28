package com.mozunitor.app.feature.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.mozunitor.app.AppContainer
import com.mozunitor.app.feature.login.LoginScreen
import com.mozunitor.app.feature.links.LinksScreen
import com.mozunitor.app.feature.ops.OpsScreen
import com.mozunitor.app.feature.overview.OverviewScreen
import com.mozunitor.app.feature.pair.PairEntryHost
import com.mozunitor.app.feature.pair.PairScreen
import com.mozunitor.app.feature.panels.PanelsScreen
import com.mozunitor.app.feature.settings.SettingsScreen
import com.mozunitor.app.feature.sync.SyncScreen

private object Routes {
    const val PANELS = "panels"
    const val SETTINGS = "settings"
    const val LOGIN = "login"
    const val LOGIN_PATTERN = "$LOGIN/{panelId}"
    const val OVERVIEW = "overview"
    const val OVERVIEW_PATTERN = "$OVERVIEW/{panelId}"
    const val LINKS = "links"
    const val LINKS_PATTERN = "$LINKS/{panelId}"
    const val OPS = "ops"
    const val OPS_PATTERN = "$OPS/{panelId}/{serviceId}"
    const val SYNC = "sync"
}

internal object EntryVisibility {
    private val VISIBLE_ROUTES = setOf(Routes.PANELS, Routes.SETTINGS, Routes.SYNC)

    fun allows(route: String?): Boolean = when {
        route == null -> false
        route in VISIBLE_ROUTES -> true
        else -> route.startsWith("${Routes.OVERVIEW}/")
    }
}

@Composable
fun MozunitorNavHost(container: AppContainer) {
    val navController = rememberNavController()
    val currentEntry by navController.currentBackStackEntryAsState()
    val showEntry = EntryVisibility.allows(currentEntry?.destination?.route)
    Box(Modifier.fillMaxSize()) {
        NavHost(navController = navController, startDestination = Routes.PANELS) {
            composable(Routes.PANELS) {
                PanelsScreen(
                    container = container,
                    onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                    onLogin = { panelId -> navController.navigate("${Routes.LOGIN}/$panelId") },
                    onOpenOverview = { panelId -> navController.navigate("${Routes.OVERVIEW}/$panelId") },
                )
            }
            composable(
                route = Routes.LOGIN_PATTERN,
                arguments = listOf(navArgument("panelId") { type = NavType.StringType }),
            ) { entry ->
                val panelId = entry.arguments?.getString("panelId").orEmpty()
                LoginScreen(
                    container = container,
                    panelId = panelId,
                    onBack = { navController.popBackStack() },
                    onLoggedIn = {
                        navController.navigate("${Routes.OVERVIEW}/$panelId") {
                            popUpTo(Routes.LOGIN_PATTERN) { inclusive = true }
                        }
                    },
                )
            }
            composable(
                route = Routes.OVERVIEW_PATTERN,
                arguments = listOf(navArgument("panelId") { type = NavType.StringType }),
            ) { entry ->
                val panelId = entry.arguments?.getString("panelId").orEmpty()
                OverviewScreen(
                    container = container,
                    panelId = panelId,
                    onBack = { navController.popBackStack() },
                    onSessionExpired = {
                        navController.navigate("${Routes.LOGIN}/$panelId") {
                            popUpTo(Routes.OVERVIEW_PATTERN) { inclusive = true }
                        }
                    },
                    onOpenLinks = { id -> navController.navigate("${Routes.LINKS}/$id") },
                )
            }
            composable(
                route = Routes.LINKS_PATTERN,
                arguments = listOf(navArgument("panelId") { type = NavType.StringType }),
            ) { entry ->
                val panelId = entry.arguments?.getString("panelId").orEmpty()
                LinksScreen(
                    container = container,
                    panelId = panelId,
                    onBack = { navController.popBackStack() },
                    onSessionExpired = {
                        navController.navigate("${Routes.LOGIN}/$panelId") {
                            popUpTo(Routes.LINKS_PATTERN) { inclusive = true }
                        }
                    },
                    onOpenOps = { serviceId ->
                        navController.navigate("${Routes.OPS}/$panelId/$serviceId")
                    },
                )
            }
            composable(
                route = Routes.OPS_PATTERN,
                arguments = listOf(
                    navArgument("panelId") { type = NavType.StringType },
                    navArgument("serviceId") { type = NavType.StringType },
                ),
            ) { entry ->
                val panelId = entry.arguments?.getString("panelId").orEmpty()
                val serviceId = entry.arguments?.getString("serviceId").orEmpty()
                OpsScreen(
                    container = container,
                    panelId = panelId,
                    serviceId = serviceId,
                    onBack = { navController.popBackStack() },
                    onSessionExpired = {
                        navController.navigate("${Routes.LOGIN}/$panelId") {
                            popUpTo(Routes.OPS_PATTERN) { inclusive = true }
                        }
                    },
                )
            }
            composable(Routes.SETTINGS) {
                SettingsScreen(
                    container = container,
                    onBack = { navController.popBackStack() },
                    onOpenSync = { navController.navigate(Routes.SYNC) },
                )
            }
            composable(Routes.SYNC) {
                var pairing by rememberSaveable { mutableStateOf(false) }
                var refreshKey by rememberSaveable { mutableIntStateOf(0) }
                if (pairing) {
                    PairScreen(
                        container = container,
                        onClose = {
                            pairing = false
                            refreshKey++
                        },
                        onOpenSync = {
                            pairing = false
                            refreshKey++
                        },
                    )
                } else {
                    SyncScreen(
                        container = container,
                        onBack = { navController.popBackStack() },
                        onOpenPairing = { pairing = true },
                        refreshKey = refreshKey,
                    )
                }
            }
        }
        PairEntryHost(container = container, showEntry = showEntry)
    }
}
