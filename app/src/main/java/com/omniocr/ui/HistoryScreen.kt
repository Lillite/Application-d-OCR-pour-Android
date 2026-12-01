package com.omniocr.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.omniocr.MainViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(vm: MainViewModel, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val docs by vm.history.docs.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    val filtered = remember(docs, query) { vm.history.search(query) }
    var confirmDelete by remember { mutableStateOf<String?>(null) }
    Scaffold(topBar = {
        TopAppBar(title = { Text("Historique (${docs.size})") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Retour") } })
    }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(horizontal = 12.dp)) {
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("Rechercher dans tout le texte…") }, leadingIcon = { Icon(Icons.Default.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) IconButton({ query = "" }) { Icon(Icons.Default.Close, null) } })
            Spacer(Modifier.height(8.dp))
            if (filtered.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Aucun document") }
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                items(filtered, key = { it.id }) { d ->
                    DocRow(vm, d, onClick = { onOpen(d.id) }) {
                        Column {
                            IconButton(onClick = { vm.togglePin(d.id) }) {
                                Icon(if (d.pinned) Icons.Default.PushPin else Icons.Outlined.PushPin, "Épingler")
                            }
                            IconButton(onClick = { confirmDelete = d.id }) { Icon(Icons.Default.DeleteOutline, "Supprimer") }
                        }
                    }
                }
            }
        }
    }
    confirmDelete?.let { id ->
        AlertDialog(onDismissRequest = { confirmDelete = null },
            confirmButton = { TextButton({ vm.delete(id); confirmDelete = null }) { Text("Supprimer") } },
            dismissButton = { TextButton({ confirmDelete = null }) { Text("Annuler") } },
            title = { Text("Supprimer ce document ?") })
    }
}
