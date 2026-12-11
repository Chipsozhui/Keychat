package dev.keychat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : ComponentActivity() {
    companion object { val openPeer = MutableStateFlow<String?>(null) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
        ContextCompat.startForegroundService(this, Intent(this, KeychatService::class.java))
        val core = (application as App).core
        setContent { Theme { Root(core) } }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }
    private fun handle(i: Intent?) { i?.getStringExtra("peer")?.let { openPeer.value = it } }
}

@Composable
fun Theme(content: @Composable () -> Unit) {
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun Root(core: Core) {
    val ctx = LocalContext.current
    var chat by rememberSaveable { mutableStateOf<String?>(null) }
    var showMe by rememberSaveable { mutableStateOf(false) }
    val call by core.calls.state.collectAsStateWithLifecycle()
    val pending by MainActivity.openPeer.collectAsStateWithLifecycle()

    LaunchedEffect(pending) { pending?.let { chat = it; showMe = false; MainActivity.openPeer.value = null } }

    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    LifecycleResumeEffect(chat) {
        core.viewing.value = chat
        onPauseOrDispose { core.viewing.value = null }
    }

    var pendingMic by remember { mutableStateOf<(() -> Unit)?>(null) }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) pendingMic?.invoke(); pendingMic = null
    }
    val withMic: (() -> Unit) -> Unit = { action ->
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) action()
        else { pendingMic = action; micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
    }

    BackHandler(showMe || chat != null) { if (showMe) showMe = false else chat = null }

    Box(Modifier.fillMaxSize()) {
        val c = chat
        when {
            showMe -> MeScreen(core) { showMe = false }
            c != null -> ChatScreen(core, c, onBack = { chat = null }, onCall = { withMic { core.calls.start(c) } })
            else -> ListScreen(core, onOpen = { chat = it }, onMe = { showMe = true })
        }
        call?.let { CallScreen(core, it, withMic) }
    }
}

// ---------------------------------------------------------------- список чатов
private fun statusLine(p: Peer) = when (p.status) {
    St.OUT -> "Ожидает подтверждения"
    St.IN -> "Хочет добавить вас в контакты"
    St.DECLINED -> "Запрос отклонён"
    St.REMOVED -> "Вас удалили из контактов"
    else -> p.preview
}

@Composable
fun IdCard(core: Core) {
    val ctx = LocalContext.current
    val clip = LocalClipboardManager.current
    val pretty = Ids.pretty(core.identity.id)
    Card(Modifier.fillMaxWidth().padding(12.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Ваш ID — отправьте его другу", style = MaterialTheme.typography.labelLarge)
            SelectionContainer { Text(pretty, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ clip.setText(AnnotatedString(pretty)) }) { Text("Копировать") }
                OutlinedButton({
                    ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, "Добавь меня в Keychat. Мой ID: $pretty"), null))
                }) { Text("Поделиться") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ListScreen(core: Core, onOpen: (String) -> Unit, onMe: () -> Unit) {
    val peers by core.dao.peers().collectAsStateWithLifecycle(emptyList())
    val online by core.signal.connected.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val clip = LocalClipboardManager.current
    var add by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Column { Text("Keychat"); Text(if (online) "на связи" else "подключаемся…", style = MaterialTheme.typography.labelSmall) } },
                actions = { IconButton(onClick = onMe) { Icon(Icons.Default.Settings, "Настройки") } },
            )
        },
        floatingActionButton = { FloatingActionButton(onClick = { add = true }) { Icon(Icons.Default.Add, "Добавить контакт") } },
    ) { pad ->
        LazyColumn(Modifier.padding(pad)) {
            item { IdCard(core) }
            if (peers.isEmpty()) item {
                Text("Контактов пока нет. Нажмите «+» и вставьте ID друга — ему придёт запрос. " +
                    "Писать и звонить можно, когда он его подтвердит.", Modifier.padding(24.dp), textAlign = TextAlign.Center)
            }
            items(peers.sortedBy { if (it.status == St.IN) 0 else 1 }, key = { it.id }) { p ->
                ListItem(
                    modifier = Modifier.clickable { onOpen(p.id) },
                    headlineContent = { Text(p.title(), maxLines = 1) },
                    supportingContent = { Text(statusLine(p), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingContent = {
                        if (p.status == St.IN) Badge { Text("!") }
                        else if (p.unread > 0) Badge { Text("${p.unread}") }
                    },
                )
                HorizontalDivider()
            }
        }
    }

    if (add) {
        // Если в буфере обмена уже лежит ID — подставляем его сами.
        var id by remember { mutableStateOf(clip.getText()?.text?.let { Ids.extract(it) }?.let { Ids.pretty(it) } ?: "") }
        var err by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { add = false },
            title = { Text("Добавить контакт") },
            text = {
                OutlinedTextField(id, { id = it; err = null }, isError = err != null, supportingText = { err?.let { Text(it) } },
                    placeholder = { Text("Вставьте ID друга") })
            },
            confirmButton = {
                TextButton(onClick = {
                    val n = Ids.extract(id)
                    when {
                        n == null -> err = "Неверный ID"
                        n == core.identity.id -> err = "Это ваш собственный ID"
                        else -> scope.launch { core.addContact(n); add = false; onOpen(n) }
                    }
                }) { Text("Отправить запрос") }
            },
            dismissButton = { TextButton(onClick = { add = false }) { Text("Отмена") } },
        )
    }
}

// ---------------------------------------------------------------- чат
private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(core: Core, peerId: String, onBack: () -> Unit, onCall: () -> Unit) {
    val scope = rememberCoroutineScope()
    val clip = LocalClipboardManager.current
    val msgs by remember(peerId) { core.dao.messages(peerId) }.collectAsStateWithLifecycle(emptyList())
    val peer by remember(peerId) { core.dao.peerFlow(peerId) }.collectAsStateWithLifecycle(null)
    var text by rememberSaveable(peerId) { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf(false) }
    var del by remember { mutableStateOf(false) }
    var big by remember { mutableStateOf<String?>(null) }
    val list = rememberLazyListState()
    val st = peer?.status

    LaunchedEffect(msgs.size) {
        if (msgs.isNotEmpty()) list.scrollToItem(msgs.lastIndex)
        core.dao.markRead(peerId)
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch { core.sendPhoto(peerId, uri) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "Назад") } },
                title = { Text(peer?.title() ?: Ids.short(peerId), maxLines = 1) },
                actions = {
                    if (st == St.OK) IconButton(onClick = onCall) { Icon(Icons.Default.Call, "Позвонить") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Меню") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Переименовать") }, { menu = false; rename = true })
                            DropdownMenuItem({ Text("Скопировать ID") }, { menu = false; clip.setText(AnnotatedString(Ids.pretty(peerId))) })
                            DropdownMenuItem({ Text("Удалить контакт") }, { menu = false; del = true })
                        }
                    }
                },
            )
        },
        bottomBar = {
            when (st) {
                St.OK -> Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                        Icon(Icons.Default.Add, "Фото")
                    }
                    OutlinedTextField(text, { text = it }, Modifier.weight(1f), placeholder = { Text("Сообщение") }, maxLines = 5)
                    IconButton(onClick = {
                        val t = text.trim()
                        if (t.isNotEmpty()) { text = ""; scope.launch { core.sendText(peerId, t) } }
                    }) { Icon(Icons.Default.Send, "Отправить") }
                }
                St.IN -> Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Этот пользователь хочет добавить вас в контакты. Пока вы не примете запрос, он не сможет вам писать и звонить.")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button({ scope.launch { core.accept(peerId) } }) { Text("Принять") }
                        OutlinedButton({ scope.launch { core.decline(peerId); onBack() } }) { Text("Отклонить") }
                    }
                }
                St.OUT -> Banner("Запрос отправлен. Писать и звонить можно после подтверждения.")
                St.DECLINED -> Banner("Собеседник отклонил запрос. Написать ему нельзя.")
                St.REMOVED -> Banner("Собеседник удалил вас из контактов. Написать ему нельзя.")
                else -> {}
            }
        },
    ) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize().padding(horizontal = 8.dp), state = list, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(msgs, key = { it.id }) { Bubble(it) { p -> big = p } }
        }
    }

    big?.let { path ->
        Dialog(onDismissRequest = { big = null }) {
            AsyncImage(File(path), null, Modifier.fillMaxWidth().clickable { big = null }, contentScale = ContentScale.Fit)
        }
    }
    if (rename) {
        var n by remember { mutableStateOf(peer?.name ?: "") }
        AlertDialog(onDismissRequest = { rename = false }, title = { Text("Имя (видно только вам)") },
            text = { OutlinedTextField(n, { n = it }, singleLine = true) },
            confirmButton = { TextButton({ scope.launch { core.dao.rename(peerId, n.trim()) }; rename = false }) { Text("OK") } })
    }
    if (del) {
        AlertDialog(onDismissRequest = { del = false }, title = { Text("Удалить контакт?") },
            text = { Text("Переписка и фото будут стёрты с этого телефона. Собеседник больше не сможет вам писать и звонить, " +
                "пока вы снова не добавите друг друга.") },
            confirmButton = { TextButton({ scope.launch { core.removeContact(peerId); onBack() }; del = false }) { Text("Удалить") } },
            dismissButton = { TextButton({ del = false }) { Text("Отмена") } })
    }
}

@Composable
fun Banner(text: String) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
        Text(text, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun Bubble(m: Msg, onImage: (String) -> Unit) {
    if (m.kind == 2) {
        Text("📞 ${m.text} · ${timeFmt.format(Date(m.ts))}", Modifier.fillMaxWidth().padding(vertical = 4.dp),
            textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline)
        return
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (m.outgoing) Arrangement.End else Arrangement.Start) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = if (m.outgoing) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.widthIn(max = 300.dp),
        ) {
            Column(Modifier.padding(10.dp)) {
                if (m.kind == 1 && m.imagePath != null) {
                    AsyncImage(File(m.imagePath), null, Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { onImage(m.imagePath) },
                        contentScale = ContentScale.FillWidth)
                } else SelectionContainer { Text(m.text) }
                Text(
                    timeFmt.format(Date(m.ts)) + if (m.outgoing) when (m.status) { 1 -> "  ✓✓"; 2 -> "  ✗"; else -> "  ⏳" } else "",
                    Modifier.align(Alignment.End), style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

// ---------------------------------------------------------------- звонок
@Composable
fun CallScreen(core: Core, ui: CallManager.Ui, withMic: (() -> Unit) -> Unit) {
    val peer by remember(ui.peer) { core.dao.peerFlow(ui.peer) }.collectAsStateWithLifecycle(null)
    val elapsed by produceState(0L, ui.phase, ui.startedAt) {
        while (ui.phase == CallManager.Phase.ACTIVE) { value = (System.currentTimeMillis() - ui.startedAt) / 1000; delay(500) }
    }
    val status = when (ui.phase) {
        CallManager.Phase.OUT_RINGING -> "Вызов…"
        CallManager.Phase.IN_RINGING -> "Входящий звонок"
        CallManager.Phase.CONNECTING -> "Соединение…"
        CallManager.Phase.ACTIVE -> "%d:%02d".format(elapsed / 60, elapsed % 60)
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(96.dp))
            Text(peer?.title() ?: Ids.short(ui.peer), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Text(status, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.weight(1f))
            val green = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32))
            val red = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828))
            if (ui.phase == CallManager.Phase.IN_RINGING) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Button({ core.calls.decline() }, colors = red) { Text("Отклонить") }
                    Button({ withMic { core.calls.accept() } }, colors = green) { Text("Принять") }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilledTonalButton({ core.calls.toggleMute() }) { Text(if (ui.muted) "Микрофон выкл." else "Микрофон вкл.") }
                    FilledTonalButton({ core.calls.toggleSpeaker() }) { Text(if (ui.speaker) "Динамик вкл." else "Динамик выкл.") }
                }
                Spacer(Modifier.height(16.dp))
                Button({ core.calls.hangup() }, colors = red) { Text("Завершить") }
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

// ---------------------------------------------------------------- настройки
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeScreen(core: Core, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val online by core.signal.connected.collectAsStateWithLifecycle()
    var brokers by remember { mutableStateOf(core.brokers) }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Настройки") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "Назад") } })
    }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("ID создан на этом устройстве при установке и нигде не регистрировался. " +
                "Если удалить приложение или его данные, ID и переписка пропадут безвозвратно.",
                style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            Text(if (online) "Связь: есть" else "Связь: нет")
            OutlinedTextField(brokers, { brokers = it }, Modifier.fillMaxWidth(), label = { Text("MQTT-брокеры (wss://…, через запятую)") })
            Button({ core.brokers = brokers }) { Text("Сохранить") }
            Text("Брокеры видят только зашифрованные пакеты. У обоих собеседников должен быть хотя бы один общий брокер.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton({
                ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }) { Text("Не усыплять приложение (для звонков)") }
        }
    }
}
