package io.github.mainui.stateapi

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import com.armsx2.EmuState
import com.armsx2.runtime.MainActivityRuntime
import com.armsx2.ui.InGameOverlay
import com.armsx2.ui.WindowImpl
import com.armsx2.ui.touch.TouchControls
import java.util.function.BooleanSupplier
import kr.co.iefriends.pcsx2.NativeApp

/**
 * ARMSX1's side of the MainUI State API ([MainUIStateApi]). MainUI's slots 0-9 are the save state
 * picker's own (Slot 1-10, PSX Lab's slots 0-9); MainUI's resume state is PSX Lab slot 99
 * ("<game>-99.psxlabstate" beside them), which neither the picker nor the save manager shows, apart
 * from ARMSX1's own autosave. Saving and loading go through the picker's calls
 * (NativeApp.saveStateToSlot / loadStateFromSlot), which PSX Lab carries out on its emulation
 * thread between frames, also while paused: ARMSX1's own pause (its menu, a pause of its own) is
 * kept through a save or load, not lifted, so the game never runs under its menu.
 */
object Armsx1States : MainUIStateApi.Emulator {
    private const val SLOTS = 10
    private const val RESUME = 99

    /** This session boots a game (not the BIOS alone). */
    @Volatile private var hasGame = false
    /**
     * MainUI's pause took effect (not one ARMSX1 holds). Read by MainActivityRuntime's stuck-pause
     * backstop, which otherwise resumes a pause with no ARMSX1 menu over it.
     */
    val holding = mutableStateOf(false)
    /** ARMSX1's own pause is set aside for MainUI's save or load. */
    @Volatile private var lifted = false

    /** Runs one emulation session ([run], NativeApp.runVMThreadForSession's) of [path] for MainUI's commands. */
    @JvmStatic
    fun session(path: String?, run: BooleanSupplier): Boolean {
        hasGame = !path.isNullOrEmpty()
        holding.value = false
        lifted = false
        MainUIStateApi.attach(this)
        try {
            return run.asBoolean
        } finally {
            MainUIStateApi.detach(this)
            holding.value = false
        }
    }

    private fun index(slot: Int) = if (slot == MainUIStateApi.RESUME_SLOT) RESUME else slot

    override fun isRunning(): Boolean {
        val lab = NativeApp.psxLabBackend() ?: return false
        val state = MainActivityRuntime.eState.value
        return hasGame && lab.active() && !MainActivityRuntime.isVmStopInProgress() &&
            (state == EmuState.RUNNING || state == EmuState.PAUSED)
    }

    /** Paused (ARMSX1's pause or MainUI's), or under one of ARMSX1's menus. */
    private fun held(): Boolean =
        MainActivityRuntime.eState.value != EmuState.RUNNING || WindowImpl.frontendCovers || TouchControls.editMode.value

    override fun isReady(): Boolean =
        isRunning() && (NativeApp.psxLabBackend()?.frames() ?: 0L) > 0 && (lifted || !held())

    override fun slotCount(): Int = SLOTS

    // The pause menu's pause, sound included.
    override fun pause(): Boolean {
        // (ARMSX1's own pause or menu holds it: kept, MainUI's resume leaves it.)
        if (lifted || (!holding.value && held())) return true
        holding.value = true
        MainActivityRuntime.pauseForOverlay()
        MainUIStateApi.await({ MainActivityRuntime.eState.value == EmuState.PAUSED }, 1000)
        return true
    }

    override fun resume() {
        if (!holding.value) return
        holding.value = false
        if (WindowImpl.overlayVisible.value) {
            // Opened under MainUI's pause, which began with nothing over the game: onPause's, as a
            // screen of MainUI's came in front. Closed as its Resume closes it, resuming the game.
            Handler(Looper.getMainLooper()).post { if (WindowImpl.overlayVisible.value) InGameOverlay.toggle() }
        } else {
            // (Another menu of ARMSX1's own opened since resumes the game itself when it closes.)
            if (WindowImpl.frontendCovers || TouchControls.editMode.value) return
            MainActivityRuntime.resume()
        }
        // Landed before a pause can come after it: the pause would take PAUSED for ARMSX1's own.
        MainUIStateApi.await({ MainActivityRuntime.eState.value != EmuState.PAUSED }, 1000)
    }

    override fun liftOwnPause(): Boolean {
        if (pausedByMainUi || !held()) return false
        lifted = true
        return true
    }

    override fun restoreOwnPause() {
        lifted = false
    }

    override fun save(slot: Int): String {
        val lab = NativeApp.psxLabBackend() ?: throw IllegalStateException("no game is running")
        val before = lab.lastError()
        if (!NativeApp.saveStateToSlot(index(slot))) throw IllegalStateException(problem(before, "ARMSX1 couldn't save the state"))
        return NativeApp.getSwanStatePath(index(slot))
    }

    override fun load(slot: Int) {
        val lab = NativeApp.psxLabBackend() ?: throw IllegalStateException("no game is running")
        val before = lab.lastError()
        if (!NativeApp.loadStateFromSlot(index(slot))) throw IllegalStateException(problem(before, "ARMSX1 couldn't load the state"))
    }

    override fun slotTime(slot: Int): Long = NativeApp.getStateTimeSlot(index(slot))

    /** PSX Lab's reason, when this call gave one ("java.io.IOException: Wait for the disc tray..."). */
    private fun problem(before: String, otherwise: String): String {
        val now = NativeApp.psxLabBackend()?.lastError().orEmpty()
        return if (now.isNotEmpty() && now != before) now.substringAfter(": ") else otherwise
    }
}
