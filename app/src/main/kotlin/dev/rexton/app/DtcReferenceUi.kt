package dev.rexton.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import dev.rexton.core.ManualDefinition

@Composable
internal fun ManualEntry(entry: ManualDefinition, variant: String) {
    Text(entry.description, style = MaterialTheme.typography.bodyLarge)
    Text(entry.scopeLabel(variant), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun ManualLink(entry: ManualDefinition) {
    val handler = LocalUriHandler.current
    var failed by remember(entry) { mutableStateOf(false) }
    TextButton(onClick = { failed = runCatching { handler.openUri(entry.sourceUrl) }.isFailure }) {
        val page = entry.sourceUrl.substringAfter("#page=", entry.page)
        Text(if (entry.ecuProfile == XDI_MANUAL) "Rexton 2.7 XDi · стр. $page ↗" else "Euro 4 · 2006 · PDF $page ↗")
    }
    if (failed) Text(entry.sourceUrl, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun ReferenceBrowser(catalog: List<ManualDefinition>, variant: String, close: () -> Unit) {
    var search by rememberSaveable { mutableStateOf("") }
    val matches = remember(catalog, variant, search) {
        catalog.groupBy { it.code }.toSortedMap().filter { (code, rows) ->
            val q = search.trim().let { if (it.length >= 2 && it[0] in "Рр" && it[1].isDigit()) "P" + it.drop(1) else it }
            code.contains(q, ignoreCase = true) || rows.any { it.description.contains(q, ignoreCase = true) }
        }.map { (code, rows) -> code to references(rows, code, variant) }
    }
    val list = rememberLazyListState()
    LaunchedEffect(search) { list.scrollToItem(0) }
    AlertDialog(onDismissRequest = close, title = { Text("Справочник DTC") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(search, { search = it.take(80) }, label = { Text("Код или слово") },
                placeholder = { Text("P1235, наддув…") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Text("Двигатель · найдено кодов ${matches.size}", style = MaterialTheme.typography.labelLarge)
            LazyColumn(state = list, modifier = Modifier.weight(1f, fill = false)) {
                items(matches, key = { it.first }) { (code, rows) ->
                    Text(code, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(vertical = 8.dp))
                    rows.forEach { ManualEntry(it, variant); ManualLink(it) }
                    HorizontalDivider()
                }
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Закрыть") } })
}
