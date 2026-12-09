package com.rvemu.cli

import com.rvemu.core.Machine
import com.rvemu.core.hw.HwModule
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSlider
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.WindowConstants

/** Desktop window for attached hardware modules: displays (mouse = touch), LEDs, buttons, sliders, keyboard. */
object DeviceWindow {
    fun open(m: Machine, onClose: () -> Unit) = SwingUtilities.invokeLater {
        val frame = JFrame("RV Emu devices")
        frame.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        frame.addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowClosed(e: java.awt.event.WindowEvent?) = onClose()
        })
        val root = JPanel()
        root.layout = BoxLayout(root, BoxLayout.Y_AXIS)
        val refreshers = ArrayList<() -> Unit>()
        for (mod in m.modules) root.add(modulePanel(mod, refreshers))
        frame.contentPane.add(root, BorderLayout.CENTER)

        val keyboards = m.modules.filter { it.keyboard }
        frame.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) { keyCode(e)?.let { c -> keyboards.forEach { it.key(c, true) } } }
            override fun keyReleased(e: KeyEvent) { keyCode(e)?.let { c -> keyboards.forEach { it.key(c, false) } } }
        })
        frame.isFocusable = true
        frame.pack()
        frame.isVisible = true
        frame.requestFocus()
        Timer(33) { refreshers.forEach { it() } }.start()
    }

    private fun keyCode(e: KeyEvent): Int? = when (e.keyCode) {
        KeyEvent.VK_UP -> 0x100; KeyEvent.VK_DOWN -> 0x101; KeyEvent.VK_LEFT -> 0x102; KeyEvent.VK_RIGHT -> 0x103
        KeyEvent.VK_ENTER -> 10; KeyEvent.VK_BACK_SPACE -> 8; KeyEvent.VK_ESCAPE -> 27; KeyEvent.VK_TAB -> 9
        else -> if (e.keyChar != KeyEvent.CHAR_UNDEFINED && e.keyChar.code >= 32) e.keyChar.code else null
    }

    private fun modulePanel(mod: HwModule, refreshers: MutableList<() -> Unit>): JComponent {
        val panel = JPanel()
        panel.layout = BoxLayout(panel, BoxLayout.Y_AXIS)
        val p = mod.placement
        panel.border = BorderFactory.createTitledBorder(
            "${mod.instanceName} (${mod.def.name})" + (p?.let { if (mod.window != null) " @ 0x%x".format(it.base) else "" } ?: "") +
                (p?.irqs?.takeIf { it.isNotEmpty() }?.let { " irq $it" } ?: ""),
        )
        for (d in mod.displays) {
            val scale = if (d.width <= 400) 2 else 1
            val img = BufferedImage(d.width, d.height, BufferedImage.TYPE_INT_ARGB)
            val px = IntArray(d.width * d.height)
            var lastVersion = -1L
            var lastEnabled: Boolean? = null
            val view = object : JComponent() {
                init { preferredSize = Dimension(d.width * scale, d.height * scale) }
                override fun paintComponent(g: Graphics) { g.drawImage(img, 0, 0, d.width * scale, d.height * scale, null) }
            }
            if (d.touch) {
                val ma = object : MouseAdapter() {
                    override fun mousePressed(e: MouseEvent) = mod.touch(d.name, e.x / scale, e.y / scale, true)
                    override fun mouseDragged(e: MouseEvent) =
                        mod.touch(d.name, (e.x / scale).coerceIn(0, d.width - 1), (e.y / scale).coerceIn(0, d.height - 1), true)
                    override fun mouseReleased(e: MouseEvent) =
                        mod.touch(d.name, (e.x / scale).coerceIn(0, d.width - 1), (e.y / scale).coerceIn(0, d.height - 1), false)
                }
                view.addMouseListener(ma); view.addMouseMotionListener(ma)
            }
            refreshers += {
                val en = d.enabled
                if (d.version != lastVersion || en != lastEnabled) {
                    lastVersion = d.version; lastEnabled = en
                    d.render(px)
                    img.setRGB(0, 0, d.width, d.height, px, 0, d.width)
                    view.repaint()
                }
            }
            panel.add(view)
        }
        if (mod.leds.isNotEmpty() || mod.buttons.isNotEmpty()) {
            val row = JPanel(FlowLayout(FlowLayout.LEFT))
            for (l in mod.leds) {
                val lbl = JLabel("● ${l.label}")
                val on = ledColor(l.color)
                refreshers += { lbl.foreground = if (l.value() != 0L) on else Color(0x55, 0x55, 0x55) }
                row.add(lbl)
            }
            for (b in mod.buttons) {
                val btn = JButton(b.label)
                btn.isFocusable = false
                btn.model.addChangeListener {
                    val pressed = btn.model.isPressed
                    if (pressed != b.pressed) mod.button(b.name, pressed)
                }
                row.add(btn)
            }
            panel.add(row)
        }
        for (s in mod.sliders) {
            val row = JPanel(FlowLayout(FlowLayout.LEFT))
            val value = JLabel()
            val sl = JSlider(s.min.toInt(), s.max.toInt(), mod.sliderValue(s.name).toInt())
            sl.isFocusable = false
            sl.addChangeListener { mod.setSlider(s.name, sl.value.toLong()); value.text = sl.value.toString() }
            value.text = sl.value.toString()
            row.add(JLabel(s.label)); row.add(sl); row.add(value)
            panel.add(row)
        }
        if (mod.keyboard) panel.add(JLabel("Keyboard: type while this window has focus"))
        return panel
    }

    fun ledColor(name: String): Color = when (name.lowercase()) {
        "red" -> Color(0xFF, 0x40, 0x40); "yellow" -> Color(0xFF, 0xD0, 0x20); "blue" -> Color(0x40, 0x90, 0xFF)
        "white" -> Color.WHITE; "orange" -> Color(0xFF, 0x90, 0x20)
        else -> if (name.startsWith("#")) Color.decode(name) else Color(0x40, 0xE0, 0x40)
    }
}
