package com.cnsharp.intellij

import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.ui.JBColor
import com.intellij.util.Consumer
import com.intellij.util.IconUtil
import com.intellij.util.messages.MessageBusConnection
import java.awt.Color
import java.awt.event.MouseEvent
import javax.swing.Icon

/**
 * The button itself: a color chip showing the currently active eye-care theme.
 * Clicking it opens a popup (shared via [buildEyeCarePopup]) listing all
 * eye-care color blocks plus a custom color picker.
 */
class EyeCareStatusBarWidget(private val project: Project) :
    StatusBarWidget, StatusBarWidget.IconPresentation {

    companion object {
        const val ID = "cnsharp.eyecare.switcher.widget"
    }

    private var statusBar: StatusBar? = null
    private var lafConnection: MessageBusConnection? = null

    @Volatile
    private var cachedRgb: Int? = null

    @Volatile
    private var cachedIcon: Icon? = null

    override fun ID(): String = ID

    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

    override fun getTooltipText(): String = EyeCareBundle.message("eye.care.tooltip")

    // Status-bar icons should be 13x13 (the standard slot size); the 16x16 SVG
    // source is scaled down here. Use the IDE's foreground color (Label.foreground)
    // so the eye matches the other status-bar icons in both light and dark themes.
    override fun getIcon(): Icon {
        val rgb = JBColor.foreground().rgb
        val cached = cachedIcon
        if (cached != null && cachedRgb == rgb) return cached
        val base = eyeIcon(Color(rgb))
        val scaled = IconUtil.scale(base, null, 13.0f / base.iconWidth)
        cachedRgb = rgb
        cachedIcon = scaled
        return scaled
    }

    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer { e ->
        buildEyeCarePopup(project) { statusBar?.updateWidget(ID()) }.showUnderneathOf(e.component)
    }

    /** Loads the minimalist eye SVG and recolors it to [color]. */
    private fun eyeIcon(color: Color): Icon =
        IconUtil.colorize(
            IconLoader.getIcon("/icons/eyecare.svg", EyeCareStatusBarWidget::class.java),
            color
        )

    override fun install(statusBar: StatusBar) {
        this.statusBar = statusBar
        // Refresh the widget when switching themes so the icon picks up the new
        // Label.foreground color instead of keeping the previous theme's tint.
        try {
            val app = ApplicationManager.getApplication()
            val connection = app.messageBus.connect(app.getService(EyeCarePluginDisposable::class.java))
            connection.subscribe(LafManagerListener.TOPIC, LafManagerListener { statusBar.updateWidget(ID()) })
            lafConnection = connection
        } catch (e: Throwable) {
            LOG.warn("EyeCare: status bar LaF listener failed", e)
        }
    }

    override fun dispose() {
        lafConnection?.disconnect()
        lafConnection = null
        statusBar = null
    }
}
