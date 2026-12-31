package com.cnsharp.intellij

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import java.awt.Color
import java.awt.Component
import java.nio.charset.StandardCharsets
import kotlin.Function1

/**
 * Applies and persists a user-chosen custom eye-care color.
 *
 * Preset themes (green/yellow/...) are real installed UI themes switched via
 * LafManager. A custom color has no bundled theme, so instead we build a
 * transient UITheme at runtime for the chrome, tint the editor background
 * directly, and push named colors into UIManager so the welcome screen and
 * every UI surface pick up the tint. The chosen color is persisted and
 * re-applied on every IDE start (see LafThemeHelper.applyPersistedCustomTheme).
 *
 * Shares the file-scope [LOG], [lafClass] and [lafInstance] declared in
 * [EyeCareThemeSwitcher], since both this class and the preset switcher
 * (LafThemeHelper) drive LafManager reflectively.
 */
internal object EyeCareCustomTheme {
    const val CUSTOM_ID = "cnsharp.eyecare.custom"
    private const val CUSTOM_COLOR_KEY = "eyecare.custom.color"
    private const val ACTIVE_CHOICE_KEY = "eyecare.active.choice"
    private const val CHOICE_CUSTOM = "custom"
    private const val CHOICE_PRESET = "preset"
    private const val CHOICE_NONE = "none"

    /** Last custom color the user picked, persisted across restarts and upgrades. */
    fun customColor(): String? = PropertiesComponent.getInstance().getValue(CUSTOM_COLOR_KEY)

    /**
     * Which eye-care choice the user last made: [CHOICE_CUSTOM], [CHOICE_PRESET],
     * or [CHOICE_NONE] after switching to a non-eye-care theme. The custom color
     * itself is never discarded; only [isCustomActive] decides whether startup
     * should re-apply it, so switching to a preset or a dark theme is respected
     * after a restart while the remembered color stays available.
     */
    private fun setActiveChoice(choice: String) =
        PropertiesComponent.getInstance().setValue(ACTIVE_CHOICE_KEY, choice)

    fun markCustomActive() = setActiveChoice(CHOICE_CUSTOM)
    fun markPresetActive() = setActiveChoice(CHOICE_PRESET)
    fun markNoEyeCareActive() = setActiveChoice(CHOICE_NONE)

    fun isCustomActive(): Boolean {
        val pc = PropertiesComponent.getInstance()
        // Legacy installs (before ACTIVE_CHOICE_KEY existed) auto-applied any
        // persisted custom color on startup; keep that behavior on upgrade.
        return when (val choice = pc.getValue(ACTIVE_CHOICE_KEY)) {
            null -> pc.getValue(CUSTOM_COLOR_KEY) != null
            else -> choice == CHOICE_CUSTOM
        }
    }

    /** Format a Color as a `#RRGGBB` string (also used by LafThemeHelper). */
    internal fun toHex(color: Color): String = "#%06X".format(0xFFFFFF and color.rgb)

    /**
     * Applies a user-chosen custom color as the eye-care theme. The color is
     * persisted (PropertiesComponent) and re-applied on every IDE start, so the
     * choice survives a restart instead of falling back to a dark theme. The
     * actual work is dispatched to the EDT because
     * LafManager.setCurrentUIThemeLookAndFeel must run there.
     */
    fun setCustomTheme(colorHex: String): Boolean {
        val color = runCatching { Color.decode(colorHex) }.getOrNull() ?: return false
        PropertiesComponent.getInstance().setValue(CUSTOM_COLOR_KEY, colorHex)
        markCustomActive()
        // An explicit custom-color pick counts as the user's choice: stop the
        // first-run default from re-applying green over it on a later start.
        PropertiesComponent.getInstance().setValue(LafThemeHelper.DEFAULT_APPLIED_KEY, true)
        runOnEdt { applyNow(colorHex, color) }
        return true
    }

    /**
     * Re-entrancy guard. [applyChrome] fires the LaF listener synchronously on the
     * EDT, which calls [reapplyOverrides]; [applyNow] then re-does the same UI
     * work. While we are inside [applyNow] we suppress [reapplyOverrides] and let
     * [applyNow] perform the work exactly once, avoiding doubled work (and the
     * duplicate listener-registration risk inside updateComponentTreeUI).
     */
    @Volatile
    private var applying = false

    /**
     * Applies the color in two layers, because the IntelliJ 2026.2 API has no
     * single call that tints both chrome and editor:
     *  1. Chrome (window/panel backgrounds): a transient UITheme built from the
     *     color and applied via LafManager.setCurrentUIThemeLookAndFeel.
     *  2. Editor background: set directly on the global EditorColorsScheme's
     *     TEXT attribute, then re-published via EditorColorsManager.
     */
    private fun applyNow(colorHex: String, color: Color) {
        applying = true
        try {
            val palette = EyeCarePalette.from(color)
            val chromeOk = runCatching { applyChrome(palette) }
                .onFailure { LOG.warn("EyeCare: chrome apply failed", it) }
                .isSuccess

            val editorOk = runCatching { applyEditorBackground(palette.editor) }
                .onFailure { LOG.warn("EyeCare: editor apply failed", it) }
                .isSuccess

            // Paint the palette onto every eye-care surface — UIManager defaults,
            // the welcome frame, tool-window content, and a delayed pass for lazily
            // built sub-components. The "why" for each layer lives in applyColorToSurfaces.
            applyColorToSurfaces(palette, tintWelcome = true)

            // Re-theme any already-open windows (incl. the welcome frame) so the new
            // colors take effect immediately, not just on the next restart.
            repaintAllWindows()

            LOG.warn("EyeCare: setCustomTheme color=$colorHex chromeOk=$chromeOk editorOk=$editorOk")
        } finally {
            applying = false
        }
    }

    /**
     * Re-entrancy guard for the LaF-listener path. [repaintWindows] (used below)
     * must NOT call SwingUtilities.updateComponentTreeUI, because rebuilding the
     * component tree of the IDE's main frame re-fires lookAndFeelChanged, which
     * re-enters this method and loops forever (pegging the CPU). This guard stops
     * asynchronous re-entry; the `applying` guard covers the applyNow path.
     */
    @Volatile
    private var reapplying = false

    /**
     * Whether an eye-care theme has been active since the plugin installed its
     * LaF listener. Used to tell "the user switched away from an eye-care theme"
     * apart from the IDE restoring a non-eye-care theme during startup (before
     * our persisted custom color has been applied). Only the former may clear
     * the persisted custom color.
     */
    @Volatile
    private var eyeCareActive = false

    /** TEXT background of the editor scheme last tinted by [applyEditorBackground]. */
    @Volatile
    private var tintedEditorColor: Color? = null

    /**
     * Original backgrounds of components tinted by [setBackgroundDeep], held
     * weakly so cleanup can restore them when leaving the eye-care family.
     */
    private val forcedBackgrounds = java.util.WeakHashMap<Component, Color?>()

    /**
     * Push [palette] onto every eye-care surface: UIManager defaults, the
     * welcome frame (when [tintWelcome]), tool-window content, and the delayed
     * second pass that catches lazily-built sub-components. Shared by the
     * custom, preset and re-apply paths so the surface-painting logic lives in
     * one place and can never drift between them.
     */
    internal fun applyColorToSurfaces(palette: EyeCarePalette, tintWelcome: Boolean) {
        applyUiDefaults(palette)
        if (tintWelcome) forceWelcomeFrameBackground(palette.chrome)
        forceToolWindowBackground(palette.chrome)
        scheduleDelayedToolWindowRecolor()
    }

    /** Re-apply or clear our overrides in response to a look-and-feel change. */
    fun reapplyOverrides() {
        if (applying || reapplying) return
        reapplying = true
        try {
            val themeId = LafThemeHelper.currentThemeId()
            if (themeId !in EYECARE_THEME_IDS) {
                // The user switched to a non-eye-care theme (e.g. Islands Dark) via
                // the IDE's theme picker. UIManager.setLookAndFeel only replaces the
                // LaF defaults table; our UIManager.put entries live in the separate
                // user-defaults table and would shadow the new dark theme forever.
                // Remove them and restore components whose backgrounds we forced.
                // Keep the persisted custom color intact so it survives upgrades
                // and theme trips; only record that the user's last choice was
                // non-eye-care so startup doesn't hijack it.
                if (eyeCareActive) {
                    eyeCareActive = false
                    markNoEyeCareActive()
                    PropertiesComponent.getInstance().setValue(LafThemeHelper.DEFAULT_APPLIED_KEY, true)
                }
                clearOverrides()
                repaintWindows()
                return
            }
            eyeCareActive = true
            val custom = customColor()
            if (themeId == CUSTOM_ID && custom != null) {
                // Tool-window content caches its background (see forceWelcomeFrameBackground);
                // re-force it so a custom-color change recolors the Project window too.
                val cc = runCatching { Color.decode(custom) }.getOrNull()
                if (cc != null) {
                    applyColorToSurfaces(EyeCarePalette.from(cc), tintWelcome = true)
                }
            } else {
                // A preset eye-care theme tints the editor via its bundled scheme, but
                // the commit-message field reads the UI-theme-bound scheme and may miss
                // the tint after a restart — re-apply it on every LaF change.
                LafThemeHelper.reapplyPresetEditorTint()
                // Re-publish the palette while an eye-care theme is active. A prior
                // CUSTOM theme left a manual `UIManager.put` of all keys that the
                // preset's theme.json may not overwrite, so sub-panels inside tool
                // windows would otherwise keep the old custom color. Resolve the
                // color through currentColor() (not currentThemeId()) because the
                // listener can fire before LafManager publishes the new id.
                applyColorToSurfaces(currentPalette(), tintWelcome = false)
            }
            // Repaint only (no updateComponentTreeUI): running updateComponentTreeUI
            // from inside a LafManagerListener re-triggers lookAndFeelChanged and
            // loops forever. A plain repaint is enough for our UIManager.put /
            // direct-background overrides; the transient/preset theme already
            // rebuilt the component UIs during the LaF change itself.
            repaintWindows()
        } finally {
            reapplying = false
        }
    }

    /** Which palette shade a UI key maps to; [Shade.colorName] is its JSON color reference. */
    private enum class Shade(val colorName: String) {
        EDITOR("editorBackground"),
        CHROME("basicBackground"),
        STRONG("chromeStrongBackground"),
    }

    /** Lighter, editor-like surfaces (inputs and the active editor tab). */
    private val EDITOR_KEYS = listOf(
        "TextField.background",
        "TextArea.background",
        "EditorPane.background",
        "ComboBox.background",
        "SearchField.background",
        "SearchEverywhere.SearchField.background",
        "EditorTabs.underlinedTabBackground",
        "EditorTabs.selectedBackground",
        "DefaultTabs.underlinedTabBackground",
    )

    /** Main chrome surfaces: toolbars, sidebars, tabs, menus, tool windows. */
    private val CHROME_KEYS = listOf(
        // Welcome screen
        "WelcomeScreen.background",
        "WelcomeScreen.captionBackground",
        "WelcomeScreen.headerBackground",
        "WelcomeScreen.footerBackground",
        // Core containers
        "Panel.background",
        "Window.background",
        // Toolbar / action bar (New UI)
        "ActionToolbar.background",
        "ToolBar.background",
        "Toolbar.background",
        "ActionToolbar.transparentPlaceholderBackground",
        // Navigation breadcrumb bar (file-path bar below the top toolbar)
        "NavBar.background",
        // Buttons (New UI uses gradient start/end)
        "Button.background",
        "Button.startBackground",
        "Button.endBackground",
        "Button.default.startBackground",
        "Button.default.endBackground",
        // Data views — only the row/background is tinted on purpose. The
        // *selectionBackground keys must NOT be forced to an opaque color:
        // that makes the selected row indistinguishable from an unselected
        // one (it equals the row background) and is the same class of bug as
        // the per-item menu keys above. Keep the IDE's selection color.
        "Tree.background",
        "Table.background",
        "List.background",
        // Scroll containers — tint the viewport so the empty area below a
        // short list/tree does not show a white gap against the tinted panel.
        "ScrollPane.background",
        "Viewport.background",
        // Tabs & panels
        "TabbedPane.background",
        "EditorTabs.background",
        "DefaultTabs.background",
        "SplitPane.background",
        // Panel headers / title panes (e.g. "Changes", "Amend last commit" bars)
        "PanelHeader.background",
        "Component.header.background",
        // Tool window content area (Project/Terminal/Build panel body)
        "ToolWindow.background",
        "SidePanel.background",
        // Tool window header (the title bar strip of Project / Build / Git panels)
        "ToolWindow.headerBackground",
        "ToolWindow.Header.background",
        "ToolWindow.Header.inactiveBackground",
        // Labels & form controls — covers notification item text areas,
        // settings labels, checkboxes/radio-buttons inside tool windows.
        "Label.background",
        "RadioButton.background",
        "CheckBox.background",
        "ToggleButton.background",
        // Progress / slider / spinner bars inside tool windows
        "ProgressBar.background",
        "Slider.background",
        "Spinner.background",
        // Popups & menus — tint the *background* keys so the whole context menu
        // (leaf rows AND submenu rows) is one uniform eye-care color. These keys
        // live in the theme JSON only (see buildJson / eyecare_*.theme.json) and
        // are deliberately SKIPPED by the runtime UIManager.put layer below:
        // hand-putting menu backgrounds into UIManager is what previously broke
        // IntelliJ's New-UI armed/unarmed repaint (stuck highlight / "拖影").
        // The *selectionBackground / hoverBackground keys are intentionally NOT
        // touched — keeping the IDE's own highlight gives visible contrast
        // against the tinted rows instead of an indistinguishable "stuck" row.
        "PopupMenu.background",
        "Menu.background",
        "MenuBar.background",
        "MenuItem.background",
        // Named color read by PopupListElementRenderer.getBackground() — this is
        // the authoritative background for every row of a context/action popup.
        // Without it, submenu rows (which paint themselves with Popup.background
        // rather than inheriting List.background) stay the IDE's default white
        // while leaf rows are tinted — the patchy "杂色" menu.
        "Popup.background",
        "Popup.Header.activeBackground",
        "Popup.Header.inactiveBackground",
        // Scrollbar & tooltips
        "ScrollBar.background",
        "ToolTip.background",
    )

    /**
     * Deeper chrome: the four-side IDE dock (top main toolbar, left/right tool
     * window stripes, bottom status bar and the surrounding main window).
     * These are the keys the New UI "islands" gradient watches; all of them must
     * be tinted, otherwise the un-set stripe falls back to the default gray and
     * leaves an untinted band around the editor.
     */
    private val STRONG_KEYS = listOf(
        "MainWindow.background",
        "TitlePane.background",
        "TitlePane.inactiveBackground",
        "StatusBar.background",
        "MainToolbar.background",
        "MainToolbar.inactiveBackground",
        "MainToolbar.Icon.background",
        "MainToolbar.Dropdown.background",
        "ToolWindow.Stripe.background",
    )

    /** Single source of truth shared by the transient UITheme JSON and UIManager.put. */
    private val UI_KEYS: Map<String, Shade> =
        EDITOR_KEYS.associateWith { Shade.EDITOR } +
            CHROME_KEYS.associateWith { Shade.CHROME } +
            STRONG_KEYS.associateWith { Shade.STRONG }

    /**
     * Re-force the tool-window background shortly after a theme switch. Some
     * sub-components (notification items, git-log rows, commit buttons…) are
     * built lazily — after the immediate force pass and even after
     * updateComponentTreeUI — so a second pass ~300 ms later catches them. Used
     * for already-visible tool windows (toolWindowShown won't re-fire for them),
     * e.g. the preset → custom → preset round-trip.
     */
    internal fun scheduleDelayedToolWindowRecolor() {
        try {
            javax.swing.Timer(300) {
                // Re-resolve the palette at fire time: rapid theme switches (or
                // startup default-green followed by a persisted custom color)
                // schedule overlapping timers, and the last active theme must win.
                if (!applying && !reapplying && LafThemeHelper.currentThemeId() in EYECARE_THEME_IDS) {
                    forceToolWindowBackground(currentPalette().chrome)
                }
            }.apply { isRepeats = false; start() }
        } catch (_: Throwable) {
        }
    }

    /**
     * Menu background keys are owned exclusively by the theme JSON layer
     * (buildJson / eyecare_*.theme.json), which registers them as UIResource
     * colors that IntelliJ's LaF swaps cleanly on theme change. Putting a plain
     * java.awt.Color for these keys directly into UIManager at runtime is what
     * causes both the New-UI repaint glitch (stuck highlight / "拖影") and the
     * stale-color round-trip leak, so they are deliberately excluded here.
     */
    private val MENU_BG_KEYS = setOf(
        "PopupMenu.background",
        "Menu.background",
        "MenuBar.background",
        "MenuItem.background",
        "Popup.background",
    )

    /** Named colors referenced by both the preset theme.json and the custom theme. */
    private val NAMED_COLOR_KEYS = listOf(
        "basicBackground",
        "editorBackground",
        "chromeStrongBackground",
    )

    /** Every UIManager key we set explicitly, so we can remove them on theme exit. */
    private val OVERRIDDEN_UI_KEYS = (UI_KEYS.keys - MENU_BG_KEYS) + NAMED_COLOR_KEYS

    /**
     * Push our colors directly into UIManager. JBColor.namedColor (used by the
     * welcome screen via WelcomeScreenUIManager.getMainBackground) resolves
     * named colors through `UIManager.getColor`, which a transient runtime
     * UITheme applied via setCurrentUIThemeLookAndFeel does NOT reliably
     * publish — so we set them explicitly. This is what actually tints the
     * welcome screen instead of letting it fall back to the dark default.
     * Menu background keys are skipped (see [MENU_BG_KEYS]) — they are owned by
     * the theme JSON layer as UIResource colors.
     *
     * Values are wrapped in [javax.swing.plaf.ColorUIResource] so the platform's
     * normal UI update can replace them, and [clearUiDefaults] removes them all
     * when switching to a non-eye-care theme.
     */
    internal fun applyUiDefaults(palette: EyeCarePalette) {
        try {
            eyeCareActive = true
            val shadeColors = mapOf(
                Shade.EDITOR to palette.editor,
                Shade.CHROME to palette.chrome,
                Shade.STRONG to palette.chromeStrong,
            )
            UI_KEYS.filterNot { it.key in MENU_BG_KEYS }.forEach { (key, shade) ->
                javax.swing.UIManager.put(key, javax.swing.plaf.ColorUIResource(shadeColors[shade]))
            }
            // Named colors are referenced by both the preset theme.json and our
            // transient custom theme. After a custom -> preset round-trip they are
            // not always re-published by IntelliJ, so panels that resolve them
            // directly would keep the stale custom colors. Force them too.
            val namedShades = mapOf(
                "basicBackground" to palette.chrome,
                "editorBackground" to palette.editor,
                "chromeStrongBackground" to palette.chromeStrong,
            )
            namedShades.forEach { (key, color) ->
                javax.swing.UIManager.put(key, javax.swing.plaf.ColorUIResource(color))
            }
        } catch (e: Throwable) {
            LOG.warn("EyeCare: applyUiDefaults failed", e)
        }
    }

    /**
     * Undo every runtime override when leaving the eye-care family (e.g.
     * switching to Islands Dark). UIManager.put writes into UIManager's
     * user-override table (MultiUIDefaults), which UIManager.setLookAndFeel
     * does NOT clear — without removing our keys here, the eye-care tint
     * shadows the new theme's own defaults. `put(key, null)` removes the entry
     * from that override table only (and fires the property change), leaving
     * the new LaF's defaults intact — unlike getDefaults().remove(key), which
     * would also delete the new theme's entry from lookAndFeelDefaults.
     */
    internal fun clearOverrides() {
        clearUiDefaults()
        clearForcedBackgrounds()
        clearEditorBackground()
    }

    /**
     * Restore the editor color scheme when leaving the eye-care family. The
     * IDE's theme picker does not always install the new theme's editor scheme
     * (LafManager.setCurrentUIThemeLookAndFeel passes updateEditorScheme=false),
     * so our TEXT tint from [applyEditorBackground] would otherwise keep the
     * editor light green under Islands Dark. Switch to the scheme belonging to
     * the current UI theme, but only if the global scheme still carries our tint
     * — never clobber a scheme the IDE or user already replaced.
     */
    internal fun clearEditorBackground() {
        val tint = tintedEditorColor ?: return
        try {
            val ecmClass = Class.forName("com.intellij.openapi.editor.colors.EditorColorsManager")
            val ecm = ecmClass.getMethod("getInstance").invoke(null)
            val schemeClass = Class.forName("com.intellij.openapi.editor.colors.EditorColorsScheme")
            val takClass = Class.forName("com.intellij.openapi.editor.colors.TextAttributesKey")
            val taClass = Class.forName("com.intellij.openapi.editor.markup.TextAttributes")
            val textKey = Class.forName("com.intellij.openapi.editor.HighlighterColors").getField("TEXT").get(null)

            val global = ecmClass.getMethod("getGlobalScheme").invoke(ecm)
            val attrs = schemeClass.getMethod("getAttributes", takClass).invoke(global, textKey)
            val bg = attrs?.let { taClass.getMethod("getBackgroundColor").invoke(it) as? Color }
            if (bg != tint) return

            val base = ecmClass.getMethod("getSchemeForCurrentUITheme").invoke(ecm) ?: return
            // Use the platform's LaF-aware scheme switch when available (same
            // call UIThemeLookAndFeelInfoImpl.installEditorScheme makes); it
            // also refreshes PSI caches. Fall back to setGlobalScheme on older IDEs.
            val setOnLaf = ecm.javaClass.methods.firstOrNull {
                it.name == "setCurrentSchemeOnLafChange" && it.parameterCount == 1
            }
            if (setOnLaf != null) {
                setOnLaf.invoke(ecm, base)
            } else {
                ecmClass.getMethod("setGlobalScheme", schemeClass).invoke(ecm, base)
            }
            LOG.warn("EyeCare: editor background restored to ${schemeClass.getMethod("getName").invoke(base)}")
        } catch (e: Throwable) {
            LOG.warn("EyeCare: clearEditorBackground failed", e)
        } finally {
            tintedEditorColor = null
        }
    }

    private fun clearUiDefaults() {
        try {
            OVERRIDDEN_UI_KEYS.forEach { javax.swing.UIManager.put(it, null) }
        } catch (e: Throwable) {
            LOG.warn("EyeCare: clearUiDefaults failed", e)
        }
    }

    private fun clearForcedBackgrounds() {
        try {
            // Read the active theme's panel background AFTER clearUiDefaults(), so
            // components whose original background was a theme UIResource get the
            // new theme's color immediately rather than a stale eye-care UIResource
            // (Swing's updateUI would replace UIResource backgrounds too).
            val fallback = javax.swing.UIManager.getColor("Panel.background")
            val iter = forcedBackgrounds.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                try {
                    val original = entry.value
                    entry.key.background = if (original is javax.swing.plaf.UIResource && fallback != null) {
                        fallback
                    } else {
                        original
                    }
                } catch (_: Throwable) {
                }
                iter.remove()
            }
        } catch (e: Throwable) {
            LOG.warn("EyeCare: clearForcedBackgrounds failed", e)
        }
    }

    /**
     * The welcome frame captures WelcomeScreen.background as a fixed Color at
     * construction time, so a repaint() cannot re-read UIManager. Walk every open
     * window, find the welcome frame, and force its (and its children's)
     * background to our color. This is what makes the welcome screen actually
     * change color when it was built before our UIManager.put took effect.
     */
    fun forceWelcomeFrameBackground(color: Color) {
        try {
            for (w in java.awt.Window.getWindows()) {
                if (w.javaClass.name.contains("Welcome", ignoreCase = true) ||
                    w.javaClass.name.contains("FlatWelcome", ignoreCase = true)
                ) {
                    setBackgroundDeep(w, color)
                }
            }
        } catch (e: Throwable) {
            LOG.warn("EyeCare: forceWelcomeFrameBackground failed", e)
        }
    }

    private fun setBackgroundDeep(comp: java.awt.Component, c: Color) {
        try {
            // Remember the pre-eye-care background once so clearForcedBackgrounds
            // can restore it; a UIResource lets Swing's updateUI reset it too.
            if (!forcedBackgrounds.containsKey(comp)) forcedBackgrounds[comp] = comp.background
            comp.background = javax.swing.plaf.ColorUIResource(c)
        } catch (_: Throwable) {
        }
        if (comp is java.awt.Container) {
            for (child in comp.components) setBackgroundDeep(child, c)
        }
    }

    /**
     * The Project (and other) tool-window content panels capture their background
     * at construction the same way the welcome frame does (see
     * [forceWelcomeFrameBackground]): a repaint()/updateComponentTreeUI() does NOT
     * re-read UIManager for an already-built panel, so after a theme switch the
     * Project window keeps the OLD eye-care color until it is rebuilt — which is
     * why "switch theme → sidebar/Project window doesn't change color". Walk every
     * open project's tool windows and force their (and their children's) background
     * to [targetColor].
     *
     * Prefer passing the explicit target color (the caller always knows it — the
     * custom color, or the preset's chrome shade). That removes any reliance
     * on UIManager holding the correct value at call time, which matters for the
     * custom -> preset transition: the custom path's manual `UIManager.put` of the
     * tool-window keys is not reliably overwritten by the preset's theme.json, so
     * reading from UIManager there would repaint with the stale custom color. The
     * preset path also re-publishes the tool-window keys into UIManager separately
     * (see [reapplyOverrides]) so panels rebuilt by updateComponentTreeUI read right.
     * When [targetColor] is null we fall back to UIManager.getColor, preserving the
     * old behaviour for any caller that does not know the color.
     */
    fun forceToolWindowBackground(targetColor: Color? = null) {
        try {
            val c = targetColor ?: javax.swing.UIManager.getColor("ToolWindow.background") ?: return
            for (project in ProjectManager.getInstance().openProjects) {
                try {
                    val twm = ToolWindowManager.getInstance(project)
                    for (id in twm.toolWindowIds) {
                        val tw: ToolWindow = twm.getToolWindow(id) ?: continue
                        val comp = tw.component ?: continue
                        setBackgroundDeep(comp, c)
                    }
                } catch (e: Throwable) {
                    LOG.warn("EyeCare: forceToolWindowBackground failed for project ${project.name}", e)
                }
            }
        } catch (e: Throwable) {
            LOG.warn("EyeCare: forceToolWindowBackground failed", e)
        }
    }

    /** Recolor a single tool window's content (used when it becomes visible, to
     *  catch lazily-built panels such as Database/Notifications that are not
     *  present at theme-switch time and so are skipped by the bulk call above). */
    fun forceToolWindowBackground(tw: ToolWindow, targetColor: Color? = null) {
        try {
            val c = targetColor ?: javax.swing.UIManager.getColor("ToolWindow.background") ?: return
            val comp = tw.component ?: return
            setBackgroundDeep(comp, c)
        } catch (_: Throwable) {
        }
    }

    /** Repaint every open window so a freshly applied theme (incl. the welcome
     *  screen) re-reads UI defaults immediately. Best-effort; never throws.
     *  NOTE: this calls SwingUtilities.updateComponentTreeUI and MUST NOT be used
     *  from the LafManagerListener (reapplyOverrides) — it re-fires
     *  lookAndFeelChanged and loops forever. It is only for the explicit,
     *  one-shot apply paths (applyNow / applyEyeCareTheme), guarded by [applying]. */
    fun repaintAllWindows() {
        try {
            val doRepaint = {
                for (w in java.awt.Window.getWindows()) {
                    try {
                        javax.swing.SwingUtilities.updateComponentTreeUI(w)
                        w.repaint()
                    } catch (e: Throwable) {
                        LOG.warn("EyeCare: repaintAllWindows failed for ${w.javaClass.simpleName}", e)
                    }
                }
            }
            runOnEdt(doRepaint)
        } catch (e: Throwable) {
            LOG.warn("EyeCare: repaintAllWindows scheduling failed", e)
        }
    }

    /**
     * Repaint every open window WITHOUT rebuilding component UIs. Safe to call
     * from the LaF-change listener: it does not re-fire lookAndFeelChanged, so it
     * cannot loop. Used by [reapplyOverrides].
     */
    private fun repaintWindows() {
        try {
            val doRepaint = {
                try {
                    for (w in java.awt.Window.getWindows()) w.repaint()
                } catch (e: Throwable) {
                    LOG.warn("EyeCare: repaintWindows failed", e)
                }
            }
            runOnEdt(doRepaint)
        } catch (e: Throwable) {
            LOG.warn("EyeCare: repaintWindows scheduling failed", e)
        }
    }

    /** Window/panel tint via a transient UITheme (editor handled separately). */
    private fun applyChrome(palette: EyeCarePalette) {
        val loader = EyeCareCustomTheme::class.java.classLoader
        val uiThemeClass = Class.forName("com.intellij.ide.ui.UITheme")
        val companion = uiThemeClass.getField("Companion").get(null)
        val load = companion.javaClass.getMethod(
            "loadFromJsonWithParent",
            ByteArray::class.java, String::class.java, ClassLoader::class.java, Function1::class.java,
        )
        // The 4th arg is the parent resolver. On 2026.2 its signature is
        // `Function1<String, String>`: given the JSON "parent" name it must
        // RETURN that parent theme's JSON (as a String) so IntelliJ can merge
        // it in. Returning null (the previous behaviour) meant the parent was
        // never loaded, so every color we don't override — Panel.background,
        // the welcome-screen main panel, text colors, borders — had no inherited
        // value and IntelliJ painted it BLACK. That is what made the welcome
        // page black. So we resolve "IntelliJ Light" to its real JSON here.
        val parentResolver: Function1<String, Any?> = { parentName ->
            try {
                val mgr = Class.forName("com.intellij.ide.ui.laf.UiThemeProviderListManager")
                    .getMethod("getInstance").invoke(null)
                val mgrClass = mgr.javaClass
                val getThemeJson = mgrClass.getMethod("getThemeJson", String::class.java)
                // getThemeJson looks up by theme *id*; "IntelliJ Light" is the
                // display name, so map it through findThemeByName -> getId first.
                // 2025.3+ renamed UIThemeLookAndFeelInfo.getID() to getId(), so
                // probe both to keep parent resolution working across IDE builds.
                var bytes = getThemeJson.invoke(mgr, parentName) as? ByteArray
                if (bytes == null) {
                    val info = mgrClass.getMethod("findThemeByName", String::class.java)
                        .invoke(mgr, parentName)
                        ?: mgrClass.getMethod("findThemeById", String::class.java)
                            .invoke(mgr, parentName)
                    val id = info?.javaClass?.methods?.firstOrNull {
                        (it.name == "getId" || it.name == "getID") && it.parameterCount == 0
                    }?.invoke(info) as? String
                    if (id != null) bytes = getThemeJson.invoke(mgr, id) as? ByteArray
                }
                bytes?.toString(StandardCharsets.UTF_8)
            } catch (e: Throwable) {
                LOG.warn("EyeCare: parent theme '$parentName' resolve failed", e)
                null
            }
        }

        // Build against "IntelliJ Light" so every named color we don't override
        // inherits a sane LIGHT default (Panel.background, the welcome-screen
        // main panel, text colors, borders, ...). Without a resolved parent
        // these fall back to black — that is what made the welcome page black.
        // The explicit WelcomeScreen.* keys keep the welcome-screen chrome in
        // our chosen color even if the parent somehow can't be resolved.
        val json = buildJson(palette).toByteArray(StandardCharsets.UTF_8)
        val theme = try {
            load.invoke(companion, json, CUSTOM_ID, loader, parentResolver)
        } catch (e: Throwable) {
            // Parent ("IntelliJ Light") may be unavailable on some IDE builds;
            // retry without a parent. The explicit WelcomeScreen.* keys in the
            // JSON still prevent a black welcome screen.
            LOG.warn("EyeCare: themed load with parent failed, retrying without parent", e)
            val json2 = buildJson(palette, withParent = false, withWildcard = true).toByteArray(StandardCharsets.UTF_8)
            load.invoke(companion, json2, CUSTOM_ID, loader, parentResolver)
        } ?: throw IllegalStateException("loadFromJsonWithParent returned null")
        uiThemeClass.getMethod("setProviderClassLoader", ClassLoader::class.java).invoke(theme, loader)

        val infoClass = Class.forName("com.intellij.ide.ui.laf.UIThemeLookAndFeelInfo")
        val implClass = Class.forName("com.intellij.ide.ui.laf.UIThemeLookAndFeelInfoImpl")
        val info = implClass.getConstructor(uiThemeClass).newInstance(theme)
        lafClass.getMethod("setCurrentUIThemeLookAndFeel", infoClass).invoke(lafInstance, info)
    }

    /**
     * Editor background tint. In 2026.2 the editor background lives on the
     * scheme's TEXT attribute (not a UITheme color), so we set it directly on
     * the global scheme and re-publish it. This is the same attribute the
     * bundled eyecare_*.xml schemes set, just applied programmatically.
     *
     * Why we clone `getSchemeForCurrentUITheme()` instead of the current global
     * scheme: `CommitMessage` only uses the global scheme when panel darkness ==
     * editor darkness; otherwise it falls back to `getSchemeForCurrentUITheme()`
     * (which has NO tint -> white commit box). `EditorColorsManager.isDarkEditor()`
     * reads the scheme's `getDefaultBackground()`. Our earlier code edited the
     * *current* global scheme, whose defaultBackground was still the (often dark)
     * base theme's, so darkness mismatched and the commit box fell back to white.
     * Cloning `getSchemeForCurrentUITheme()` (which follows our light transient/
     * UI theme, hence a LIGHT defaultBackground) makes isDarkEditor() == false,
     * matching the light panel, so the commit editor uses the (tinted) global
     * scheme. Cloning also guarantees setGlobalScheme is treated as a real change.
     *
     * Shared by both the custom theme and the preset themes (so surfaces that
     * read the editor scheme — including the commit-message field — get the
     * eye-care color). Must run on the EDT.
     */
    fun applyEditorBackground(color: Color) {
        try {
            val ecmClass = Class.forName("com.intellij.openapi.editor.colors.EditorColorsManager")
            val ecm = ecmClass.getMethod("getInstance").invoke(null)

            val schemeClass = Class.forName("com.intellij.openapi.editor.colors.EditorColorsScheme")
            val takClass = Class.forName("com.intellij.openapi.editor.colors.TextAttributesKey")
            val taClass = Class.forName("com.intellij.openapi.editor.markup.TextAttributes")
            val textKey = Class.forName("com.intellij.openapi.editor.HighlighterColors").getField("TEXT").get(null)

            // Idempotency: skip setGlobalScheme when the global scheme's TEXT background
            // is already the target color. setGlobalScheme fires EditorColorsListener;
            // LafManagerImpl can react by scheduling an async lookAndFeelChanged, which
            // arrives after the reapplying finally-block resets the flag and re-enters
            // reapplyOverrides indefinitely. Returning early when nothing changed breaks
            // that async feedback loop at zero cost.
            runCatching {
                val global = ecmClass.getMethod("getGlobalScheme").invoke(ecm)
                val attrs = schemeClass.getMethod("getAttributes", takClass).invoke(global, textKey)
                if (attrs != null && taClass.getMethod("getBackgroundColor").invoke(attrs) == color) {
                    tintedEditorColor = color
                    return
                }
            }

            // A light base to clone: prefer the scheme bound to the current UI theme
            // (light for us); fall back to the global scheme, then to IntelliJ Light.
            val baseScheme: Any? = runCatching {
                ecmClass.getMethod("getSchemeForCurrentUITheme").invoke(ecm)
            }.getOrNull() ?: runCatching {
                ecmClass.getMethod("getGlobalScheme").invoke(ecm)
            }.getOrNull() ?: runCatching {
                ecmClass.getMethod("getScheme", String::class.java).invoke(ecm, "IntelliJ Light")
            }.getOrNull()

            val source = baseScheme ?: return
            // Object.clone() is protected, so source.javaClass.getMethod("clone")
            // can't find it and would silently fall back to the original scheme —
            // making setGlobalScheme a no-op (no change-event dispatch). Walk the
            // public-method chain (declared + inherited) to locate the scheme's
            // public clone() override instead.
            val cloneMethod = generateSequence<Class<*>>(source.javaClass) { it.superclass }
                .flatMap { it.methods.asSequence() }
                .firstOrNull { it.name == "clone" && it.parameterCount == 0 }
                ?: throw IllegalStateException("EditorColorsScheme has no public clone()")
            cloneMethod.isAccessible = true
            val cloned = schemeClass.cast(cloneMethod.invoke(source))

            val cur = schemeClass.getMethod("getAttributes", takClass).invoke(cloned, textKey)
            val attrs = taClass.getConstructor().newInstance()
            taClass.getMethod("setBackgroundColor", Color::class.java).invoke(attrs, color)
            if (cur != null) {
                taClass.getMethod("setForegroundColor", Color::class.java)
                    .invoke(attrs, taClass.getMethod("getForegroundColor").invoke(cur))
                taClass.getMethod("setFontType", Int::class.java)
                    .invoke(attrs, taClass.getMethod("getFontType").invoke(cur))
            }
            schemeClass.getMethod("setAttributes", takClass, taClass).invoke(cloned, textKey, attrs)
            // Pass the INTERFACE class (EditorColorsScheme), not the impl class — getMethod
            // matches declared parameter types exactly, so the impl class would never match.
            ecmClass.getMethod("setGlobalScheme", schemeClass).invoke(ecm, cloned)
            tintedEditorColor = color

            val bg = schemeClass.getMethod("getDefaultBackground").invoke(cloned)
            LOG.warn("EyeCare: editor background set to $color (defaultBackground now $bg)")
        } catch (e: Throwable) {
            LOG.warn("EyeCare: applyEditorBackground failed", e)
        }
    }

    private fun buildJson(palette: EyeCarePalette, withParent: Boolean = true, withWildcard: Boolean = false): String {
        // Parent the transient theme on "IntelliJ Light" so every named color
        // we don't override inherits a sane LIGHT default (this is what keeps
        // the welcome page and other chrome from falling back to black). The
        // withParent=false form is only used as a load fallback.
        val parentLine = if (withParent) "\"parent\": \"IntelliJ Light\",\n" else ""
        // No "id" in the JSON: IntelliJ derives the theme id from the `name`
        // argument passed to loadFromJsonWithParent (here CUSTOM_ID).
        // Chrome only — the editor background is set via applyEditorBackground.
        // Derive the UI color map from UI_KEYS so the transient UITheme JSON
        // and the direct UIManager.put layer can never drift apart.
        //
        // Menu *background* keys (PopupMenu/Menu/MenuBar/MenuItem.background) are
        // included here so the whole context menu is one uniform tint. They are
        // emitted as UIResource colors by the theme loader (cleanly swapped on a
        // theme change), NOT hand-put into UIManager — applyUiDefaults skips them
        // (see MENU_BG_KEYS). We deliberately do NOT set any selection/hover key:
        // keeping the IDE's own highlight gives visible contrast against the
        // tinted rows. The old "杂色"/"拖影" glitch came from forcing an opaque
        // color onto the per-item selection/hover keys (and from a "*" wildcard),
        // not from tinting the menu background itself.
        //
        // No "*" wildcard in the normal path: it would set backgrounds on
        // ActionMenuItem/CheckboxMenuItem and every other surface, re-creating
        // that glitch. Keys not in UI_KEYS inherit from the "IntelliJ Light"
        // parent. withWildcard=true is only the no-parent fallback (Linux/GTK),
        // where a plain background is preferable to falling back to black.
        val uiLines = UI_KEYS.map { (key, shade) ->
            "\"${jsonString(key)}\": \"${shade.colorName}\""
        }
        val wildcardLine = if (withWildcard) "\"*\": { \"background\": \"basicBackground\" },\n            " else ""
        return """
        {
          "name": "${jsonString(EyeCareBundle.message("custom.theme.name"))}",
          "dark": false,
          "author": "cnsharp",
          $parentLine
          "colors": {
            "basicBackground": "${toHex(palette.chrome)}",
            "editorBackground": "${toHex(palette.editor)}",
            "chromeStrongBackground": "${toHex(palette.chromeStrong)}",
            "link.foreground": "#0055B3"
          },
          "ui": {
            $wildcardLine${uiLines.joinToString(",\n            ")}
          }
        }
        """.trimIndent()
    }

    /** Escape a string for safe interpolation into a JSON string literal. */
    private fun jsonString(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")
}
