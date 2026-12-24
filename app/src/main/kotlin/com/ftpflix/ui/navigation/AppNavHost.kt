package com.ftpflix.ui.navigation

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bookmarks
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavOptionsBuilder
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.ftpflix.core.config.AppearanceConfig
import com.ftpflix.core.config.NavBarStyle
import com.ftpflix.core.util.fromRouteToken
import com.ftpflix.core.util.toRouteToken
import com.ftpflix.ui.components.BottomNavItem
import com.ftpflix.ui.components.ClassicBottomNav
import com.ftpflix.ui.components.IslandNavBar
import com.ftpflix.ui.components.LayerBlurBackdrop
import com.ftpflix.ui.components.RefreshRate
import com.ftpflix.ui.components.glassBlurConfig
import com.ftpflix.ui.components.rememberLiveContentBackdrop
import com.ftpflix.ui.details.DetailsScreen
import com.ftpflix.ui.home.HomeScreen
import com.ftpflix.ui.library.LibraryScreen
import com.ftpflix.ui.mylist.MyListScreen
import com.ftpflix.ui.player.PlayerScreen
import com.ftpflix.ui.search.HistoryScreen
import com.ftpflix.ui.search.SearchScreen
import com.ftpflix.ui.search.SeeAllScreen
import com.ftpflix.ui.settings.AppearanceSettingsScreen
import com.ftpflix.ui.settings.SettingsScreen
import com.ftpflix.ui.theme.Motion
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.Json
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration.Companion.milliseconds

// Only navigate when the current screen is idle, so taps during a transition are dropped.
private fun NavHostController.canNavigate() =
    currentBackStackEntry?.lifecycle?.currentState == Lifecycle.State.RESUMED

private fun NavHostController.navigateDebounced(route: Any, block: NavOptionsBuilder.() -> Unit = {}) {
    if (!canNavigate()) return
    navigate(route) {
        launchSingleTop = true
        block()
    }
}

private fun NavHostController.navigateTopLevel(route: Any) {
    if (!canNavigate()) return
    navigate(route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

// Pop only when interactive and something is beneath; avoids double-pop on back (N8).
private fun NavHostController.popSafely() {
    val entry = currentBackStackEntry ?: return
    if ((entry.lifecycle.currentState == Lifecycle.State.RESUMED) && (previousBackStackEntry != null)) {
        popBackStack()
    }
}

private fun topLevelDestination(destination: androidx.navigation.NavDestination?): Boolean =
    (destination?.hasRoute<HomeRoute>() == true) ||
        (destination?.hasRoute<SearchRoute>() == true) ||
        (destination?.hasRoute<LibraryRoute>() == true) ||
        (destination?.hasRoute<MyListRoute>() == true) ||
        (destination?.hasRoute<SettingsRoute>() == true)

private fun topLevelIndex(destination: androidx.navigation.NavDestination?): Int =
    when {
        destination?.hasRoute<HomeRoute>() == true -> 0
        destination?.hasRoute<SearchRoute>() == true -> 1
        destination?.hasRoute<LibraryRoute>() == true -> 2
        destination?.hasRoute<MyListRoute>() == true -> 3
        destination?.hasRoute<SettingsRoute>() == true -> 4
        else -> -1
    }

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun AppNavHost(
    navController: NavHostController = rememberNavController(),
    appearance: AppearanceConfig = AppearanceConfig(),
) {
    val backStack by navController.currentBackStackEntryAsState()
    val destination = backStack?.destination
    val topLevel = topLevelDestination(destination)
    val selectedIndex = topLevelIndex(destination)
    val islandBlurActive = topLevel && appearance.navBarStyle == NavBarStyle.ISLAND &&
        appearance.blurEnabled && appearance.navBlur
    // Recorded every frame so the floating navigation island can blur live content.
    val contentLayer = rememberGraphicsLayer()
    val nativeIslandBlur = islandBlurActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val islandLayerBackdrop = remember(contentLayer) { LayerBlurBackdrop(contentLayer) }
    var rootSize by remember { mutableStateOf(IntSize.Zero) }
    val rootView = LocalView.current
    val navItems = remember {
        listOf(
            BottomNavItem(Icons.Rounded.Home, "Home"),
            BottomNavItem(Icons.Rounded.Search, "Search"),
            BottomNavItem(Icons.Rounded.VideoLibrary, "Library"),
            BottomNavItem(Icons.Rounded.Bookmarks, "My List"),
            BottomNavItem(Icons.Rounded.Settings, "Settings"),
        )
    }
    val topLevelRoutes = remember {
        listOf(HomeRoute, SearchRoute, LibraryRoute, MyListRoute, SettingsRoute)
    }

    islandLayerBackdrop.width = rootSize.width.toFloat()
    islandLayerBackdrop.height = rootSize.height.toFloat()

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val density = LocalDensity.current
        SideEffect {
            islandLayerBackdrop.effect = if (nativeIslandBlur) {
                val radiusPx = with(density) { (4.dp + 16.dp * appearance.blurStrength).toPx() }
                BlurEffect(radiusPx, radiusPx, TileMode.Clamp)
            } else {
                null
            }
        }
    }

    LaunchedEffect(nativeIslandBlur, islandLayerBackdrop) {
        if (!nativeIslandBlur) return@LaunchedEffect
        // Redraw the island's glass layer every display frame while the blur is active.
        while (isActive) {
            withFrameNanos { }
            islandLayerBackdrop.frame++
        }
    }

    LaunchedEffect(islandBlurActive) {
        if (!islandBlurActive) {
            RefreshRate.normal(rootView)
            return@LaunchedEffect
        }
        // Keep the display at its highest refresh rate while the island animates.
        try {
            while (isActive) {
                RefreshRate.high(rootView)
                delay(250.milliseconds)
            }
        } finally {
            RefreshRate.normal(rootView)
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .onGloballyPositioned { rootSize = it.size }
    ) {
        // Transitions:
        //  - Tab switches slide by tab index.
        //  - Pushes slide the new page in; the old page parallaxes a quarter width.
        //  - Back pops slide out full width while the revealed page slides in a quarter,
        //    using one shared LinearEasing duration so the gesture tracks the finger.
        //  - Player opens as a vertical modal rise; back uses the same slide as any page.
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .drawWithContent {
                    contentLayer.record { this@drawWithContent.drawContent() }
                    drawLayer(contentLayer)
                },
            color = MaterialTheme.colorScheme.background,
        ) {
            NavHost(
                navController = navController,
                startDestination = HomeRoute,
                enterTransition = {
                    val initialIdx = topLevelIndex(initialState.destination)
                    val targetIdx = topLevelIndex(targetState.destination)

                    if ((initialIdx != -1) && (targetIdx != -1)) {
                        val fromLeft = targetIdx < initialIdx
                        slideInHorizontally(Motion.PageSlide) { if (fromLeft) -it else it }
                    } else {
                        slideInHorizontally(Motion.PageSlide) { it }
                    }
                },
                exitTransition = {
                    when {
                        // Player is a vertical modal: whatever is underneath holds still (N2).
                        targetState.destination.hasRoute<PlayerRoute>() ->
                            ExitTransition.KeepUntilTransitionsFinished
                        else -> {
                            val initialIdx = topLevelIndex(initialState.destination)
                            val targetIdx = topLevelIndex(targetState.destination)
                            if ((initialIdx != -1) && (targetIdx != -1)) {
                                val exitLeft = targetIdx > initialIdx
                                slideOutHorizontally(Motion.PageSlide) { if (exitLeft) -it else it }
                            } else {
                                // Push: parallax a quarter width under the incoming page (N5).
                                slideOutHorizontally(Motion.PageSlide) { -it / 4 }
                            }
                        }
                    }
                },
                popEnterTransition = {
                    val initialIdx = topLevelIndex(initialState.destination)
                    val targetIdx = topLevelIndex(targetState.destination)
                    if ((initialIdx != -1) && (targetIdx != -1)) {
                        val fromLeft = targetIdx < initialIdx
                        slideInHorizontally(Motion.PopSlide) { if (fromLeft) -it / 4 else it / 4 }
                    } else {
                        slideInHorizontally(Motion.PopSlide) { -it / 4 }
                    }
                },
                popExitTransition = {
                    val initialIdx = topLevelIndex(initialState.destination)
                    val targetIdx = topLevelIndex(targetState.destination)
                    if ((initialIdx != -1) && (targetIdx != -1)) {
                        val exitLeft = targetIdx > initialIdx
                        slideOutHorizontally(Motion.PopSlide) { if (exitLeft) -it else it }
                    } else {
                        slideOutHorizontally(Motion.PopSlide) { it }
                    }
                },
            ) {
                composable<HomeRoute> {
                    HomeScreen(
                        onOpen = { (id, _, _, _, _, _, _, _, _) ->
                            navController.navigateDebounced(DetailsRoute(id.toRouteToken()))
                        },
                        onOpenKey = { entity ->
                            navController.navigateDebounced(
                                PlayerRoute(
                                    mediaKey = entity.streamUrl.toRouteToken(),
                                    contentKey = entity.mediaKey.toRouteToken(),
                                    title = entity.title,
                                    posterUrl = entity.posterUrl ?: "",
                                    episodeLabel = entity.episodeLabel.orEmpty(),
                                    year = entity.year ?: 0,
                                    headers = entity.streamHeaders ?: "",
                                ),
                            )
                        },
                        onSearch = { navController.navigateTopLevel(SearchRoute) },
                        onSeeAll = { id -> navController.navigateDebounced(SeeAllRoute(id.toRouteToken())) },
                    )
                }
                composable<SearchRoute> {
                    SearchScreen(
                        onOpen = { (id, _, _, _, _, _, _, _, _) ->
                            navController.navigateDebounced(DetailsRoute(id.toRouteToken()))
                        },
                    )
                }
                composable<LibraryRoute> {
                    LibraryScreen(
                        onOpen = { (id, _, _, _, _, _, _, _, _) ->
                            navController.navigateDebounced(DetailsRoute(id.toRouteToken()))
                        },
                    )
                }
                composable<MyListRoute> {
                    MyListScreen(
                        onOpen = { (id, _, _, _, _, _, _, _, _) ->
                            navController.navigateDebounced(DetailsRoute(id.toRouteToken()))
                        },
                    )
                }
                // Detail screens share the global transitions above.
                composable<DetailsRoute> {
                    DetailsScreen(
                        onBack = { navController.popSafely() },
                        onPlay = { (mediaKey, contentKey, title, posterUrl, episodeLabel, year, headers) ->
                            navController.navigateDebounced(
                                PlayerRoute(
                                    mediaKey = mediaKey.toRouteToken(),
                                    contentKey = contentKey.toRouteToken(),
                                    title = title,
                                    posterUrl = posterUrl ?: "",
                                    episodeLabel = episodeLabel ?: "",
                                    year = year ?: 0,
                                    headers = runCatching { Json.encodeToString(headers) }.getOrDefault(""),
                                ),
                            )
                        },
                    )
                }
                composable<PlayerRoute>(
                    enterTransition = {
                        // Opens as a vertical modal rise; back slides out like any other page.
                        slideInVertically(Motion.PlayerSlide) { it } + fadeIn(Motion.PlayerFade)
                    },
                ) {
                    PlayerScreen(
                        onBack = { navController.popSafely() },
                        // The destination's own enter/exit transition; PlayerScreen restores
                        // orientation/system bars the moment its exit starts (N7).
                        navTransition = transition,
                    )
                }
                composable<SeeAllRoute> { entry ->
                    val (routeShelfId) = entry.toRoute<SeeAllRoute>()
                    SeeAllScreen(
                        shelfId = routeShelfId.fromRouteToken(),
                        onBack = { navController.popSafely() },
                        onOpen = { (id, _, _, _, _, _, _, _, _) ->
                            navController.navigateDebounced(DetailsRoute(id.toRouteToken()))
                        },
                    )
                }
                composable<SettingsRoute> {
                    SettingsScreen(
                        onOpenHistory = { navController.navigateDebounced(HistoryRoute) },
                        onOpenAppearance = { navController.navigateDebounced(AppearanceRoute) },
                    )
                }
                composable<AppearanceRoute> {
                    AppearanceSettingsScreen(onBack = { navController.popSafely() })
                }
                composable<HistoryRoute> {
                    HistoryScreen(
                        onBack = { navController.popSafely() },
                        onOpen = { key ->
                            navController.navigateDebounced(DetailsRoute(key.toRouteToken()))
                        },
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = topLevel,
            enter = slideInVertically { it / 2 } + fadeIn(),
            exit = slideOutVertically { it / 2 } + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            val onSelect: (Int) -> Unit = { index ->
                topLevelRoutes.getOrNull(index)?.let { navController.navigateTopLevel(it) }
            }
            if (appearance.navBarStyle == NavBarStyle.ISLAND) {
                val navBlurConfig = remember(appearance.blurStrength, appearance.blurQuality) {
                    glassBlurConfig(appearance.blurStrength, appearance.blurQuality)
                }
                val engineBackdrop = if (islandBlurActive && !nativeIslandBlur) {
                    rememberLiveContentBackdrop(
                        layer = contentLayer,
                        enabled = true,
                        config = navBlurConfig,
                        fullWidth = rootSize.width,
                        fullHeight = rootSize.height,
                    )
                } else {
                    null
                }
                IslandNavBar(
                    items = navItems,
                    selectedIndex = selectedIndex.coerceAtLeast(0),
                    onSelect = onSelect,
                    backdrop = engineBackdrop,
                    layerBackdrop = if (nativeIslandBlur) islandLayerBackdrop else null,
                )
            } else {
                ClassicBottomNav(
                    items = navItems,
                    selectedIndex = selectedIndex.coerceAtLeast(0),
                    onSelect = onSelect,
                )
            }
        }
    }
}
