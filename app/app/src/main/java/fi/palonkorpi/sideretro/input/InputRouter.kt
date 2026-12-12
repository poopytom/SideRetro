package fi.palonkorpi.sideretro.input

import android.view.KeyEvent
import android.view.Surface
import com.swordfish.libretrodroid.GLRetroView
import fi.palonkorpi.sideretro.emu.GameSystem

/**
 * Walks a key event through all three layers of SPEC.md §2.2 and hands the result to LibretroDroid.
 *
 * Owns the tile inference, so the legend and the keymap always agree about which tile is attached.
 */
class InputRouter(
    private val system: GameSystem,
    private val inference: TileInference,
) {
    /** §8: Labels fixed (default) or positions fixed. Only has an effect in landscape. */
    var positionalFaceButtons: Boolean = false

    /** One of [Surface.ROTATION_0] … [Surface.ROTATION_270], read from the display each time it changes. */
    var displayRotation: Int = Surface.ROTATION_0

    /** Called when a press resolves to [LogicalButton.MENU], or when the tile belief changes. */
    var onMenu: (() -> Unit)? = null
    var onTileChanged: (() -> Unit)? = null

    val tile: Keytile get() = inference.tile

    private val landscape: Boolean
        get() = displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270

    /**
     * Walks a key event down to the logical button it means *right now* — including the rotation
     * transform — without sending anything.
     *
     * SideRetro's own screens navigate with this rather than with raw keycodes. They have to: in
     * landscape the key the player reads as "up" is physically the tile's *left*, so a menu that
     * matched on `KEYCODE_DPAD_UP` would sit there doing nothing while the player pressed the arrow
     * that visibly points up. Reusing this one path is also what keeps a numpad `2` and the Sundial's
     * ring working everywhere, instead of each screen keeping its own half-copy of the keymap.
     */
    fun resolve(event: KeyEvent): LogicalButton? {
        if (event.keyCode in Keymap.neverArrives) return null

        val isFirstDown = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        if (isFirstDown && inference.observe(event.keyCode)) onTileChanged?.invoke()

        val logical = Keymap.resolve(
            keyCode = event.keyCode,
            system = system,
            tile = inference.tile,
            landscape = landscape,
            positionalFaceButtons = positionalFaceButtons,
        ) ?: return null

        return when {
            !landscape -> logical
            // ROTATION_90 is the display rotated to match a device turned counter-clockwise, which
            // is the orientation SPEC.md §3.2 describes: tile on the right, d-pad at the bottom.
            // Reading the real rotation rather than the requested constant keeps Auto mode honest.
            displayRotation == Surface.ROTATION_90 -> Keymap.rotateDirectionCcw(logical)
            else -> Keymap.rotateDirectionCw(logical)
        }
    }

    /**
     * Resolves a press for SideRetro UI, where the tile's printed controls deliberately win over
     * gameplay transforms. This does still observe the key so the legend becomes available while
     * a menu is open.
     */
    fun resolveForMenu(event: KeyEvent): LogicalButton? {
        if (event.keyCode in Keymap.neverArrives) return null

        val isFirstDown = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        if (isFirstDown && inference.observe(event.keyCode)) onTileChanged?.invoke()

        return MenuKeymap.resolve(event.keyCode, inference.tile)
    }

    // ---- SNES shoulder chord -----------------------------------------------------------------
    //
    // The SNES needs A, B, X, Y, L, R, Start and Select: eight buttons, and no tile with a Select
    // key has more than six. Select is the button games almost never need mid-action, so it
    // doubles as a shift: *hold* Select and the left face button is L, the right face button is R.
    // A plain tap of Select still reaches the game, sent on release — the only cost is that Select
    // arrives a few frames late, which no game notices.
    //
    // Chorded presses are remembered by keycode so their release always ends the same shoulder,
    // even if Select was let go first.

    private var selectHeld = false
    private var selectChorded = false
    private val chorded = mutableMapOf<Int, LogicalButton>()

    private fun shoulderFor(button: LogicalButton): LogicalButton? = when (button) {
        LogicalButton.FACE_Y -> LogicalButton.L
        LogicalButton.FACE_A -> LogicalButton.R
        else -> null
    }

    private fun send(retroView: GLRetroView?, action: Int, button: LogicalButton) {
        val pad = button.toRetroPad(system) ?: return
        retroView?.sendKeyEvent(action, pad.androidKeyCode, 0)
    }

    /** @return true if the SNES chord consumed this event. */
    private fun dispatchSnesChord(event: KeyEvent, logical: LogicalButton, retroView: GLRetroView?): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        val up = event.action == KeyEvent.ACTION_UP

        chorded[event.keyCode]?.let { shoulder ->
            if (up) {
                chorded.remove(event.keyCode)
                send(retroView, KeyEvent.ACTION_UP, shoulder)
            }
            return true
        }

        if (logical == LogicalButton.SELECT) {
            if (down && event.repeatCount == 0) {
                selectHeld = true
                selectChorded = false
            } else if (up) {
                selectHeld = false
                if (!selectChorded) {
                    send(retroView, KeyEvent.ACTION_DOWN, LogicalButton.SELECT)
                    retroView?.postDelayed({
                        send(retroView, KeyEvent.ACTION_UP, LogicalButton.SELECT)
                    }, SELECT_TAP_MS)
                }
            }
            return true
        }

        if (selectHeld && down && event.repeatCount == 0) {
            val shoulder = shoulderFor(logical) ?: return false
            selectChorded = true
            chorded[event.keyCode] = shoulder
            send(retroView, KeyEvent.ACTION_DOWN, shoulder)
            return true
        }

        return false
    }

    /**
     * @return true if the event was ours and must not travel further.
     */
    fun dispatch(event: KeyEvent, retroView: GLRetroView?): Boolean {
        val logical = resolve(event) ?: return false

        if (logical == LogicalButton.MENU) {
            // Fire on release so a held key cannot repeat the menu open.
            if (event.action == KeyEvent.ACTION_UP) onMenu?.invoke()
            return true
        }

        if (system.isSnes && dispatchSnesChord(event, logical, retroView)) return true

        val pad = logical.toRetroPad(system) ?: return true
        // port is always 0: `Input::onKeyEvent` indexes a GamePadState[4] unchecked, and this is a
        // single-player device with one tile.
        retroView?.sendKeyEvent(event.action, pad.androidKeyCode, 0)
        return true
    }

    private companion object {
        /** Long enough to span a frame or two, so the core's input poll sees the tap. */
        const val SELECT_TAP_MS = 80L
    }
}
