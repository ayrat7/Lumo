package ru.lumo.lamp

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.*
import java.util.UUID
import kotlin.math.sqrt

// ---------- Протокол ELK-BLEDOM ----------
private val SVC = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
private val CHR = UUID.fromString("0000fff3-0000-1000-8000-00805f9b34fb")

/** Кадр 9 байт: 7E 00 cmd p1..p5 EF */
fun frame(vararg p: Int): ByteArray {
    val a = IntArray(9); a[0] = 0x7E; a[8] = 0xEF
    p.forEachIndexed { i, v -> a[2 + i] = v }
    return ByteArray(9) { a[it].toByte() }
}

val EFFECTS = listOf(
    "Радуга" to 0x87, "Плавный микс" to 0x8D, "Скачки цветов" to 0x81, "Красный пульс" to 0x82,
    "Зелёный пульс" to 0x83, "Синий пульс" to 0x84, "Мигание" to 0x95, "Тёплый белый" to 0x88,
)
val PRESETS = listOf(0f to 1f, 25f to 1f, 50f to 1f, 130f to 1f, 190f to 1f, 220f to 1f, 280f to 1f, 320f to 1f, 0f to 0f)

// ---------- Лампа ----------
@SuppressLint("MissingPermission")
class Lamp(val dev: BluetoothDevice, val name: String, ctx: Context, private val onReady: (Lamp) -> Unit) {
    var connected by mutableStateOf(false)
    var selected by mutableStateOf(true)
    private var ch: BluetoothGattCharacteristic? = null
    private val gatt: BluetoothGatt = dev.connectGatt(ctx, false, object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, s: Int) {
            if (s == BluetoothProfile.STATE_CONNECTED) g.discoverServices() else { connected = false; ch = null }
        }
        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            ch = g.getService(SVC)?.getCharacteristic(CHR); connected = ch != null
            if (connected) onReady(this@Lamp)
        }
    }, BluetoothDevice.TRANSPORT_LE)

    fun send(b: ByteArray) {
        val c = ch ?: return
        if (Build.VERSION.SDK_INT >= 33) gatt.writeCharacteristic(c, b, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
        else { c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE; @Suppress("DEPRECATION") c.setValue(b); @Suppress("DEPRECATION") gatt.writeCharacteristic(c) }
    }
    fun close() { gatt.close() }
}

// ---------- Состояние ----------
@SuppressLint("MissingPermission")
class LumoVm(private val app: Application) : AndroidViewModel(app) {
    val lamps = mutableStateListOf<Lamp>()
    var on by mutableStateOf(true)
    var hue by mutableFloatStateOf(270f); var sat by mutableFloatStateOf(1f); var bri by mutableFloatStateOf(1f)
    var effect by mutableIntStateOf(-1); var speed by mutableFloatStateOf(.5f)
    var scanning by mutableStateOf(false)
    var mic by mutableStateOf(false); var sens by mutableFloatStateOf(.5f); var level by mutableFloatStateOf(0f); var colorBeat by mutableStateOf(true)
    private var micJob: Job? = null
    private var last = 0L
    val rgb get() = Color.hsv(hue, sat, 1f)

    private fun send(b: ByteArray) = lamps.filter { it.selected && it.connected }.forEach { it.send(b) }
    private fun colorFrame(): ByteArray { val c = rgb.toArgb(); return frame(5, 3, (c shr 16) and 255, (c shr 8) and 255, c and 255, 0) }

    fun color(final: Boolean = false) {
        effect = -1
        val now = SystemClock.uptimeMillis()
        if (final || now - last > 40) { last = now; send(colorFrame()) }
    }
    fun brightness() = send(frame(1, (bri * 100).toInt()))
    fun power(v: Boolean) { on = v; send(if (v) frame(4, 0xF0, 0, 1, 0xFF, 0) else frame(4, 0, 0, 0, 0xFF, 0)) }
    fun effect(code: Int) { effect = code; send(frame(3, code, 3)) }
    fun speed() = send(frame(2, (speed * 100).toInt()))
    fun setPreset(h: Float, s: Float) { hue = h; sat = s; color(true) }

    private fun sync(l: Lamp) = viewModelScope.launch { l.send(colorFrame()); delay(80); l.send(frame(1, (bri * 100).toInt())) }

    fun scan() {
        val sc = app.getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner ?: return
        scanning = true
        val cb = object : ScanCallback() {
            override fun onScanResult(t: Int, r: ScanResult) {
                val nm = r.device.name ?: r.scanRecord?.deviceName ?: return
                if (nm.contains("ELK", true) && lamps.none { it.dev.address == r.device.address })
                    lamps.add(Lamp(r.device, nm, app) { sync(it) })
            }
        }
        sc.startScan(cb)
        viewModelScope.launch { delay(8000); sc.stopScan(cb); scanning = false }
    }

    fun toggleMic() {
        if (mic) { mic = false; micJob?.cancel(); level = 0f; return }
        mic = true
        micJob = viewModelScope.launch(Dispatchers.Default) {
            val n = 1024
            val rec = AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, n * 4)
            val buf = ShortArray(n); var sm = 0f; var t = 0L
            rec.startRecording()
            try {
                while (isActive) {
                    val r = rec.read(buf, 0, n); if (r <= 0) continue
                    var s = 0.0; for (i in 0 until r) s += buf[i] * buf[i].toDouble()
                    val v = (sqrt(s / r) / 32768.0 * sens * 30).coerceIn(0.0, 1.0).toFloat()
                    sm = if (v > sm) v else sm * .85f + v * .15f
                    level = sm
                    val now = SystemClock.uptimeMillis()
                    if (now - t > 50) {
                        t = now
                        if (colorBeat) { hue = (hue + sm * 25) % 360f; sat = 1f; send(colorFrame()) }
                        send(frame(1, (10 + sm * 90).toInt()))
                    }
                }
            } finally { rec.stop(); rec.release() }
        }
    }

    override fun onCleared() { micJob?.cancel(); lamps.forEach { it.close() } }
}

// ---------- Тема Material 3 по цвету лампы ----------
@Composable
fun LumoTheme(seed: Color, content: @Composable () -> Unit) {
    val c by animateColorAsState(seed, tween(700), label = "seed")
    val hsl = FloatArray(3).also { ColorUtils.colorToHSL(c.toArgb(), it) }
    val h = hsl[0]; val s = hsl[1].coerceIn(.3f, 1f)
    fun t(sat: Float, l: Float, dh: Float = 0f) = Color.hsl((h + dh) % 360f, (sat * s).coerceIn(0f, 1f), l)
    val scheme = if (isSystemInDarkTheme()) darkColorScheme(
        primary = t(.9f, .75f), onPrimary = t(1f, .15f), primaryContainer = t(.6f, .27f), onPrimaryContainer = t(1f, .9f),
        secondary = t(.4f, .75f), onSecondary = t(.5f, .15f), secondaryContainer = t(.3f, .27f), onSecondaryContainer = t(.6f, .9f),
        tertiary = t(.6f, .75f, 60f), tertiaryContainer = t(.4f, .27f, 60f),
        surface = t(.25f, .08f), background = t(.25f, .08f), surfaceContainer = t(.25f, .12f), surfaceContainerHigh = t(.25f, .16f),
        surfaceContainerHighest = t(.22f, .2f), onSurface = t(.15f, .92f), onSurfaceVariant = t(.15f, .75f), outline = t(.1f, .55f), outlineVariant = t(.15f, .3f),
    ) else lightColorScheme(
        primary = t(.8f, .4f), onPrimary = Color.White, primaryContainer = t(1f, .88f), onPrimaryContainer = t(1f, .12f),
        secondary = t(.35f, .4f), secondaryContainer = t(.5f, .9f), onSecondaryContainer = t(.6f, .12f),
        tertiary = t(.5f, .4f, 60f), tertiaryContainer = t(.7f, .9f, 60f),
        surface = t(.5f, .98f), background = t(.5f, .98f), surfaceContainer = t(.4f, .94f), surfaceContainerHigh = t(.4f, .91f),
        surfaceContainerHighest = t(.4f, .88f), onSurface = t(.2f, .1f), onSurfaceVariant = t(.15f, .3f), outline = t(.1f, .5f), outlineVariant = t(.2f, .8f),
    )
    MaterialTheme(colorScheme = scheme, content = content)
}

// ---------- UI ----------
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); enableEdgeToEdge()
        setContent { val vm: LumoVm = viewModel(); LumoTheme(vm.rgb) { App(vm) } }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun App(vm: LumoVm) {
    val ctx = LocalContext.current
    var tab by remember { mutableIntStateOf(0) }
    val btPerms = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
                  else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    val scanL = rememberLauncherForActivityResult(RequestMultiplePermissions()) { if (it.values.all { g -> g }) vm.scan() }
    val micL = rememberLauncherForActivityResult(RequestMultiplePermissions()) { if (it.values.all { g -> g }) vm.toggleMic() }
    fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text("Lumo", style = MaterialTheme.typography.headlineMedium) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                actions = {
                    FilledTonalIconButton(onClick = { if (btPerms.all(::granted)) vm.scan() else scanL.launch(btPerms) }) {
                        Icon(Icons.Rounded.BluetoothSearching, "Найти лампы")
                    }
                    Spacer(Modifier.width(8.dp))
                })
        }
    ) { pad ->
        Column(Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (vm.scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (vm.lamps.isEmpty()) Text("Включите лампу и нажмите поиск вверху. Можно подключить несколько ламп сразу.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            else LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(vm.lamps) { l ->
                    FilterChip(selected = l.selected, onClick = { l.selected = !l.selected }, label = { Text(l.name) },
                        leadingIcon = { Icon(if (l.connected) Icons.Rounded.Lightbulb else Icons.Rounded.SyncProblem, null, Modifier.size(18.dp)) })
                }
            }
            // Герой: свечение цвета лампы и кнопка питания
            Box(Modifier.fillMaxWidth().height(220.dp), Alignment.Center) {
                val glow = vm.rgb.copy(alpha = if (vm.on) .25f + .45f * vm.bri else .06f)
                Box(Modifier.size(240.dp).background(Brush.radialGradient(listOf(glow, Color.Transparent)), CircleShape))
                FilledIconButton(onClick = { vm.power(!vm.on) }, Modifier.size(104.dp),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = if (vm.on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = if (vm.on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant)) {
                    Icon(Icons.Rounded.PowerSettingsNew, if (vm.on) "Выключить" else "Включить", Modifier.size(48.dp))
                }
            }
            val tabs = listOf("Цвет" to Icons.Rounded.Palette, "Эффекты" to Icons.Rounded.AutoAwesome, "Музыка" to Icons.Rounded.MusicNote)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                tabs.forEachIndexed { i, (name, icon) ->
                    SegmentedButton(selected = tab == i, onClick = { tab = i }, shape = SegmentedButtonDefaults.itemShape(i, tabs.size),
                        icon = { Icon(icon, null, Modifier.size(18.dp)) }) { Text(name) }
                }
            }
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer), shape = MaterialTheme.shapes.extraLarge) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    when (tab) {
                        0 -> {
                            Text("Оттенок", style = MaterialTheme.typography.labelLarge)
                            Slider(vm.hue, { vm.hue = it; vm.color() }, valueRange = 0f..360f, onValueChangeFinished = { vm.color(true) },
                                track = { Box(Modifier.fillMaxWidth().height(14.dp).clip(CircleShape).background(Brush.horizontalGradient(List(7) { Color.hsv(it * 60f, 1f, 1f) }))) })
                            Text("Насыщенность", style = MaterialTheme.typography.labelLarge)
                            Slider(vm.sat, { vm.sat = it; vm.color() }, onValueChangeFinished = { vm.color(true) })
                            Text("Яркость", style = MaterialTheme.typography.labelLarge)
                            Slider(vm.bri, { vm.bri = it; vm.brightness() })
                            Text("Быстрый выбор", style = MaterialTheme.typography.labelLarge)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                PRESETS.forEach { (h, s) ->
                                    Box(Modifier.size(44.dp).clip(CircleShape).background(Color.hsv(h, s, 1f)).clickable { vm.setPreset(h, s) })
                                }
                            }
                        }
                        1 -> {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                EFFECTS.forEach { (name, code) ->
                                    FilterChip(selected = vm.effect == code, onClick = { vm.effect(code) }, label = { Text(name) })
                                }
                            }
                            Text("Скорость", style = MaterialTheme.typography.labelLarge)
                            Slider(vm.speed, { vm.speed = it }, onValueChangeFinished = { vm.speed() })
                        }
                        else -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Свет под музыку", style = MaterialTheme.typography.titleMedium)
                                    Text("Слушает микрофон телефона", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(vm.mic, {
                                    if (vm.mic || granted(Manifest.permission.RECORD_AUDIO)) vm.toggleMic() else micL.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                                }, thumbContent = { Icon(if (vm.mic) Icons.Rounded.Mic else Icons.Rounded.MicOff, null, Modifier.size(SwitchDefaults.IconSize)) })
                            }
                            LinearProgressIndicator(progress = { vm.level }, Modifier.fillMaxWidth().height(10.dp).clip(CircleShape))
                            Text("Чувствительность", style = MaterialTheme.typography.labelLarge)
                            Slider(vm.sens, { vm.sens = it })
                            FilterChip(selected = vm.colorBeat, onClick = { vm.colorBeat = !vm.colorBeat }, label = { Text("Менять цвет в такт") })
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
