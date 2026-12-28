package dev.trooped.tvquickbars.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.fragment.app.Fragment

/**
 * Fragment hosting the pure Jetpack Compose SettingsScreen.
 */
class SettingsFragment : Fragment() {
    private var resumeTick by mutableIntStateOf(0)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val autoCheckUpdate = arguments?.getBoolean(ARG_AUTO_CHECK_UPDATE, false) == true
        return ComposeView(requireContext()).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                SettingsScreen(
                    fragment = this@SettingsFragment,
                    resumeTick = resumeTick,
                    autoCheckUpdate = autoCheckUpdate
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeTick++
    }

    companion object {
        const val ARG_AUTO_CHECK_UPDATE = "auto_check_update"
    }
}
