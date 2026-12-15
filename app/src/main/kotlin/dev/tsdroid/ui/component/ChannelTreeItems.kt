package dev.tsdroid.ui.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.tslib.Channel
import dev.tslib.ChannelTree as JChannelTree

/**
 * One channel of a tree list: how deep it sits, and whether it has children
 * that can be folded away.
 */
internal data class ChannelRow(
    val channel: Channel,
    val depth: Int,
    val expandable: Boolean,
)

/**
 * The rows to show for [channels], in tree order, with the subtrees of the
 * parents in [collapsed] left out.
 *
 * The one tree walk both the main channel list and the floating window use:
 * sibling order follows the server's `order` chain (see [JChannelTree]), a
 * parent row stays visible when it is collapsed, and its children do not.
 */
internal fun channelRows(channels: List<Channel>, collapsed: Set<Long>): List<ChannelRow> {
    if (channels.isEmpty()) return emptyList()
    val tree = JChannelTree.fromChannels(channels.toTypedArray())
    val present = HashSet<Long>(channels.size)
    for (channel in channels) present.add(channel.id)
    // Roots, plus the channels whose parent is not in the list: a roster
    // filtered by permissions must not make a channel disappear entirely
    val roots = ArrayList<Channel>()
    tree.roots?.forEach { if (it != null) roots.add(it) }
    for (channel in channels) {
        if (channel.parentId != 0L && channel.parentId !in present) roots.add(channel)
    }
    val rows = ArrayList<ChannelRow>(channels.size)
    fun addRow(channel: Channel, depth: Int) {
        val children = tree.getChildren(channel.id)?.filterNotNull().orEmpty()
        rows.add(ChannelRow(channel, depth, children.isNotEmpty()))
        // A collapsed parent keeps its own row and hides everything below it
        if (children.isNotEmpty() && channel.id !in collapsed) {
            for (child in children) addRow(child, depth + 1)
        }
    }
    for (root in roots) addRow(root, 0)
    tree.close()
    return rows
}

/**
 * [collapsed] with the folded parents of [channelId] opened, so that the
 * channel's own row — and whatever is drawn on it — can be on screen.
 */
internal fun expandedAncestors(channels: List<Channel>, collapsed: Set<Long>, channelId: Long): Set<Long> {
    var opened = collapsed
    val byId = channels.associateBy { it.id }
    var parent = byId[channelId]?.parentId ?: return opened
    // Each step removes one id from `opened`, so a parent chain that loops on
    // corrupt data ends here rather than spinning
    while (parent != 0L && parent in opened) {
        opened = opened - parent
        parent = byId[parent]?.parentId ?: break
    }
    return opened
}

/**
 * One line of a channel tree: the fold arrow (only where there is something
 * to fold), the name indented by depth, and [trailing] at the end of the row.
 *
 * The colours are taken from [contentColor] rather than the theme's surface
 * colours: the list is drawn both on the main screen and on the floating
 * window's dark glass, which does not follow the theme.
 *
 * @param collapsing the current state of the fold arrow, for rows that have one
 */
@Composable
internal fun ChannelTreeRow(
    row: ChannelRow,
    collapsing: Boolean,
    onToggle: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentColor: Color = LocalContentColor.current,
    indentPerLevel: Dp = 14.dp,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (row.depth > 0) {
            Spacer(Modifier.width(indentPerLevel * row.depth))
        }
        if (row.expandable) {
            Icon(
                imageVector = if (collapsing) Icons.Default.KeyboardArrowRight else Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                tint = contentColor.copy(alpha = 0.75f),
                modifier = Modifier
                    .size(20.dp)
                    .clickable(onClick = onToggle),
            )
        } else {
            Spacer(Modifier.size(20.dp))
        }
        Text(
            text = row.channel.name,
            style = MaterialTheme.typography.bodyMedium,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(start = 2.dp),
        )
        trailing?.invoke(this)
    }
}
