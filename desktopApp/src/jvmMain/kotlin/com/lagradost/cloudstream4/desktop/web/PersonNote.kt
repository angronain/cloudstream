package com.lagradost.cloudstream4.desktop.web

import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Toolkit
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.SwingUtilities

/**
 * Says what the browser window that just opened is for and which site it shows, on Windows and Linux where that window is
 * not the app's own. Closing it or its button means no.
 */
internal class PersonNote(texts: WindowTexts, private val onCancel: () -> Unit) {
    private val address = JLabel(" ")
    private var frame: JFrame? = null

    init {
        SwingUtilities.invokeLater {
            val explanation = JTextArea(texts.explanation).apply {
                isEditable = false
                isOpaque = false
                lineWrap = true
                wrapStyleWord = true
                font = address.font
                columns = 44
            }
            frame = JFrame(texts.title).apply {
                defaultCloseOperation = JFrame.DISPOSE_ON_CLOSE
                contentPane = JPanel(BorderLayout(0, 10)).apply {
                    border = BorderFactory.createEmptyBorder(14, 14, 10, 14)
                    add(explanation, BorderLayout.NORTH)
                    add(address, BorderLayout.CENTER)
                    add(JPanel(FlowLayout(FlowLayout.TRAILING, 0, 0)).apply {
                        add(JButton(texts.cancel).apply { addActionListener { onCancel() } })
                    }, BorderLayout.SOUTH)
                }
                addWindowListener(object : WindowAdapter() {
                    override fun windowClosing(event: WindowEvent) = onCancel()
                })
                pack()
                // Over the browser window, at the top of the screen
                setLocation((Toolkit.getDefaultToolkit().screenSize.width - width) / 2, 40)
                isAlwaysOnTop = true
                isAutoRequestFocus = false
                isVisible = true
            }
        }
    }

    fun setAddress(url: String) = SwingUtilities.invokeLater { address.text = if (url.length > 90) url.take(90) + "…" else url }

    fun close() = SwingUtilities.invokeLater { frame?.dispose() }
}
