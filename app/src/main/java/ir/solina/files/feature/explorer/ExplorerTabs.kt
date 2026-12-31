package ir.solina.files.feature.explorer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ir.solina.files.R

/**
 * Batch A2: tabs bar. One pill per tab, showing the active folder name of
 * the tab; the active tab uses the purple primaryContainer, the rest sit
 * on surfaceContainerHigh like the pane-mode bar. The "+" pill opens a new
 * tab; each pill's close button closes that tab. No reorder: the tab model
 * has no move operation. The row only scrolls horizontally — no animation
 * state lives in the list, per the perf rules. Header redesign fix: the bar
 * is FULL width again (the 80% width hid the chips), chips are 29dp tall
 * (20% shorter than 36dp) and the font stays 10% smaller.
 */
@Composable
fun ExplorerTabsBar(
    tabs: List<ExplorerTab>,
    activeTab: Int,
    canClose: Boolean,
    titleOf: (ExplorerTab) -> String,
    onSelect: (Int) -> Unit,
    onClose: (Int) -> Unit,
    onNewTab: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LazyRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(horizontal = 2.dp),
        ) {
            items(tabs.size, key = { tabs[it].id }) { index ->
                val tab = tabs[index]
                val selected = index == activeTab
                Surface(
                    modifier = Modifier.animateItem(),
                    onClick = { onSelect(index) },
                    shape = RoundedCornerShape(12.dp),
                    color = if (selected) colors.primaryContainer else colors.surfaceContainerHigh,
                    contentColor = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                ) {
                    Row(
                        Modifier.padding(start = 10.dp, end = if (canClose) 4.dp else 10.dp).height(29.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            titleOf(tab),
                            style = MaterialTheme.typography.titleSmall.copy(fontSize = MaterialTheme.typography.titleSmall.fontSize * 0.9f),
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 140.dp),
                        )
                        if (canClose) {
                            IconButton(
                                onClick = { onClose(index) },
                                modifier = Modifier.size(20.dp),
                            ) {
                                Icon(
                                    Icons.Rounded.Close,
                                    contentDescription = stringResource(R.string.tabs_close),
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
        // Gap + end inset: the "+" used to touch the last chip (clipping it)
        // and sit flush against the screen edge.
        Spacer(Modifier.width(6.dp))
        IconButton(onClick = onNewTab, modifier = Modifier.padding(end = 4.dp).size(32.dp)) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = colors.surfaceContainerHigh,
                contentColor = colors.primary,
            ) {
                Icon(
                    Icons.Rounded.Add,
                    contentDescription = stringResource(R.string.tabs_new),
                    modifier = Modifier.padding(6.dp).size(18.dp),
                )
            }
        }
    }
}
