package com.vtlo.unrestrict3d

import android.app.Application
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Typography
import androidx.compose.material3.Shapes
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.ai.edge.litertlm.*
import com.vtlo.unrestrict3d.skills.*
import com.vtlo.unrestrict3d.models.*
import android.provider.OpenableColumns
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val BG = Color(0xFF181818)
private val TEXT = Color(0xFFEDE6D6)
private val TITLE = Color(0xFFEBD095)
private val MUTED = Color(0xFF7D6F4F)
private val CARD = Color(0xFF1D1E20)
private val CARD_SEL = Color(0xFF2D2E31)
private val OLIVE = Color(0xFFCA9B44)
private val PANEL = Color(0xFF1D1E20)
private val RULE = Color(0xFF323234)
private val MONO = FontFamily.Monospace
private val SQ = RoundedCornerShape(12.dp)

data class ChatMsg(val text: String, val fromUser: Boolean, val streaming: Boolean = false, val tools: String = "")

data class SkillRow(val name: String, val description: String, val enabled: Boolean, val needsSecret: Boolean, val secretHint: String, val secret: String)

data class UiState(
    val status: String = "Starting…",
    val ready: Boolean = false,
    val error: String? = null,
    val backend: String = "",
    val messages: List<ChatMsg> = emptyList(),
    val generating: Boolean = false,
    val importing: Boolean = false,
    val importMb: Long = 0,
    val skillsOn: Boolean = false,
    val skills: List<SkillRow> = emptyList(),
    val mcp: List<McpServer> = emptyList(),
    val skillsMsg: String = "",
    val skillsBusy: Boolean = false,
    val ctxWindow: Int = 4096,
    val ctxFrom: Int = 0,
    val autoReset: Boolean = true,
    val models: List<Pair<String, Long>> = emptyList(),
    val activeModel: String = "",
    val hfFiles: List<Pair<String, Long>> = emptyList(),
    val hfMsg: String = "",
    val hfBusy: Boolean = false,
    val dlName: String = "",
    val dlMb: Long = 0,
    val dlTotalMb: Long = 0,
)

/** LiteRT-LM engine + streaming chat state (engine code identical to the tested build). */
class ChatViewModel(app: Application) : AndroidViewModel(app) {
    private val _ui = MutableStateFlow(UiState())
    val ui = _ui.asStateFlow()
    private var engine: Engine? = null
    private var conversation: Conversation? = null
    val models = ModelStore(app)
    private val modelFile: File get() = models.activeFile() ?: models.fileFor("model.litertlm")
    @Volatile private var dlCancel = false

    fun refreshModels() = _ui.update {
        it.copy(
            models = models.list().map { f -> f.name to (f.length() shr 20) },
            activeModel = models.activeFile()?.name ?: "",
            ctxWindow = models.ctxTokens, autoReset = models.autoReset,
        )
    }

    private fun closeEngine() {
        runCatching { conversation?.close() }; runCatching { engine?.close() }
        conversation = null; engine = null
    }

    /** Reloads the engine (model or context size changed). */
    private fun reload(clearChat: Boolean, note: String? = null) {
        if (_ui.value.generating) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { closeEngine() }
            _ui.update {
                val msgs = if (clearChat) emptyList() else it.messages + listOfNotNull(note?.let { n -> ChatMsg(n, false) })
                it.copy(ready = false, error = null, messages = msgs, ctxFrom = msgs.size)
            }
            refreshModels()
            initEngine()
        }
    }

    fun selectModel(name: String) { if (name == models.active && _ui.value.ready) return; models.active = name; reload(true) }
    fun deleteModel(name: String) {
        val wasActive = models.activeFile()?.name == name
        if (wasActive) viewModelScope.launch { withContext(Dispatchers.IO) { closeEngine() }; models.delete(name); _ui.update { it.copy(ready = false, messages = emptyList(), ctxFrom = 0) }; refreshModels(); initEngine() }
        else { models.delete(name); refreshModels() }
    }
    fun setCtx(n: Int) { if (n == models.ctxTokens) return; models.ctxTokens = n; reload(false, "Context window set to $n tokens (new context)") }
    fun setAutoReset(b: Boolean) { models.autoReset = b; refreshModels() }

    /** Clears the model's memory and the visible chat. */
    fun resetContext() {
        val e = engine ?: return
        if (_ui.value.generating) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { conversation?.close() }
                conversation = makeConversation(e)
            }
            _ui.update { it.copy(messages = emptyList(), ctxFrom = 0) }
        }
    }

    fun hfFind(repo: String, token: String) {
        models.hfRepo = repo; models.hfToken = token
        viewModelScope.launch {
            _ui.update { it.copy(hfBusy = true, hfMsg = "Searching…", hfFiles = emptyList()) }
            val r = withContext(Dispatchers.IO) { runCatching { Hf.listFiles(repo, token) } }
            _ui.update {
                r.fold({ l -> it.copy(hfBusy = false, hfFiles = l, hfMsg = if (l.isEmpty()) "No .litertlm file in this repo" else "${l.size} file(s)") },
                    { e -> it.copy(hfBusy = false, hfMsg = e.message ?: "failed") })
            }
        }
    }

    fun hfDownload(repo: String, file: String, token: String) {
        if (_ui.value.dlName.isNotEmpty() || file.isBlank()) return
        models.hfRepo = repo; models.hfToken = token
        dlCancel = false
        val name = file.substringAfterLast('/')
        viewModelScope.launch {
            _ui.update { it.copy(dlName = name, dlMb = 0, dlTotalMb = 0, hfMsg = "Downloading…") }
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    Hf.download(repo, file, token, File(models.dir, name), { d, t -> _ui.update { u -> u.copy(dlMb = d shr 20, dlTotalMb = t shr 20) } }, { dlCancel })
                }
            }
            _ui.update { it.copy(dlName = "") }
            r.fold({
                _ui.update { u -> u.copy(hfMsg = "Downloaded $name") }
                models.active = name; reload(true)
            }, { e ->
                _ui.update { u -> u.copy(hfMsg = if (e is InterruptedException) "Cancelled (partial file kept, resumes next time)" else (e.message ?: "failed")) }
            })
        }
    }
    fun cancelDownload() { dlCancel = true }
    private val store = SkillStore(app)
    @Volatile private var curIdx = -1
    private var skillsDirty = false

    private fun toolUsed(note: String) {
        val i = curIdx
        replace(i) { it.copy(tools = it.tools + "⚙ " + note + "\n") }
    }

    private fun makeConversation(e: Engine): Conversation {
        val sampler = SamplerConfig(topK = 64, topP = 0.95, temperature = 1.0)
        if (store.skillsOn) {
            runCatching {
                val t = AgentTools(getApplication(), store) { toolUsed(it) }
                val tools = t.build()
                val c = e.createConversation(
                    ConversationConfig(systemInstruction = Contents.of(t.systemPrompt()), tools = tools, samplerConfig = sampler)
                )
                _ui.update { it.copy(skillsMsg = "Skills on · ${tools.size} tools" + (if (t.mcpNote.isNotEmpty()) " · " + t.mcpNote else "")) }
                return c
            }.onFailure { err -> _ui.update { it.copy(skillsMsg = "Skills failed (${err.message}); running without tools") } }
        }
        return e.createConversation(ConversationConfig(samplerConfig = sampler))
    }

    fun refreshSkills() = _ui.update {
        it.copy(
            skillsOn = store.skillsOn,
            skills = store.list().map { s -> SkillRow(s.name, s.description, store.enabled(s.name), s.requireSecret, s.secretDescription, store.secret(s.name)) },
            mcp = store.mcpServers(),
        )
    }

    private fun skillsJob(label: String, block: suspend () -> String) {
        viewModelScope.launch {
            _ui.update { it.copy(skillsBusy = true, skillsMsg = label) }
            val msg = withContext(Dispatchers.IO) { runCatching { block() }.getOrElse { e -> "Failed: ${e.message}" } }
            refreshSkills(); skillsDirty = true
            _ui.update { it.copy(skillsBusy = false, skillsMsg = msg) }
        }
    }

    fun setSkillsOn(on: Boolean) { store.skillsOn = on; skillsDirty = true; refreshSkills() }
    fun toggleSkill(n: String, on: Boolean) { store.setEnabled(n, on); skillsDirty = true; refreshSkills() }
    fun setSecret(n: String, v: String) { store.setSecret(n, v); skillsDirty = true }
    fun deleteSkill(n: String) { store.delete(n); skillsDirty = true; refreshSkills() }
    fun addSkillUrl(u: String) = skillsJob("Installing…") { "Installed ${store.installFromUrl(u).name}" }
    fun importSkillTree(uri: Uri) = skillsJob("Importing…") { "Installed ${store.installFromTree(uri).name}" }
    fun addMcp(name: String, url: String, token: String) {
        if (name.isBlank() || url.isBlank()) return
        store.addMcp(McpServer(name.trim(), url.trim(), token.trim())); skillsDirty = true; refreshSkills()
    }
    fun delMcp(n: String) { store.delMcp(n); skillsDirty = true; refreshSkills() }

    /** Rebuilds the conversation with the current skills/tools (the model starts a fresh context). */
    fun applySkills() {
        if (!skillsDirty) return
        val e = engine ?: return
        if (_ui.value.generating) return
        skillsDirty = false
        viewModelScope.launch {
            _ui.update { it.copy(skillsBusy = true, skillsMsg = "Applying…") }
            withContext(Dispatchers.IO) {
                runCatching { conversation?.close() }
                conversation = runCatching { makeConversation(e) }.getOrElse { err ->
                    _ui.update { it.copy(skillsMsg = "Apply failed: ${err.message}") }
                    e.createConversation(ConversationConfig(samplerConfig = SamplerConfig(topK = 64, topP = 0.95, temperature = 1.0)))
                }
            }
            _ui.update { it.copy(skillsBusy = false, messages = it.messages + ChatMsg(it.skillsMsg.ifBlank { "Skills updated" } + " (new context)", false)) }
        }
    }

    init {
        refreshSkills()
        refreshModels()
        initEngine()
    }

    @OptIn(ExperimentalApi::class)
    private fun initEngine() {
        viewModelScope.launch {
            val mf = modelFile
            if (!mf.exists()) {
                _ui.update {
                    it.copy(
                        status = "No model yet",
                        error = "Open MODEL to import a .litertlm file from storage or download one from Hugging Face.\n\n" +
                                "Or copy a file to:\n${models.fileFor("model.litertlm").absolutePath}",
                    )
                }
                return@launch
            }
            val ctxTok = models.ctxTokens
            withContext(Dispatchers.IO) {
                Engine.setNativeMinLogSeverity(LogSeverity.ERROR)
                val mtp = runCatching {                 // does the .litertlm ship an MTP drafter?
                    ModelInfo.from(mf.absolutePath).use { (it as? LlmCapability)?.hasSpeculativeDecodingSupport() ?: false }
                }.getOrDefault(false)
                val cache = getApplication<Application>().cacheDir.absolutePath
                // GPU+MTP first, CPU fallback. enableSpeculativeDecoding is read at Engine() build.
                for ((be, label, spec) in listOf(
                    Triple(Backend.GPU(), "GPU", mtp),
                    Triple(Backend.CPU(), "CPU", false),
                )) {
                    _ui.update { it.copy(status = "Loading model on $label…") }
                    ExperimentalFlags.enableSpeculativeDecoding = if (spec) true else null
                    val ok = runCatching {
                        val e = Engine(
                            EngineConfig(
                                modelPath = mf.absolutePath, backend = be,
                                maxNumTokens = ctxTok, cacheDir = cache,
                            )
                        )
                        e.initialize()
                        val c = makeConversation(e)
                        engine = e; conversation = c
                        _ui.update {
                            it.copy(
                                ready = true, error = null, status = "Ready",
                                backend = label + (if (spec) " · MTP" else "")
                            )
                        }
                    }.isSuccess
                    if (ok) return@withContext
                }
                _ui.update { it.copy(status = "Failed", error = "Engine init failed on GPU and CPU.") }
            }
        }
    }

    /** Copies the picked model file into the app's files dir, then loads it. */
    private var importedName = ""
    fun importModel(uri: Uri) {
        if (_ui.value.importing || _ui.value.generating) return
        viewModelScope.launch {
            _ui.update { it.copy(importing = true, importMb = 0, error = null, status = "Importing…") }
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    runCatching { conversation?.close() }; runCatching { engine?.close() }
                    conversation = null; engine = null
                    var name = "imported.litertlm"
                    getApplication<Application>().contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) name = c.getString(0) ?: name
                    }
                    name = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    if (!name.endsWith(".litertlm")) name += ".litertlm"
                    if (name == "model.litertlm") name = "model-imported.litertlm"
                    val target = File(models.dir, name)
                    importedName = name
                    val part = File(target.path + ".part")
                    getApplication<Application>().contentResolver.openInputStream(uri)!!.use { inp ->
                        part.outputStream().use { out ->
                            val buf = ByteArray(1 shl 20)
                            var total = 0L
                            while (true) {
                                val n = inp.read(buf); if (n < 0) break
                                out.write(buf, 0, n); total += n
                                _ui.update { it.copy(importMb = total shr 20) }
                            }
                        }
                    }
                    target.delete()
                    check(part.renameTo(target)) { "rename failed" }
                }
            }
            _ui.update { it.copy(importing = false, ready = false) }
            if (ok.isSuccess) { models.active = importedName; _ui.update { it.copy(messages = emptyList(), ctxFrom = 0) }; refreshModels(); initEngine() }
            else _ui.update { it.copy(status = "Import failed", error = ok.exceptionOrNull()?.message ?: "unknown error") }
        }
    }

    private fun usedTokens(): Int = (_ui.value.messages.drop(_ui.value.ctxFrom).sumOf { it.text.length + it.tools.length } / 3.6).toInt()

    fun send(text: String) {
        if (_ui.value.generating || text.isBlank()) return
        val e = engine
        val need = usedTokens() + (text.length / 3.6).toInt() + 600
        if (models.autoReset && e != null && need > models.ctxTokens * 0.85) {
            // context nearly full: start a fresh model context, keep the visible chat
            _ui.update { it.copy(generating = true) }
            viewModelScope.launch {
                withContext(Dispatchers.IO) { runCatching { conversation?.close() }; conversation = makeConversation(e) }
                _ui.update { it.copy(generating = false, messages = it.messages + ChatMsg("Context was full: started a fresh context.", false)) }
                _ui.update { it.copy(ctxFrom = it.messages.size) }
                doSend(text)
            }
        } else doSend(text)
    }

    private fun doSend(text: String) {
        val conv = conversation ?: return
        val msgs = _ui.value.messages + ChatMsg(text, true) + ChatMsg("", false, streaming = true)
        val idx = msgs.lastIndex
        curIdx = idx
        _ui.update { it.copy(messages = msgs, generating = true) }
        val sb = StringBuilder()
        // Callback overload: the Flow overload crashes on a coroutines ABI mismatch.
        conv.sendMessageAsync(
            Contents.of(listOf(Content.Text(text))),
            object : MessageCallback {
                override fun onMessage(message: Message) {
                    if (message.toolCalls.isNotEmpty()) return   // tool turn: tools report themselves
                    sb.append(
                        if (store.skillsOn) message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                        else message.toString()
                    )
                    replace(idx) { it.copy(text = sb.toString()) }
                }

                override fun onDone() = finish(idx)
                override fun onError(throwable: Throwable) {
                    if (throwable !is CancellationException)
                        replace(idx) { it.copy(text = it.text + "\n[error: ${throwable.message}]") }
                    finish(idx)
                }
            },
            emptyMap(),
        )
    }

    private fun finish(idx: Int) {
        replace(idx) { it.copy(streaming = false) }
        _ui.update { it.copy(generating = false) }
    }

    fun stop() {
        runCatching { conversation?.cancelProcess() }
    }

    private fun replace(i: Int, f: (ChatMsg) -> ChatMsg) = _ui.update { s ->
        if (i in s.messages.indices)
            s.copy(messages = s.messages.toMutableList().also { it[i] = f(it[i]) })
        else s
    }

    override fun onCleared() {
        super.onCleared()
        runCatching { conversation?.cancelProcess() }
        runCatching { conversation?.close() }
        runCatching { engine?.close() }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bg = android.graphics.Color.parseColor("#181818")
        enableEdgeToEdge(SystemBarStyle.dark(bg), SystemBarStyle.dark(bg))
        setContent {
            val scheme = darkColorScheme(
                background = BG, surface = BG, onBackground = TEXT, onSurface = TEXT,
                primary = OLIVE, onPrimary = Color(0xFF1A1405),
                primaryContainer = CARD_SEL, onPrimaryContainer = TEXT,
                surfaceVariant = PANEL, onSurfaceVariant = TEXT, outline = RULE, outlineVariant = RULE,
            )
            val b = Typography()
            val typo = Typography(titleLarge = b.titleLarge.copy(fontWeight = FontWeight.Bold), titleMedium = b.titleMedium.copy(fontWeight = FontWeight.SemiBold))
            val shapes = Shapes(RoundedCornerShape(8.dp), RoundedCornerShape(10.dp), RoundedCornerShape(12.dp), RoundedCornerShape(14.dp), RoundedCornerShape(16.dp))
            MaterialTheme(colorScheme = scheme, typography = typo, shapes = shapes) { ChatScreen() }
        }
    }
}

@Composable
fun ChatScreen(vm: ChatViewModel = viewModel()) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    var input by rememberSaveable { mutableStateOf("") }
    val list = rememberLazyListState()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importModel(uri)
    }
    LaunchedEffect(ui.messages.size) {
        if (ui.messages.isNotEmpty()) list.animateScrollToItem(ui.messages.lastIndex)
    }
    val chatMode = ui.messages.isNotEmpty()
    var showSkills by remember { mutableStateOf(false) }
    var showModels by remember { mutableStateOf(false) }
    if (showModels) ModelSheet(ui, vm) { showModels = false }
    if (showSkills) SkillsSheet(ui, vm) { showSkills = false; vm.applySkills() }
    Scaffold(
        containerColor = BG,
        bottomBar = {
            Column {
                if (ui.ready) ContextBar(ui, vm)
                InputBar(
                    input, { input = it }, ui.ready, ui.generating,
                    onSend = { vm.send(input); input = "" }, onStop = vm::stop
                )
            }
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(bottom = pad.calculateBottomPadding())) {
            Header(ui, chatMode, { showSkills = true }) { showModels = true }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (!chatMode) {
                    Image(
                        painterResource(R.drawable.robot_bg), null,
                        Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.BottomCenter,
                    )
                    Box(
                        Modifier.fillMaxSize().background(
                            Brush.verticalGradient(0f to Color(0xF2181818), 0.45f to Color(0xCC181818), 1f to Color(0xF2181818))
                        )
                    )
                }
                val none = PaddingValues(0.dp)
                when {
                    ui.importing -> Hint("Importing…", "${ui.importMb} MB copied", none, spinner = true)
                    ui.error != null -> Hint(ui.status, ui.error!!, none, mono = true, action = "MODEL") { showModels = true }
                    !ui.ready -> Hint(ui.status, null, none, spinner = true)
                    !chatMode -> Hint("", ui.backend.ifEmpty { "Ready" }, none)
                    else -> LazyColumn(
                        state = list,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) { items(ui.messages) { Bubble(it) } }
                }
            }
        }
    }
}

@Composable
private fun Header(ui: UiState, chatMode: Boolean, onSkills: () -> Unit, onModel: () -> Unit) {
    Box(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Column(
            Modifier.fillMaxWidth().clip(SQ).background(CARD).border(1.dp, RULE, SQ).padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Text("VTLo_unrestrict3d", color = TITLE, fontWeight = FontWeight.Bold, fontSize = if (chatMode) 20.sp else 26.sp, maxLines = 1)
            if (!chatMode) {
                Spacer(Modifier.height(4.dp))
                Text("On-device · unrestricted · plan once, run as code", color = TITLE, fontSize = 13.sp, maxLines = 1)
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Tab("MODEL", if (ui.ready && ui.backend.isNotEmpty()) ui.backend else "load a model", ui.ready, Modifier.weight(1f), onModel)
                Tab("SKILLS", if (ui.skillsOn) "tools on" else "tools off", ui.skillsOn, Modifier.weight(1f), onSkills)
            }
            if (!chatMode) {
                Spacer(Modifier.height(12.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(RULE))
                DotWave(OLIVE, ui.generating, Modifier.fillMaxWidth().height(64.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(RULE))
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                    Legend("Wave"); Legend(if (ui.generating) "Generating" else "Idle")
                }
            }
        }
    }
}

@Composable
private fun Legend(label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(22.dp).height(2.dp).background(OLIVE))
        Spacer(Modifier.width(8.dp))
        Text(label, color = TITLE, fontSize = 12.sp)
    }
}

@Composable
private fun Tab(label: String, sub: String, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.clip(SQ).background(if (on) CARD_SEL else CARD)
            .border(if (on) 1.5.dp else 1.dp, if (on) OLIVE else RULE, SQ)
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Text(label, color = if (on) OLIVE else MUTED, fontWeight = FontWeight.Bold, fontSize = 17.sp)
        Text(sub, color = if (on) TITLE else MUTED, fontSize = 11.sp, maxLines = 1)
    }
}

@Composable
private fun VButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) =
    Button(onClick, modifier, enabled, shape = SQ, content = content)

@Composable
private fun VOutlined(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding, content: @Composable RowScope.() -> Unit,
) = OutlinedButton(onClick, modifier, enabled, shape = SQ, border = BorderStroke(1.dp, OLIVE.copy(alpha = 0.6f)), contentPadding = contentPadding, content = content)

@Composable
private fun Bubble(m: ChatMsg) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (m.fromUser) Arrangement.End else Arrangement.Start) {
        Column(Modifier.widthIn(max = 340.dp)) {
            Text(
                if (m.fromUser) "You" else "VTLo", color = MUTED,
                fontSize = 11.sp,
                modifier = Modifier.padding(bottom = 2.dp).align(if (m.fromUser) Alignment.End else Alignment.Start),
            )
            Surface(
                color = if (m.fromUser) CARD_SEL else CARD, shape = SQ,
                border = BorderStroke(if (m.fromUser) 1.5.dp else 1.dp, if (m.fromUser) OLIVE else RULE),
            ) {
                Text(
                    (if (m.tools.isNotEmpty()) m.tools + "\n" else "") + m.text + if (m.streaming) " ▍" else "",
                    Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    color = TEXT, style = MaterialTheme.typography.bodyLarge
                )
            }
        }
    }
}

@Composable
private fun InputBar(
    input: String, onInput: (String) -> Unit, ready: Boolean, generating: Boolean,
    onSend: () -> Unit, onStop: () -> Unit,
) {
    Surface(color = BG) {
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                input, onInput, Modifier.weight(1f),
                enabled = !generating, placeholder = { Text("Message") }, maxLines = 5
            )
            Spacer(Modifier.width(8.dp))
            if (generating) FilledIconButton(onStop, shape = SQ) { Icon(Icons.Filled.Stop, "Stop") }
            else FilledIconButton(onSend, shape = SQ, enabled = ready && input.isNotBlank()) {
                Icon(Icons.AutoMirrored.Filled.Send, "Send")
            }
        }
    }
}

@Composable
private fun Hint(
    title: String, body: String?, pad: PaddingValues, mono: Boolean = false, spinner: Boolean = false,
    action: String? = null, onAction: () -> Unit = {},
) {
    Column(
        Modifier.fillMaxSize().padding(pad).padding(24.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (spinner) {
            CircularProgressIndicator(); Spacer(Modifier.height(16.dp))
        }
        if (title.isNotEmpty()) Text(title, color = TEXT, style = MaterialTheme.typography.titleMedium)
        if (body != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                body, color = TEXT, style = MaterialTheme.typography.bodyMedium,
                fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default
            )
        }
        if (action != null) {
            Spacer(Modifier.height(16.dp))
            VButton(onAction) { Text(action) }
        }
    }
}


@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SkillsSheet(ui: UiState, vm: ChatViewModel, onClose: () -> Unit) {
    var url by remember { mutableStateOf("") }
    var mName by remember { mutableStateOf("") }
    var mUrl by remember { mutableStateOf("") }
    var mTok by remember { mutableStateOf("") }
    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u -> if (u != null) vm.importSkillTree(u) }
    ModalBottomSheet(onDismissRequest = onClose, containerColor = PANEL, shape = SQ, contentColor = TEXT) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Skills & tools", color = TEXT, style = MaterialTheme.typography.titleMedium)
                    Text("The model can load skills, run their scripts, start phone actions and call MCP tools.", color = TEXT, style = MaterialTheme.typography.bodySmall)
                }
                Switch(ui.skillsOn, { vm.setSkillsOn(it) })
            }
            if (ui.skillsMsg.isNotBlank()) Text(ui.skillsMsg, color = OLIVE, style = MaterialTheme.typography.bodySmall)
            Text("SKILLS", color = OLIVE, style = MaterialTheme.typography.labelMedium)
            if (ui.skills.isEmpty()) Text("None yet. Add one by URL (folder with SKILL.md) or import a folder.", color = TEXT, style = MaterialTheme.typography.bodySmall)
            ui.skills.forEach { sk ->
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(sk.enabled, { vm.toggleSkill(sk.name, it) })
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(sk.name, color = TEXT, style = MaterialTheme.typography.bodyMedium)
                            Text(sk.description, color = TEXT, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                        }
                        TextButton({ vm.deleteSkill(sk.name) }) { Text("✕", color = TEXT) }
                    }
                    if (sk.needsSecret) {
                        var sec by remember(sk.name) { mutableStateOf(sk.secret) }
                        OutlinedTextField(sec, { sec = it; vm.setSecret(sk.name, it) }, Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text(sk.secretHint.ifBlank { "Secret / API key" }) })
                    }
                }
            }
            OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Skill folder URL") })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VButton({ vm.addSkillUrl(url); url = "" }, enabled = url.isNotBlank() && !ui.skillsBusy) { Text("ADD FROM URL") }
                VOutlined({ tree.launch(null) }, enabled = !ui.skillsBusy) { Text("IMPORT FOLDER") }
            }
            Spacer(Modifier.height(6.dp))
            Text("MCP SERVERS (Streamable HTTP)", color = OLIVE, style = MaterialTheme.typography.labelMedium)
            ui.mcp.forEach { m ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(m.name, color = TEXT, style = MaterialTheme.typography.bodyMedium)
                        Text(m.url, color = TEXT, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                    }
                    TextButton({ vm.delMcp(m.name) }) { Text("✕", color = TEXT) }
                }
            }
            OutlinedTextField(mName, { mName = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Name") })
            OutlinedTextField(mUrl, { mUrl = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("MCP URL") })
            OutlinedTextField(mTok, { mTok = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Bearer token (optional)") })
            VButton({ vm.addMcp(mName, mUrl, mTok); mName = ""; mUrl = ""; mTok = "" }, enabled = mName.isNotBlank() && mUrl.isNotBlank()) { Text("ADD SERVER") }
            Spacer(Modifier.height(4.dp))
            VButton(onClose, Modifier.fillMaxWidth()) { Text("APPLY") }
            Text("Applying starts a fresh model context so the new tools are known.", color = TEXT, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(16.dp))
        }
    }
}


@Composable
private fun ContextBar(ui: UiState, vm: ChatViewModel) {
    val used = (ui.messages.drop(ui.ctxFrom).sumOf { it.text.length + it.tools.length } / 3.6).toInt()
    var menu by remember { mutableStateOf(false) }
    Surface(color = BG) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            VOutlined({ vm.resetContext() }, enabled = !ui.generating, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)) {
                Text("↺ RESET", color = OLIVE)
            }
            Spacer(Modifier.width(8.dp))
            Box {
                TextButton({ menu = true }) { Text("ctx ~$used / ${ui.ctxWindow} ▾", color = if (used > ui.ctxWindow * 0.8) Color(0xFFFFB4A8) else TITLE) }
                DropdownMenu(menu, { menu = false }) {
                    listOf(2048, 4096, 8192, 16384, 32768).forEach { n ->
                        DropdownMenuItem(
                            text = { Text(if (n == ui.ctxWindow) "● $n tokens" else "$n tokens") },
                            onClick = { menu = false; vm.setCtx(n) },
                        )
                    }
                    Text("Bigger = more RAM. Reloads the model.", Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
            Spacer(Modifier.weight(1f))
            Text("Auto-reset", color = TEXT, style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.width(6.dp))
            Switch(ui.autoReset, { vm.setAutoReset(it) }, modifier = Modifier.height(28.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelSheet(ui: UiState, vm: ChatViewModel, onClose: () -> Unit) {
    var repo by remember { mutableStateOf(vm.models.hfRepo) }
    var token by remember { mutableStateOf(vm.models.hfToken) }
    var file by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) { vm.importModel(u); onClose() } }
    LaunchedEffect(Unit) { vm.refreshModels() }
    ModalBottomSheet(onDismissRequest = onClose, containerColor = PANEL, shape = SQ, contentColor = TEXT) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Model", color = TEXT, style = MaterialTheme.typography.titleMedium)
            Text("INSTALLED", color = OLIVE, style = MaterialTheme.typography.labelMedium)
            if (ui.models.isEmpty()) Text("No model yet.", color = TEXT, style = MaterialTheme.typography.bodySmall)
            ui.models.forEach { (name, mb) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(name == ui.activeModel, { vm.selectModel(name) })
                    Column(Modifier.weight(1f)) {
                        Text(name, color = TEXT, style = MaterialTheme.typography.bodyMedium, maxLines = 2)
                        Text("$mb MB", color = TEXT, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton({ vm.deleteModel(name) }, enabled = !ui.generating) { Text("✕", color = TEXT) }
                }
            }
            VOutlined({ picker.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth()) { Text("LOAD FROM STORAGE") }
            Spacer(Modifier.height(4.dp))
            Text("HUGGING FACE", color = OLIVE, style = MaterialTheme.typography.labelMedium)
            OutlinedTextField(repo, { repo = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Repo (owner/name)") })
            OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Access token (optional)") },
                visualTransformation = PasswordVisualTransformation())
            VButton({ vm.hfFind(repo, token) }, enabled = repo.contains('/') && !ui.hfBusy && ui.dlName.isEmpty()) { Text("FIND .litertlm FILES") }
            ui.hfFiles.forEach { (n, size) ->
                VOutlined({ file = n }, Modifier.fillMaxWidth()) {
                    Text((if (file == n) "● " else "") + n + (if (size > 0) "  ·  ${size shr 20} MB" else ""), color = TEXT, maxLines = 2)
                }
            }
            OutlinedTextField(file, { file = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("File name") })
            if (ui.dlName.isNotEmpty()) {
                LinearProgressIndicator(
                    progress = { if (ui.dlTotalMb > 0) (ui.dlMb.toFloat() / ui.dlTotalMb).coerceIn(0f, 1f) else 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("${ui.dlMb} / ${ui.dlTotalMb} MB", color = TEXT, style = MaterialTheme.typography.bodySmall)
                VOutlined({ vm.cancelDownload() }) { Text("CANCEL") }
            } else {
                VButton({ vm.hfDownload(repo, file, token) }, enabled = repo.contains('/') && file.isNotBlank() && !ui.hfBusy) { Text("DOWNLOAD") }
            }
            if (ui.hfMsg.isNotBlank()) Text(ui.hfMsg, color = OLIVE, style = MaterialTheme.typography.bodySmall)
            Text("The token is only sent to huggingface.co and stays on this phone.", color = TEXT, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(4.dp))
            Text("CONTEXT WINDOW", color = OLIVE, style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(2048, 4096, 8192, 16384, 32768).forEach { n ->
                    FilterChip(n == ui.ctxWindow, { vm.setCtx(n) }, label = { Text(if (n >= 1024) "${n / 1024}k" else "$n") })
                }
            }
            Text("Bigger windows need more RAM and reload the model.", color = TEXT, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(16.dp))
        }
    }
}
