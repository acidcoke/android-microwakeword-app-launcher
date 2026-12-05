package io.github.acidcoke.wwlauncher.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import io.github.acidcoke.wwlauncher.graph
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    /** A model shared with / opened in the app ("Open with", plan §13.1). */
    private val sharedModel = MutableStateFlow<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIntent(intent)
        setContent { AppTheme { AppNav(sharedModel) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Listening may need the UI to be visible to start (Android 14+ foreground rules).
        graph.listening.ensureRunning()
    }

    private fun handleIntent(intent: Intent?) {
        val uri = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            else -> null
        }
        if (uri != null) sharedModel.value = uri
    }
}

object Routes {
    const val ONBOARDING = "onboarding"
    const val HOME = "home"
    const val WAKE_WORD = "wakeword/{id}"
    const val PICK_APP = "pick/{id}"
    /** Choose an app first, then the wake words that open it ("By app" view). */
    const val ADD_APP = "addapp"
    const val HISTORY = "history"
    const val FALSE_POSITIVES = "falsepositives?wakeWord={wakeWord}"
    const val SETTINGS = "settings"
    const val IMPORT = "import"
    const val PRACTICE = "practice/{id}"

    fun wakeWord(id: String) = "wakeword/$id"
    fun pickApp(id: String) = "pick/$id"
    fun falsePositives(wakeWord: String? = null) = if (wakeWord == null) "falsepositives" else "falsepositives?wakeWord=$wakeWord"
    fun practice(id: String) = "practice/$id"
}

@Composable
fun AppNav(sharedModel: MutableStateFlow<Uri?>) {
    val context = LocalContext.current
    val settings by context.graph.settings.settings.collectAsState(initial = null)
    val shared by sharedModel.collectAsState()
    val nav = rememberNavController()
    val s = settings
    if (s == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    LaunchedEffect(shared) { if (shared != null && s.onboardingDone) nav.navigate(Routes.IMPORT) }

    NavHost(nav, startDestination = if (s.onboardingDone) Routes.HOME else Routes.ONBOARDING) {
        composable(Routes.ONBOARDING) {
            OnboardingScreen(onDone = { nav.navigate(Routes.HOME) { popUpTo(Routes.ONBOARDING) { inclusive = true } } })
        }
        composable(Routes.HOME) {
            HomeScreen(
                openWakeWord = { nav.navigate(Routes.wakeWord(it)) },
                openHistory = { nav.navigate(Routes.HISTORY) },
                openFalsePositives = { nav.navigate(Routes.falsePositives()) },
                openSettings = { nav.navigate(Routes.SETTINGS) },
                openImport = { nav.navigate(Routes.IMPORT) },
                addApp = { nav.navigate(Routes.ADD_APP) },
            )
        }
        composable(Routes.WAKE_WORD, arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
            val id = entry.arguments?.getString("id").orEmpty()
            WakeWordScreen(
                id = id,
                back = { nav.popBackStack() },
                pickApp = { nav.navigate(Routes.pickApp(id)) },
                openFalsePositives = { nav.navigate(Routes.falsePositives(id)) },
                openPractice = { nav.navigate(Routes.practice(id)) },
            )
        }
        composable(Routes.PICK_APP, arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
            AppPickerScreen(wakeWordId = entry.arguments?.getString("id").orEmpty(), back = { nav.popBackStack() })
        }
        composable(Routes.ADD_APP) { AppPickerScreen(wakeWordId = null, back = { nav.popBackStack() }) }
        composable(Routes.HISTORY) { HistoryScreen(back = { nav.popBackStack() }) }
        composable(
            Routes.FALSE_POSITIVES,
            arguments = listOf(navArgument("wakeWord") { type = NavType.StringType; nullable = true; defaultValue = null }),
        ) { entry ->
            FalsePositivesScreen(wakeWordId = entry.arguments?.getString("wakeWord"), back = { nav.popBackStack() })
        }
        composable(Routes.SETTINGS) { SettingsScreen(back = { nav.popBackStack() }) }
        composable(Routes.IMPORT) {
            ImportScreen(
                sharedUri = shared,
                onShareHandled = { sharedModel.value = null },
                back = { nav.popBackStack() },
                installed = { id -> nav.navigate(Routes.practice(id)) { popUpTo(Routes.HOME) } },
            )
        }
        composable(Routes.PRACTICE, arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
            PracticeScreen(id = entry.arguments?.getString("id").orEmpty(), back = { nav.popBackStack() })
        }
    }
}
