package ir.solina.files.feature.dex

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ir.solina.files.R
import ir.solina.files.core.dex.ClassMember
import ir.solina.files.core.dex.MemberKind
import ir.solina.files.core.dex.SmaliBlock
import ir.solina.files.core.dex.SmaliFlow
import ir.solina.files.core.dex.SmaliIrLine
import ir.solina.files.core.dex.SmaliIrKind
import ir.solina.files.core.dex.SmaliOutline
import kotlinx.coroutines.launch

@Composable
fun SmaliFlowView(code: String, onShowInEditor: (line: Int) -> Unit) {
    val methods = remember(code) { SmaliOutline.parse(code).filter { it.kind != MemberKind.FIELD } }
    var selected by remember(code) { mutableStateOf<ClassMember?>(null) }
    val method = selected?.takeIf { it in methods } ?: methods.firstOrNull()
    var tab by remember { mutableIntStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    val graph = remember(code, method) { method?.let { SmaliFlow.parseMethod(code, it) } }
    val scope = rememberCoroutineScope()
    val chartState = rememberLazyListState()
    val irState = rememberLazyListState()
    val indexById = remember(graph) { graph?.blocks?.mapIndexed { i, b -> b.id to i }?.toMap().orEmpty() }
    var offsetText by remember(code, method) { mutableStateOf("") }
    var selectedOffset by remember(code, method) { mutableIntStateOf(-1) }
    var offsetError by remember(code, method) { mutableStateOf<String?>(null) }
    val notFound = stringResource(R.string.b2_flow_offset_not_found, offsetText)

    Column(Modifier.fillMaxSize().testTag("smali-flow")) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
            OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth().testTag("smali-flow-method")) {
                Text(method?.label ?: stringResource(R.string.b2_flow_no_methods), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                methods.forEach { m ->
                    DropdownMenuItem(
                        text = { Text(m.label, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        onClick = { selected = m; menu = false },
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { tab = 0 }, modifier = Modifier.weight(1f).testTag("smali-flow-tab-chart")) { Text(stringResource(R.string.b2_flow_chart_tab)) }
            OutlinedButton(onClick = { tab = 1 }, modifier = Modifier.weight(1f).testTag("smali-flow-tab-ir")) { Text(stringResource(R.string.b2_flow_ir_tab)) }
        }
        val g = graph
        if (g == null || method == null) {
            Text(
                stringResource(R.string.b2_flow_no_methods),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(24.dp),
            )
            return@Column
        }
        Text(
            stringResource(R.string.b2_flow_blocks, g.blocks.size, g.instructionCount),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        )
        if (tab == 0) {
            if (g.blocks.isEmpty() || g.instructionCount == 0) {
                Text(
                    stringResource(R.string.b2_flow_no_instructions),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(24.dp),
                )
            } else {
                LazyColumn(
                    state = chartState,
                    modifier = Modifier.fillMaxSize().testTag("smali-flow-chart"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(g.blocks, key = { _, b -> b.id }) { _, block ->
                        BlockCard(
                            block = block,
                            isEntry = block.id == "entry",
                            onGoTo = { id -> indexById[id]?.let { scope.launch { chartState.scrollToItem(it) } } },
                        )
                    }
                }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                Text(
                    stringResource(R.string.b2_flow_offset_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                )
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = offsetText,
                        onValueChange = { offsetText = it.filter { c -> c.isDigit() }; offsetError = null },
                        placeholder = { Text(stringResource(R.string.b2_flow_goto_offset)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = RoundedCornerShape(28.dp),
                        modifier = Modifier.weight(1f).testTag("smali-flow-offset-field"),
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = {
                            val rows = g.blocks.flatMap { it.lines }
                            val target = offsetText.toIntOrNull()
                            val index = rows.indexOfFirst { it.offset == target }
                            if (target == null || index < 0) {
                                offsetError = notFound
                            } else {
                                offsetError = null
                                selectedOffset = target
                                scope.launch { irState.scrollToItem(index) }
                            }
                        },
                        modifier = Modifier.testTag("smali-flow-offset-go"),
                    ) { Text(stringResource(R.string.b2_flow_go)) }
                }
                offsetError?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
                }
                val rows = remember(g) { g.blocks.flatMap { it.lines } }
                LazyColumn(
                    state = irState,
                    modifier = Modifier.fillMaxSize().testTag("smali-flow-ir"),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    itemsIndexed(rows, key = { i, r -> "$i:${r.line}:${r.offset}" }) { _, row ->
                        IrRow(row = row, highlighted = row.offset >= 0 && row.offset == selectedOffset, onClick = { onShowInEditor(row.line) })
                    }
                }
            }
        }
    }
}

@Composable
private fun BlockCard(block: SmaliBlock, isEntry: Boolean, onGoTo: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Card(
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth().testTag("smali-flow-block-${block.id}"),
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    (block.label ?: if (isEntry) stringResource(R.string.b2_flow_entry) else stringResource(R.string.b2_flow_block) + " " + block.id),
                    style = MaterialTheme.typography.titleSmall,
                    fontFamily = FontFamily.Monospace,
                    color = colors.primary,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${block.startOffset}–${block.endOffset}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = colors.onSurfaceVariant,
                )
            }
            Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                block.lines.forEach { row ->
                    if (row.kind == SmaliIrKind.LABEL) {
                        Text(row.text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = colors.primary)
                    } else {
                        Row(Modifier.fillMaxWidth()) {
                            Text(
                                row.offset.toString(),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.width(36.dp),
                            )
                            Text(row.text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            if (block.successors.isEmpty()) {
                if (block.endsWithReturn) {
                    Text(
                        stringResource(R.string.b2_flow_returns),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            } else {
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.b2_flow_goes_to), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    block.successors.forEach { id ->
                        TextButton(onClick = { onGoTo(id) }, modifier = Modifier.testTag("smali-flow-edge-$id")) {
                            Text("→ $id", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun IrRow(row: SmaliIrLine, highlighted: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (highlighted) colors.primaryContainer else colors.surface)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .testTag("smali-ir-row-${row.offset}"),
        verticalAlignment = Alignment.Top,
    ) {
        if (row.kind == SmaliIrKind.LABEL) {
            Text(row.text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = colors.primary)
        } else {
            Text(
                row.offset.toString(),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = colors.onSurfaceVariant,
                modifier = Modifier.width(40.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(row.text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                val detail = buildString {
                    if (row.sourceLine != null) append(stringResource(R.string.b2_flow_source_line, row.sourceLine.toString()))
                    if (row.registers.isNotEmpty()) {
                        if (isNotEmpty()) append(" · ")
                        append(row.registers.joinToString(", "))
                    }
                }
                if (detail.isNotEmpty()) {
                    Text(detail, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
            }
            Text(
                row.opcode,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = when (row.kind) {
                    SmaliIrKind.BRANCH, SmaliIrKind.SWITCH -> colors.tertiary
                    SmaliIrKind.RETURN, SmaliIrKind.THROW -> colors.error
                    else -> colors.onSurfaceVariant
                },
            )
        }
    }
}
