package com.lagradost.cloudstream3.ui.remote

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.core.os.bundleOf
import androidx.lifecycle.lifecycleScope
import com.lagradost.cloudstream3.desktopsync.ComputerRemote
import com.lagradost.cloudstream3.utils.BaseComposeFragment
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The remote control for a paired computer. The connection to it lives as long as this page, see [ComputerRemote]. */
class ComputerRemoteFragment : BaseComposeFragment() {
    private val computer get() = arguments?.getString(COMPUTER).orEmpty()

    @Composable
    override fun Content() = ComputerRemoteScreen.Content()

    override fun onStart() {
        super.onStart()
        ComputerRemote.open(computer, this)
        // The notification comes once there is something to steer. It can only be started from an open app.
        viewLifecycleOwner.lifecycleScope.launch {
            ComputerRemote.shown.first { it?.state?.isOpen == true }
            context?.let(ComputerRemoteService::start)
        }
    }

    override fun onStop() {
        super.onStop()
        ComputerRemote.left(this)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        ComputerRemote.close(this)
    }

    companion object {
        private const val COMPUTER = "computer"
        fun arguments(id: String): Bundle = bundleOf(COMPUTER to id)
    }
}
