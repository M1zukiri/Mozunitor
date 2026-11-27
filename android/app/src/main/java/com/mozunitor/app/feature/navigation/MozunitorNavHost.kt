package com.mozunitor.app.feature.navigation

import androidx.compose.runtime.Composable
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.mozunitor.app.AppContainer
import com.mozunitor.app.feature.login.LoginScreen
import com.mozunitor.app.feature.panels.PanelsScreen
import com.mozunitor.app.feature.settings.SettingsScreen

private object Routes {
    const val PANELS = "panels"
    const val SETTINGS = "settings"
    const val LOGIN = "login"
    const val LOGIN_PATTERN = "$LOGIN/{panelId}"
}

@Composable
fun MozunitorNavHost(container: AppContainer) {
    val navController = rememberNavController()
    NavHost(navController = navController, startDestination = Routes.PANELS) {
        composable(Routes.PANELS) {
            PanelsScreen(
                container = container,
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                onLogin = { panelId -> navController.navigate("${Routes.LOGIN}/$panelId") },
            )
        }
        composable(
            route = Routes.LOGIN_PATTERN,
            arguments = listOf(navArgument("panelId") { type = NavType.StringType }),
        ) { entry ->
            LoginScreen(
                container = container,
                panelId = entry.arguments?.getString("panelId").orEmpty(),
                onBack = { navController.popBackStack() },
                onLoggedIn = { navController.popBackStack() },
            )
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(
                container = container,
                onBack = { navController.popBackStack() },
            )
        }
    }
}
