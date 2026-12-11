package vn.servio.core.ui

import android.content.ActivityNotFoundException
import android.os.Bundle
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.annotation.MenuRes
import androidx.annotation.NavigationRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavController
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.ui.setupWithNavController
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import vn.servio.core.R
import vn.servio.core.data.local.TokenStore
import vn.servio.core.databinding.ActivityMainHostBinding
import vn.servio.core.ui.auth.navigateToLogin
import vn.servio.core.update.AppRelease
import vn.servio.core.update.AppUpdater
import vn.servio.core.utils.SessionEvents
import javax.inject.Inject

/**
 * Single activity shared by both apps. Each app subclasses it (annotated with @AndroidEntryPoint)
 * and provides its navigation graph, bottom-nav menu and the ids of the 5 tab destinations.
 */
abstract class MainHostActivity : AppCompatActivity() {

    @Inject lateinit var sessionEvents: SessionEvents
    @Inject lateinit var tokenStore: TokenStore
    @Inject lateinit var appUpdater: AppUpdater

    @get:NavigationRes protected abstract val navGraphRes: Int
    @get:MenuRes protected abstract val bottomMenuRes: Int

    /** Destinations that show the bottom navigation. Menu item ids must equal these destination ids. */
    protected abstract val topLevelDestinations: Set<Int>

    protected lateinit var navController: NavController
        private set

    /** For tab badges (e.g. unread notifications). */
    protected lateinit var bottomNav: BottomNavigationView
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val binding = ActivityMainHostBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }
        // The root already pads for the navigation bar; stop BottomNavigationView adding it a second time.
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomNav) { _, insets -> insets }

        val navHost = binding.navHost.getFragment<NavHostFragment>()
        navController = navHost.navController
        // Always set the graph: after process death the NavController restores its back stack onto it.
        navController.setGraph(navGraphRes)

        bottomNav = binding.bottomNav
        binding.bottomNav.inflateMenu(bottomMenuRes)
        binding.bottomNav.setupWithNavController(navController)
        navController.addOnDestinationChangedListener { _, destination, _ ->
            binding.bottomNav.isVisible = destination.id in topLevelDestinations
        }

        offerUpdate()

        // Refresh token rejected (TokenAuthenticator): go back to login from anywhere.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                sessionEvents.expired.collect { navController.navigateToLogin() }
            }
        }
    }

    /** Once per process: a newer demo APK on the backend is offered as an in-place update. */
    private fun offerUpdate() {
        if (updateChecked) return
        updateChecked = true
        lifecycleScope.launch {
            val release = appUpdater.newerRelease() ?: return@launch
            val message = buildString {
                append(getString(R.string.update_message, release.versionName))
                release.notes?.takeIf { it.isNotBlank() }?.let { append("\n\n").append(it) }
            }
            MaterialAlertDialogBuilder(this@MainHostActivity)
                .setTitle(R.string.update_title)
                .setMessage(message)
                .setNegativeButton(R.string.update_later, null)
                .setPositiveButton(R.string.update_now) { _, _ -> downloadUpdate(release) }
                .show()
        }
    }

    private fun downloadUpdate(release: AppRelease) {
        val progress = LinearProgressIndicator(this).apply {
            isIndeterminate = true
            val pad = resources.getDimensionPixelSize(R.dimen.screen_padding)
            setPadding(pad, pad, pad, 0)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.update_downloading)
            .setView(progress)
            .setCancelable(false)
            .show()
        lifecycleScope.launch {
            val apk = runCatching {
                appUpdater.download(release) { percent ->
                    if (percent >= 0) progress.setProgressCompat(percent, true)
                }
            }.getOrNull()
            dialog.dismiss()
            if (apk == null) {
                Toast.makeText(this@MainHostActivity, R.string.update_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            try {
                startActivity(appUpdater.installIntent(apk))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this@MainHostActivity, R.string.update_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // The session may have expired while the app was in the background (the event above is not replayed).
        val inAuthFlow = navController.currentDestination?.parent?.id == R.id.auth_graph
        if (!tokenStore.hasSession && !inAuthFlow) {
            navController.navigateToLogin()
        }
    }

    private companion object {
        /** Survives activity re-creation (rotation), reset with the process. */
        var updateChecked = false
    }
}
