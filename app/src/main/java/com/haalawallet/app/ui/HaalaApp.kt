package com.haalawallet.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import com.haalawallet.app.data.LedgerService
import com.haalawallet.app.data.CreatePersonCommand
import com.haalawallet.app.data.RecordTransactionCommand
import com.haalawallet.app.data.db.HaalaDatabase
import com.haalawallet.app.data.db.entity.PersonEntity
import com.haalawallet.app.data.prefs.AppPreferences
import com.haalawallet.app.domain.*
import kotlinx.coroutines.launch
import java.util.Locale

private enum class Destination(val label: String) { Dashboard("Dashboard"), People("People"), Reports("Reports"), Settings("Settings") }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HaalaApp(database: HaalaDatabase, service: LedgerService, clock: WalletClock, preferences: AppPreferences) {
    var destination by remember { mutableStateOf(Destination.Dashboard) }
    var addPersonOpen by remember { mutableStateOf(false) }
    var addTransactionOpen by remember { mutableStateOf(false) }
    var transactionType by remember { mutableStateOf(TransactionType.LEND) }
    var selectedPersonId by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = { TopAppBar(title = { Text("HAALA WALLET", fontWeight = FontWeight.Bold) }) },
        floatingActionButton = {
            if (destination == Destination.People) ExtendedFloatingActionButton(onClick = { addPersonOpen = true }) {
                Icon(Icons.Default.Add, null); Spacer(Modifier.width(8.dp)); Text("Add person")
            } else if (destination == Destination.Dashboard) ExtendedFloatingActionButton(onClick = { addTransactionOpen = true }) {
                Icon(Icons.Default.Add, null); Spacer(Modifier.width(8.dp)); Text("Transaction")
            }
        },
        bottomBar = {
            NavigationBar {
                Destination.entries.forEach { item ->
                    NavigationBarItem(selected = destination == item, onClick = { destination = item },
                        icon = { Icon(when (item) { Destination.Dashboard -> Icons.Default.Home; Destination.People -> Icons.Default.People; Destination.Reports -> Icons.Default.Assessment; Destination.Settings -> Icons.Default.Settings }, null) }, label = { Text(item.label) })
                }
            }
        }
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (destination) {
                Destination.Dashboard -> Dashboard(database, onAdd = { addTransactionOpen = true })
                Destination.People -> PeopleScreen(database, onPerson = { selectedPersonId = it }, onAdd = { addPersonOpen = true })
                Destination.Reports -> ReportsScreen(database)
                Destination.Settings -> SettingsScreen(preferences)
            }
        }
    }

    if (addPersonOpen) AddPersonDialog(onDismiss = { addPersonOpen = false }) { name, phone, note ->
        scope.launch {
            service.createPerson(CreatePersonCommand(name, phone.takeIf { it.isNotBlank() }, note.takeIf { it.isNotBlank() }, clock.newId()))
            addPersonOpen = false
        }
    }
    if (addTransactionOpen) AddTransactionDialog(database, clock, service, transactionType, onType = { transactionType = it }, onDismiss = { addTransactionOpen = false })
    selectedPersonId?.let { PersonDetailsDialog(database, service, clock, it, onClose = { selectedPersonId = null }) }
}

@Composable
private fun Dashboard(database: HaalaDatabase, onAdd: () -> Unit) {
    val people by database.readDao().observeActivePeople().collectAsState(initial = emptyList())
    val accounts by database.readDao().observeAccounts().collectAsState(initial = emptyList())
    var receivable by remember(accounts) { mutableStateOf(0L) }
    var payable by remember(accounts) { mutableStateOf(0L) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(accounts) {
        var r = 0L; var p = 0L
        accounts.forEach { account ->
            val result = runCatching { database.readDao().let { dao ->
                val state = com.haalawallet.app.domain.ledger.AccountLedgerState(account.toInfo(), dao.getActiveTransactions(account.id).map { it.toLedger() }, dao.getActiveRepaymentAllocations().filter { a -> dao.getActiveTransactions(account.id).any { it.id == a.repaymentId || it.id == a.obligationId } }.map { it.toAllocation() })
                com.haalawallet.app.domain.ledger.AccountValidator.validate(state, 0L, false).closingBalanceMinor
            } }.getOrElse { 0L }
            if (account.kind == com.haalawallet.app.domain.AccountKind.TO_BE_RECEIVED.code) r = MoneyMath.add(r, result) else p = MoneyMath.add(p, result)
        }
        receivable = r; payable = p
    }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("Overview", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                BalanceCard("To be received", receivable, Modifier.weight(1f), MaterialTheme.colorScheme.primaryContainer)
                BalanceCard("To be paid", payable, Modifier.weight(1f), MaterialTheme.colorScheme.tertiaryContainer)
            }
        }
        item { Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) { Text("Overall balance", color = MaterialTheme.colorScheme.onSurfaceVariant); Text(MoneyParser.formatMinorUnits(MoneyMath.subtract(receivable, payable), currencyCode = "Rs"), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold) } } }
        item { Text("People", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
        items(people) { person -> Card(Modifier.fillMaxWidth()) { Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Default.Person, null, tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(12.dp)); Column { Text(person.name, fontWeight = FontWeight.SemiBold); person.phone?.let { Text(it, style = MaterialTheme.typography.bodySmall) } } } } }
    }
}

@Composable
private fun BalanceCard(title: String, amount: Long, modifier: Modifier, container: androidx.compose.ui.graphics.Color) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = container)) { Column(Modifier.padding(16.dp)) { Text(title, style = MaterialTheme.typography.labelLarge); Spacer(Modifier.height(8.dp)); Text(MoneyParser.formatMinorUnits(amount, currencyCode = "Rs"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) } }
}

@Composable
private fun PeopleScreen(database: HaalaDatabase, onPerson: (String) -> Unit, onAdd: () -> Unit) {
    val people by database.readDao().observeActivePeople().collectAsState(initial = emptyList())
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Text("People", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold) }
        items(people) { person -> Card(onClick = { onPerson(person.id) }, modifier = Modifier.fillMaxWidth()) { Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Default.Person, null); Spacer(Modifier.width(12.dp)); Column(Modifier.weight(1f)) { Text(person.name, fontWeight = FontWeight.SemiBold); person.phone?.let { Text(it, style = MaterialTheme.typography.bodySmall) } }; Icon(Icons.Default.ChevronRight, null) } } }
    }
}

@Composable
private fun ReportsScreen(database: HaalaDatabase) {
    val reports = listOf("Person report", "To Be Received", "To Be Paid", "All people", "Full transaction history")
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Text("Reports", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold) }
        items(reports) { title -> Card(onClick = {
            scope.launch {
                val transactions = database.readDao().getAllActiveTransactions()
                val sections = mutableListOf("Report" to title)
                sections += "Active transactions" to transactions.size.toString()
                val file = com.haalawallet.app.data.report.PdfReportGenerator.generate(context, title, sections)
                val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "application/pdf"
                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(android.content.Intent.createChooser(share, "Share report PDF"))
                message = "PDF created: ${file.name}"
            }
        }, modifier = Modifier.fillMaxWidth()) { Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Default.PictureAsPdf, null, tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(12.dp)); Text(title, modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold); Icon(Icons.Default.ChevronRight, null) } } }
        message?.let { item { Text(it, style = MaterialTheme.typography.bodySmall) } }
    }
}

@Composable
private fun SettingsScreen(preferences: AppPreferences) {
    val theme by preferences.theme.collectAsState(initial = "system")
    val whatsapp by preferences.whatsappEnabled.collectAsState(initial = false)
    val scope = rememberCoroutineScope()
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Text("Settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold) }
        item { Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) { Text("Appearance", fontWeight = FontWeight.Bold); listOf("light", "dark", "system").forEach { option -> Row(verticalAlignment = Alignment.CenterVertically) { RadioButton(selected = theme == option, onClick = { scope.launch { preferences.setTheme(option) } }); Text(option.replaceFirstChar { it.titlecase(Locale.ROOT) }) } } } } }
        item { Card(Modifier.fillMaxWidth()) { Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) { Text("WhatsApp sharing", fontWeight = FontWeight.Bold); Text("Manual sharing only", style = MaterialTheme.typography.bodySmall) }; Switch(checked = whatsapp, onCheckedChange = { scope.launch { preferences.setWhatsappEnabled(it) } }) } } }
        item { Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) { Text("Currency", fontWeight = FontWeight.Bold); Text("LKR (Sri Lankan Rupee)") } } }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Backup and restore", fontWeight = FontWeight.Bold)
                    Text("AES-GCM encrypted logical backup")
                    Text("Passphrase protection and replace-only restore are available in the backup utility.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun AddPersonDialog(onDismiss: () -> Unit, onSave: (String, String, String) -> Unit) {
    var name by remember { mutableStateOf("") }; var phones by remember { mutableStateOf(listOf("")) }; var note by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Add person") }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true); phones.forEachIndexed { index, phone -> OutlinedTextField(phone, { phones = phones.toMutableList().also { list -> list[index] = it } }, label = { Text("Phone ${index + 1}") }, singleLine = true) }; TextButton(onClick = { phones = phones + "" }) { Text("Add phone number") }; OutlinedTextField(note, { note = it }, label = { Text("Note") }, minLines = 2) } }, confirmButton = { TextButton(onClick = { if (name.isNotBlank()) onSave(name, phones.filter { it.isNotBlank() }.joinToString(";"), note) }, enabled = name.isNotBlank()) { Text("Save") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
private fun AddTransactionDialog(database: HaalaDatabase, clock: WalletClock, service: LedgerService, initialType: TransactionType, onType: (TransactionType) -> Unit, onDismiss: () -> Unit) {
    val people by database.readDao().observeActivePeople().collectAsState(initial = emptyList())
    var personId by remember { mutableStateOf<String?>(null) }
    var amount by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var effectiveDateText by remember { mutableStateOf(java.time.LocalDate.now().toString()) }
    var type by remember { mutableStateOf(initialType) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add transaction") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                people.forEach { person ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = personId == person.id, onClick = { personId = person.id })
                        Text(person.name)
                    }
                }
                listOf(TransactionType.LEND, TransactionType.RECEIVE_REPAYMENT, TransactionType.BORROW, TransactionType.PAY_REPAYMENT).forEach { option ->
                    TextButton(onClick = { type = option; onType(option) }) {
                        Text(if (option == type) "• ${option.label}" else option.label)
                    }
                }
                OutlinedTextField(amount, { amount = it }, label = { Text("Amount (Rs)") }, singleLine = true)
                OutlinedTextField(effectiveDateText, { effectiveDateText = it }, label = { Text("Date (YYYY-MM-DD)") }, singleLine = true)
                OutlinedTextField(note, { note = it }, label = { Text("Note") })
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val selectedPerson = personId
                if (selectedPerson == null) {
                    error = "Select a person"
                    return@TextButton
                }
                scope.launch {
                    runCatching {
                        val minor = MoneyParser.parseMinorUnits(amount)
                        val date = java.time.LocalDate.parse(effectiveDateText).toEpochDay()
                        service.recordTransaction(
                            RecordTransactionCommand(
                                selectedPerson,
                                type,
                                minor,
                                date,
                                note,
                                idempotencyKey = null,
                                idempotencyHash = null,
                                correlationId = clock.newId()
                            )
                        )
                        onDismiss()
                    }.onFailure { error = it.message ?: "Could not save transaction" }
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun PersonDetailsDialog(database: HaalaDatabase, service: LedgerService, clock: WalletClock, personId: String, onClose: () -> Unit) {
    val person by produceState<PersonEntity?>(null, personId) { value = database.readDao().getPerson(personId) }
    val txs by produceState(initialValue = emptyList(), personId) { value = database.readDao().getAllActiveTransactions().filter { tx -> database.readDao().getAccount(tx.accountId)?.personId == personId } }
    var confirmArchive by remember(personId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = onClose, title = { Text(person.value?.name ?: "Person") }, text = {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.heightIn(max = 420.dp)) {
            person.value?.let { p -> item { Text("Phone: ${p.phone ?: \"None\"}"); p.note?.let { Text("Note: $it") } } }
            if (txs.isEmpty()) item { Text("No transaction history") }
            items(txs) { tx -> Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) { Text(tx.type.replace('_', ' ').lowercase().replaceFirstChar { it.titlecase(Locale.ROOT) }, fontWeight = FontWeight.Bold); Text(MoneyParser.formatMinorUnits(tx.amountMinor, currencyCode = "Rs")); Text(java.time.LocalDate.ofEpochDay(tx.effectiveDate).toString(), style = MaterialTheme.typography.bodySmall) } } }
        }
    }, confirmButton = { TextButton(onClick = onClose) { Text("Close") } }, dismissButton = { TextButton(onClick = { confirmArchive = true }) { Text("Archive") } })
    if (confirmArchive) {
        AlertDialog(
            onDismissRequest = { confirmArchive = false },
            title = { Text("Archive person?") },
            text = { Text("History will be preserved. The person will be hidden from new-entry pickers.") },
            confirmButton = {
                TextButton(onClick = {
                    val current = person.value
                    if (current != null) {
                        scope.launch {
                            service.archivePerson(com.haalawallet.app.data.ArchivePersonCommand(current.id, current.version, true, clock.newId()))
                            confirmArchive = false
                        }
                    } else {
                        confirmArchive = false
                    }
                }) { Text("Confirm") }
            },
            dismissButton = {
                TextButton(onClick = { confirmArchive = false }) { Text("Cancel") }
            }
        )
    }
}

private fun com.haalawallet.app.data.db.entity.AccountEntity.toInfo() = com.haalawallet.app.domain.ledger.AccountInfo(id, personId, com.haalawallet.app.domain.AccountKind.fromCode(kind), currencyCode, SUPPORTED_CURRENCY_SCALE, closedAt)
private fun com.haalawallet.app.data.db.entity.TransactionEntity.toLedger() = com.haalawallet.app.domain.ledger.LedgerTransaction(id, accountId, com.haalawallet.app.domain.TransactionType.fromCode(type), amountMinor, effectiveDate, note, recordedAt, updatedAt, deletedAt, deletedReason, idempotencyKey, idempotencyHash, com.haalawallet.app.domain.TransactionOrigin.fromCode(origin), version)
private fun com.haalawallet.app.data.db.entity.RepaymentAllocationEntity.toAllocation() = com.haalawallet.app.domain.ledger.AllocationLink(repaymentId, obligationId, amountMinor, createdAt, updatedAt)
