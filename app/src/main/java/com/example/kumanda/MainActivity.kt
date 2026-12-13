package com.example.kumanda


import android.content.Context
import android.content.SharedPreferences
import android.hardware.ConsumerIrManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// ---------- Protokoller ve cihazlar ----------
data class Protocol(val hz: Int, val hdrOn: Int, val hdrOff: Int, val one: Int, val zero: Int,
                    val pulse: Int = 560, val bits: Int = 32)
data class Key(val label: String, val code: Long)
data class Device(val name: String, val protocol: Protocol, val keys: List<Key>)

val NEC = Protocol(38000, 9000, 4500, 1690, 560)
val SAMSUNG = Protocol(38000, 4500, 4500, 1680, 560)
// Klima: LG tarzı 28 bit. DEĞERLERİ KENDİ KLİMANDA DOĞRULA (aşağıya bak).
val LG_AC = Protocol(38000, 8000, 4000, 1600, 550, pulse = 600, bits = 28)

// Örnek TV kodları; farklı marka için "Öğren" ile kendi kodunu ekle.
val devices = listOf(
    Device("Samsung TV", SAMSUNG, listOf(Key("Güç", 0xE0E040BF), Key("Ses +", 0xE0E0E01F),
        Key("Ses −", 0xE0E0D02F), Key("Sessiz", 0xE0E0F00F))),
    Device("LG TV", NEC, listOf(Key("Güç", 0x20DF10EF), Key("Ses +", 0x20DF40BF),
        Key("Ses −", 0x20DFC03F), Key("Sessiz", 0x20DF906F)))
)

fun buildPattern(p: Protocol, code: Long): IntArray {
    val out = ArrayList<Int>()
    out += p.hdrOn; out += p.hdrOff
    for (i in p.bits - 1 downTo 0) {
        out += p.pulse
        out += if ((code shr i) and 1L == 1L) p.one else p.zero
    }
    out += p.pulse
    return out.toIntArray()
}

// ---------- Klima: durum -> çerçeve ----------
data class AcState(val on: Boolean = false, val mode: Int = 0, val temp: Int = 24, val fan: Int = 4)
val modeNames = listOf("Soğutma", "Nem alma", "Fan", "Otomatik", "Isıtma") // 0..4
val fanNames = mapOf(0 to "Düşük", 1 to "Orta", 2 to "Yüksek", 4 to "Otomatik")

// Alan düzeni (IRremoteESP8266 LG AC'den hatırlanan yapı, doğrulanmadı):
// [işaret 0x88:8][güç:2 (0=açık,3=kapalı)][..:2][mod:4][sıcaklık-15:4][fan:4][sağlama:4]
fun acFrame(s: AcState): Long {
    val power = if (s.on) 0L else 3L
    var v = (0x88L shl 20) or (power shl 18) or (s.mode.toLong() shl 12) or
            ((s.temp - 15).toLong() shl 8) or (s.fan.toLong() shl 4)
    var sum = 0L
    for (n in 1..4) sum += (v shr (4 * n)) and 0xF   // bit 4..19 nibble toplamı
    return v or (sum and 0xF)
}

// ---------- Depolama: öğrenilen tuşlar ----------
fun loadKeys(p: SharedPreferences, dev: String): List<Key> =
    (p.getString("k_$dev", "") ?: "").split(";").filter { "=" in it }
        .mapNotNull { e -> e.substringAfter("=").toLongOrNull(16)?.let { Key(e.substringBefore("="), it) } }

fun saveKey(p: SharedPreferences, dev: String, k: Key) {
    val old = p.getString("k_$dev", "") ?: ""
    p.edit().putString("k_$dev", old + "${k.label}=${k.code.toString(16)};").apply()
}

// ---------- Arayüz ----------
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ir = getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
        val prefs = getSharedPreferences("kumanda", MODE_PRIVATE)
        setContent {
            MaterialTheme { RemoteApp(ir?.hasIrEmitter() == true, prefs) { hz, pat -> ir?.transmit(hz, pat) } }
        }
    }
}

@Composable
fun RemoteApp(hasIr: Boolean, prefs: SharedPreferences, transmit: (Int, IntArray) -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    val acTab = devices.size
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!hasIr) Text("Bu telefonda IR vericisi yok. Harici IR cihazı gerekir.", color = MaterialTheme.colorScheme.error)
        ScrollableTabRow(selectedTabIndex = tab) {
            devices.forEachIndexed { i, d -> Tab(tab == i, { tab = i }, text = { Text(d.name) }) }
            Tab(tab == acTab, { tab = acTab }, text = { Text("Klima") })
        }
        if (tab == acTab) AcScreen(hasIr) { s -> transmit(LG_AC.hz, buildPattern(LG_AC, acFrame(s))) }
        else TvScreen(devices[tab], prefs, hasIr) { k -> transmit(devices[tab].protocol.hz, buildPattern(devices[tab].protocol, k.code)) }
    }
}

@Composable
fun TvScreen(d: Device, prefs: SharedPreferences, hasIr: Boolean, send: (Key) -> Unit) {
    var learned by remember(d.name) { mutableStateOf(loadKeys(prefs, d.name)) }
    var dialog by remember { mutableStateOf(false) }
    (d.keys + learned).chunked(2).forEach { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            row.forEach { k -> Button({ send(k) }, Modifier.weight(1f).height(64.dp), enabled = hasIr) { Text(k.label) } }
        }
    }
    OutlinedButton({ dialog = true }, Modifier.fillMaxWidth()) { Text("Öğren / tuş ekle") }
    if (dialog) {
        var label by remember { mutableStateOf("") }
        var hex by remember { mutableStateOf("") }
        val code = hex.trim().removePrefix("0x").toLongOrNull(16)
        AlertDialog(onDismissRequest = { dialog = false },
            title = { Text("Yeni tuş") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Telefonlar IR alıcısı içermez. Kodu uzaktan okumak için ESP32 + TSOP1838 gibi bir alıcı kullan " +
                     "veya marka kodunu IRDB listelerinden bul, 32 bit hex olarak yaz.")
                OutlinedTextField(label, { label = it.filter { c -> c != '=' && c != ';' } }, label = { Text("Tuş adı") })
                OutlinedTextField(hex, { hex = it }, label = { Text("Kod (hex, ör. E0E040BF)") }, isError = hex.isNotBlank() && code == null)
            } },
            confirmButton = { TextButton({
                if (label.isNotBlank() && code != null) {
                    saveKey(prefs, d.name, Key(label.trim(), code)); learned = loadKeys(prefs, d.name); dialog = false
                } }) { Text("Kaydet") } },
            dismissButton = { TextButton({ dialog = false }) { Text("Vazgeç") } })
    }
}

@Composable
fun AcScreen(hasIr: Boolean, send: (AcState) -> Unit) {
    var s by remember { mutableStateOf(AcState()) }
    fun update(n: AcState) { s = n; send(n) }   // her değişiklik tam durumu gönderir
    Text("${s.temp}°C", style = MaterialTheme.typography.displayMedium)
    Text("${modeNames[s.mode]} · Fan: ${fanNames[s.fan]}")
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button({ update(s.copy(temp = (s.temp - 1).coerceAtLeast(16))) }, Modifier.weight(1f), enabled = hasIr) { Text("Sıcaklık −") }
        Button({ update(s.copy(temp = (s.temp + 1).coerceAtMost(30))) }, Modifier.weight(1f), enabled = hasIr) { Text("Sıcaklık +") }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button({ update(s.copy(mode = (s.mode + 1) % modeNames.size)) }, Modifier.weight(1f), enabled = hasIr) { Text("Mod") }
        Button({ val f = fanNames.keys.sorted(); update(s.copy(fan = f[(f.indexOf(s.fan) + 1) % f.size])) },
            Modifier.weight(1f), enabled = hasIr) { Text("Fan") }
    }
    Button({ update(s.copy(on = !s.on)) }, Modifier.fillMaxWidth().height(56.dp), enabled = hasIr) { Text(if (s.on) "Kapat" else "Aç") }
}
