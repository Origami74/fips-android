package org.fips.node.service

import org.fips.node.NodeStatus
import org.fips.node.ui.Format

/** What the node's notification says: a title and a line of text. */
object NodeNotice {
    data class Content(val title: String, val text: String)

    fun of(s: NodeStatus): Content = when (s.phase) {
        NodeStatus.Phase.STARTING -> Content(ON, "Starting…")
        NodeStatus.Phase.STOPPING -> Content(ON, "Restarting…")
        // The node stopped while the service still runs, such as after a
        // caught panic: say so, and why.
        NodeStatus.Phase.OFF -> Content(STOPPED, s.error ?: "Open the app to turn it on")
        NodeStatus.Phase.ON -> Content(ON, peers(s))
    }

    /** "3 peers · ping 71 ms", or "Looking for peers". */
    private fun peers(s: NodeStatus): String =
        if (s.linked == 0) {
            "Looking for peers"
        } else {
            buildString {
                append(if (s.linked == 1) "1 peer" else "${s.linked} peers")
                s.bestPeer?.srttMs?.let { append(" · ping ${Format.ms(it)}") }
            }
        }

    const val ON = "FIPS is on"
    const val STOPPED = "FIPS stopped"
}
