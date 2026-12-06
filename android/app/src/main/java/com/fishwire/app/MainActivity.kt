package com.fishwire.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigInteger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Bg = Color(0xFFF7F9FC)      // near-white page
private val Card = Color(0xFFE8F1FA)    // light blue panels
private val Mint = Color(0xFF1F6FB2)    // the brand blue
private val Amber = Color(0xFF3D9BE0)   // lighter blue for in-progress states
private val Dim = Color(0xFF5B6B7E)     // slate for secondary text
private val Red = Color(0xFFC62828)
private val Ink = Color(0xFF0B2540)     // navy for main text
@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
private val Manrope = FontFamily(androidx.compose.ui.text.font.Font(R.font.manrope, FontWeight.ExtraBold,
    variationSettings = androidx.compose.ui.text.font.FontVariation.Settings(androidx.compose.ui.text.font.FontVariation.weight(800))))

class MainActivity : ComponentActivity() {
    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { Relay.startBle() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Wallet.load(this)
        Chain.load(this)
        Relay.start(this)
        val need = (BleLink.permissions.toList() + (if (android.os.Build.VERSION.SDK_INT >= 33) listOf(android.Manifest.permission.POST_NOTIFICATIONS) else emptyList()))
            .filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) ask.launch(need.toTypedArray())
        try { RelayService.start(this) } catch (_: Exception) {}
        setContent { MaterialTheme(colorScheme = lightColorScheme(primary = Mint, onPrimary = Color.White, background = Bg, onBackground = Ink, surface = Color.White, onSurface = Ink,
            surfaceVariant = Card, onSurfaceVariant = Dim, outline = Color(0xFFB8C7D9), secondaryContainer = Card, onSecondaryContainer = Ink)) { App() } }
    }
}

@Composable
fun App() {
    var tab by remember { mutableIntStateOf(0) }
    Scaffold(containerColor = Bg, bottomBar = {
        NavigationBar(containerColor = Color.White) {
            listOf("Pay" to Icons.Filled.Send, "Nearby" to Icons.Filled.Hub, "Inbox" to Icons.Filled.Inbox, "Wallet" to Icons.Filled.AccountBalanceWallet)
                .forEachIndexed { i, (label, icon) ->
                    NavigationBarItem(selected = tab == i, onClick = { tab = i }, icon = { Icon(icon, label) }, label = { Text(label) },
                        colors = NavigationBarItemDefaults.colors(selectedIconColor = Color.White, indicatorColor = Mint))
                }
        }
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(horizontal = 16.dp)) {
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(androidx.compose.ui.text.buildAnnotatedString { append("Fish"); pushStyle(androidx.compose.ui.text.SpanStyle(color = Mint)); append("wire"); pop() },
                    color = Ink, fontWeight = FontWeight.ExtraBold, fontSize = 26.sp, fontFamily = Manrope, letterSpacing = (-0.5).sp)
                Spacer(Modifier.width(8.dp))
                Text("pay without data", color = Dim, fontSize = 13.sp)
            }
            Spacer(Modifier.height(8.dp))
            StatusBar()
            Spacer(Modifier.height(12.dp))
            when (tab) { 0 -> SendTab(); 1 -> NearbyTab(); 2 -> InboxTab(); else -> WalletTab() }
        }
    }
}

@Composable
fun StatusBar() {
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1000); tick++ } }
    tick.let { }
    val near = Relay.peers.size
    val data = Relay.nearbyData()
    val (color, title, sub) = when {
        Relay.online && Relay.shareData -> Triple(Mint, "Relay on · earning", (if (near == 0) "Ready to carry payments" else "$near phone${if (near == 1) "" else "s"} nearby") + " · earned ${Chain.okb(Relay.earned)} OKB")
        Relay.online -> Triple(Dim, "You have data", "Relay is off")
        data > 0 -> Triple(Mint, "No data · $data data relay${if (data > 1) "s" else ""} nearby", "Messages go out through them")
        Relay.dist < Relay.NO_ROUTE -> Triple(Amber, "No data · route ${Relay.dist} hops away", "Hops over Bluetooth / Wi-Fi to a phone with data")
        near > 0 -> Triple(Amber, "No data · $near phone${if (near > 1) "s" else ""} nearby", "No route to data yet. Messages are held and passed on")
        else -> Triple(Dim, "No data · nobody nearby", "Messages wait on your phone until someone comes near")
    }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Card).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Text(sub, color = Dim, fontSize = 13.sp)
        }
    }
}

/** The pay form lives outside the screen so it survives switching tabs. */
object PayForm {
    var to by mutableStateOf("")
    var amount by mutableStateOf("0.001")
    var note by mutableStateOf("")
    var loaded = false
}

@Composable
fun SendTab() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("hop", Context.MODE_PRIVATE) }
    if (!PayForm.loaded) { PayForm.to = prefs.getString("to", "") ?: ""; PayForm.loaded = true }
    var to by PayForm::to
    var body by PayForm::note
    var amount by PayForm::amount
    var speed by remember { mutableIntStateOf(1) }
    val fees = listOf("Patient" to "0.00005", "Normal" to "0.0001", "Fast" to "0.0002")
    val private = Privacy.isPrivateAddress(to)
    Column {
        OutlinedTextField(to, { to = it.trim(); prefs.edit().putString("to", to).apply() }, label = { Text("Pay to: wallet 0x… or private hop:…") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp))
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(amount, { amount = it.trim() }, label = { Text("Amount (OKB)") }, singleLine = true, modifier = Modifier.weight(1f),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal),
                textStyle = LocalTextStyle.current.copy(fontWeight = FontWeight.Bold, fontSize = 18.sp))
            OutlinedTextField(body, { body = it }, label = { Text("Note") }, singleLine = true, modifier = Modifier.weight(1.6f))
        }
        Spacer(Modifier.height(8.dp))
        Text("Relay fee", color = Dim, fontSize = 12.sp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            fees.forEachIndexed { i, (n, f) -> FilterChip(selected = speed == i, onClick = { speed = i }, modifier = Modifier.weight(1f), colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Mint, selectedLabelColor = Color.White, labelColor = Ink), label = { Column { Text(n, fontSize = 13.sp); Text("$f OKB", fontSize = 11.sp, color = if (speed == i) Color.White else Dim) } }) }
        }
        Text(if (private) "🔒 Private: one-time address, note encrypted. Relays can't see who you pay or what you wrote."
             else "The money moves only when the receiver signs. No delivery, no charge.", color = if (private) Mint else Dim, fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp))
        Button(onClick = {
            val wei = try { Chain.wei(amount) } catch (_: Exception) { null }
            if ((to.length == 42 || private) && wei != null && wei.signum() >= 0) {
                prefs.edit().putString("to", to).apply()
                Relay.send(to, body, wei, Chain.wei(fees[speed].second)); body = ""
            }
        }, modifier = Modifier.fillMaxWidth().height(52.dp), colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Color.White)) {
            Text(if (Relay.online) "Pay" else "Pay through the mesh", fontWeight = FontWeight.Bold)
        }
        var held by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) { while (true) { held = Relay.held().size; delay(1000) } }
        if (held > 0 && !Relay.online) OutlinedButton(onClick = { Relay.held().firstOrNull()?.let { SatLink.share(ctx, it) } }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Icon(Icons.Filled.SatelliteAlt, null); Spacer(Modifier.width(8.dp)); Text("Nobody near? Send by satellite text")
        }
        Spacer(Modifier.height(12.dp))
        Text("Activity", color = Dim, fontSize = 13.sp)
        Feed()
    }
}

@Composable
fun Feed() {
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    LazyColumn(Modifier.fillMaxSize()) {
        items(Relay.log) { l ->
            val c = when (l.kind) { "send" -> Ink; "hop" -> Amber; "chain" -> Mint; "pay" -> Color(0xFF12805C); "warn" -> Red; else -> Dim }
            Row(Modifier.padding(vertical = 4.dp)) {
                Text(fmt.format(Date(l.at)), color = Dim, fontSize = 11.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(62.dp))
                Text(l.text, color = c, fontSize = 13.sp)
            }
        }
    }
}

@Composable
fun NearbyTab() {
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1000); tick++ } }
    tick.let { }
    val list = Relay.peers.values.sortedBy { it.dist }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Share my data as a relay", color = Ink, modifier = Modifier.weight(1f))
            Switch(Relay.shareData, { Relay.shareData = it })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Act as if I have no data", color = Ink, modifier = Modifier.weight(1f))
            Switch(Relay.dataOff, { Relay.dataOff = it })
        }
        Spacer(Modifier.height(8.dp))
        if (list.isEmpty()) Text("No phones nearby yet. Bluetooth and Wi-Fi are searching.", color = Dim)
        LazyColumn {
            items(list) { p ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(12.dp)).background(Card).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (p.dist == 0) Icons.Filled.CellTower else Icons.Filled.PhoneAndroid, null, tint = if (p.dist == 0) Mint else Amber)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(p.name.ifBlank { Wallet.short(p.addr) }, color = Ink)
                        Text(Wallet.short(p.addr), color = Dim, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    }
                    Text(when { p.dist == 0 && p.sat -> "has data · satellite"; p.dist == 0 -> "has data"; p.dist >= Relay.NO_ROUTE -> "no route"; else -> "${p.dist} hops to data" },
                        color = if (p.dist == 0) Mint else Dim, fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
fun InboxTab() {
    Column {
        Text("Sent", color = Dim, fontSize = 13.sp)
        if (Relay.outbox.isEmpty()) Text("Nothing sent yet.", color = Dim)
        Relay.outbox.take(5).forEach { o ->
            MsgCard("To ${Wallet.short(o.p.recipient)} · ${Chain.okb(java.math.BigInteger(o.p.amount))} OKB", o.p.body, o.status)
        }
        Spacer(Modifier.height(12.dp))
        Text("Received", color = Dim, fontSize = 13.sp)
        if (Relay.inbox.isEmpty()) Text("Nothing received yet.", color = Dim)
        LazyColumn { items(Relay.inbox) { m -> MsgCard("From ${Wallet.short(m.from)} · +${Chain.okb(java.math.BigInteger(m.amount))} OKB · ${m.hops} relay${if (m.hops == 1) "" else "s"}", m.body, m.status) } }
    }
}

@Composable
fun MsgCard(head: String, body: String, status: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(12.dp)).background(Card).padding(12.dp)) {
        Text(head, color = Dim, fontSize = 12.sp)
        Text(body, color = Ink, fontSize = 15.sp)
        Text(status, color = Mint, fontSize = 12.sp)
    }
}

@Composable
fun WalletTab() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var bal by remember { mutableStateOf("…") }
    var dep by remember { mutableStateOf("…") }
    var earned by remember { mutableStateOf("…") }
    var note by remember { mutableStateOf("") }
    suspend fun refresh() = withContext(Dispatchers.IO) {
        try { bal = Chain.okb(Chain.balance()); dep = Chain.okb(Chain.deposit()); earned = Chain.okb(Chain.earned()) } catch (e: Exception) { note = "Offline: ${e.message?.take(60)}" }
    }
    LaunchedEffect(Unit) { while (true) { refresh(); delay(10_000) } }
    Column {
        Text("Your address", color = Dim, fontSize = 13.sp)
        Text(Wallet.address, color = Ink, fontFamily = FontFamily.Monospace, fontSize = 13.sp, modifier = Modifier.clickable {
            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("address", Wallet.address)); note = "Address copied"
        })
        Spacer(Modifier.height(8.dp))
        Text("Your private address (share this to receive privately)", color = Dim, fontSize = 13.sp)
        val pa = remember { Privacy.myPrivateAddress() }
        Text(pa, color = Mint, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.clickable {
            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("private address", pa)); note = "Private address copied"
        })
        Spacer(Modifier.height(12.dp))
        Stat("Wallet", "$bal OKB"); Stat("Fishwire balance (pays offline)", "$dep OKB"); Stat("Earned relaying", "$earned OKB")
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ scope.launch(Dispatchers.IO) { note = try { "Top-up sent ${Wallet.short(Chain.topUp(Chain.wei("0.003")))}" } catch (e: Exception) { "Top-up failed: ${e.message}" } } },
                colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Color.White)) { Text("Add 0.003 OKB") }
            OutlinedButton({ scope.launch(Dispatchers.IO) { note = try { "Withdraw sent ${Wallet.short(Chain.withdraw())}" } catch (e: Exception) { "Withdraw failed: ${e.message}" } } }) { Text("Withdraw earnings") }
        }
        if (note.isNotBlank()) Text(note, color = Dim, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(12.dp))
        Text("Escrow ${Wallet.short(Chain.escrow)} on X Layer · payouts decided by a TapeOut circuit", color = Dim, fontSize = 12.sp)
    }
}

@Composable
fun Stat(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(k, color = Dim, modifier = Modifier.weight(1f)); Text(v, color = Ink, fontWeight = FontWeight.SemiBold)
    }
}
