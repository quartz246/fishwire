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

private val Bg = Color(0xFF0F4C75)
private val Card = Color(0xFF17608F)
private val Mint = Color(0xFF8FE3F2)
private val Amber = Color(0xFFF5A25D)
private val Dim = Color(0xFFB5D3E6)
private val Red = Color(0xFFFF8A80)
private val Manrope = FontFamily(androidx.compose.ui.text.font.Font(R.font.manrope, FontWeight.ExtraBold))

class MainActivity : ComponentActivity() {
    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { Relay.startBle() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Wallet.load(this)
        Chain.load(this)
        Relay.start(this)
        if (!BleLink.allowed(this)) ask.launch(BleLink.permissions)
        setContent { MaterialTheme(colorScheme = darkColorScheme(primary = Mint, background = Bg, surface = Card)) { App() } }
    }
}

@Composable
fun App() {
    var tab by remember { mutableIntStateOf(0) }
    Scaffold(containerColor = Bg, bottomBar = {
        NavigationBar(containerColor = Card) {
            listOf("Send" to Icons.Filled.Send, "Nearby" to Icons.Filled.Hub, "Inbox" to Icons.Filled.Inbox, "Wallet" to Icons.Filled.AccountBalanceWallet)
                .forEachIndexed { i, (label, icon) ->
                    NavigationBarItem(selected = tab == i, onClick = { tab = i }, icon = { Icon(icon, label) }, label = { Text(label) },
                        colors = NavigationBarItemDefaults.colors(selectedIconColor = Bg, indicatorColor = Mint))
                }
        }
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(horizontal = 16.dp)) {
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Fishwire", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 24.sp, fontFamily = Manrope, letterSpacing = (-0.5).sp)
                Spacer(Modifier.width(8.dp))
                Text("pay with no signal", color = Dim, fontSize = 13.sp)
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
        Relay.online -> Triple(Mint, "You have data", if (Relay.shareData) "Relaying for $near phone${if (near == 1) "" else "s"} nearby · you earn on every delivery" else "Not relaying")
        data > 0 -> Triple(Mint, "No data · $data data relay${if (data > 1) "s" else ""} nearby", "Messages go out through them")
        Relay.dist < Relay.NO_ROUTE -> Triple(Amber, "No data · route ${Relay.dist} hops away", "Hops over Bluetooth / Wi-Fi to a phone with data")
        near > 0 -> Triple(Amber, "No data · $near phone${if (near > 1) "s" else ""} nearby", "No route to data yet. Messages are held and passed on")
        else -> Triple(Dim, "No data · nobody nearby", "Messages wait on your phone until someone comes near")
    }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Card).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Text(sub, color = Dim, fontSize = 13.sp)
        }
    }
}

@Composable
fun SendTab() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("hop", Context.MODE_PRIVATE) }
    var to by remember { mutableStateOf(prefs.getString("to", "") ?: "") }
    var body by remember { mutableStateOf("") }
    var speed by remember { mutableIntStateOf(1) }
    val fees = listOf("Patient" to "0.00005", "Normal" to "0.0001", "Fast" to "0.0002")
    Column {
        OutlinedTextField(to, { to = it.trim() }, label = { Text("To: wallet 0x… or private hop:…") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp))
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(body, { body = it }, label = { Text("Message") }, modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp))
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            fees.forEachIndexed { i, (n, f) -> FilterChip(selected = speed == i, onClick = { speed = i }, modifier = Modifier.weight(1f), colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Amber, selectedLabelColor = Bg, labelColor = Color.White), label = { Column { Text(n, fontSize = 13.sp); Text("$f OKB", fontSize = 11.sp, color = if (speed == i) Bg else Dim) } }) }
        }
        Text(if (Privacy.isPrivateAddress(to)) "🔒 Private: sent to a one-time address and encrypted. Relays and the chain can't see who gets it or what it says."
             else "Relays are paid only if the message arrives. No delivery, no charge.", color = if (Privacy.isPrivateAddress(to)) Mint else Dim, fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp))
        Button(onClick = {
            if ((to.length == 42 || Privacy.isPrivateAddress(to)) && body.isNotBlank()) {
                prefs.edit().putString("to", to).apply()
                Relay.send(to, body, Chain.wei(fees[speed].second)); body = ""
            }
        }, modifier = Modifier.fillMaxWidth().height(52.dp), colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Bg)) {
            Text(if (Relay.online) "Send" else "Send through the mesh", fontWeight = FontWeight.Bold)
        }
        var held by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) { while (true) { held = Relay.held().size; delay(1000) } }
        if (held > 0 && !Relay.online) OutlinedButton(onClick = { Relay.held().firstOrNull()?.let { SatLink.share(ctx, it) } }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Icon(Icons.Filled.SatelliteAlt, null); Spacer(Modifier.width(8.dp)); Text("Nobody near? Send by satellite messenger")
        }
        if (held > 0 && !Relay.online) OutlinedButton(onClick = { Relay.held().firstOrNull()?.let { Relay.beamSky(ctx, it) } }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Icon(Icons.Filled.RssFeed, null); Spacer(Modifier.width(8.dp)); Text("Sky beam to satellite (experimental)")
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
            val c = when (l.kind) { "send" -> Color.White; "hop" -> Amber; "chain" -> Mint; "pay" -> Mint; "warn" -> Red; else -> Dim }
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
            Text("Share my data as a relay", color = Color.White, modifier = Modifier.weight(1f))
            Switch(Relay.shareData, { Relay.shareData = it })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Act as if I have no data", color = Color.White, modifier = Modifier.weight(1f))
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
                        Text(p.name.ifBlank { Wallet.short(p.addr) }, color = Color.White)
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
            MsgCard("To ${Wallet.short(o.p.recipient)}", o.p.body, o.status)
        }
        Spacer(Modifier.height(12.dp))
        Text("Received", color = Dim, fontSize = 13.sp)
        if (Relay.inbox.isEmpty()) Text("Nothing received yet.", color = Dim)
        LazyColumn { items(Relay.inbox) { m -> MsgCard("From ${Wallet.short(m.from)} · ${m.hops} relays", m.body, m.status) } }
    }
}

@Composable
fun MsgCard(head: String, body: String, status: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(12.dp)).background(Card).padding(12.dp)) {
        Text(head, color = Dim, fontSize = 12.sp)
        Text(body, color = Color.White, fontSize = 15.sp)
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
        Text(Wallet.address, color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 13.sp, modifier = Modifier.clickable {
            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("address", Wallet.address)); note = "Address copied"
        })
        Spacer(Modifier.height(8.dp))
        Text("Your private address (share this to receive privately)", color = Dim, fontSize = 13.sp)
        val pa = remember { Privacy.myPrivateAddress() }
        Text(pa, color = Mint, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.clickable {
            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("private address", pa)); note = "Private address copied"
        })
        Spacer(Modifier.height(12.dp))
        Stat("Wallet", "$bal OKB"); Stat("Prepaid for messages", "$dep OKB"); Stat("Earned relaying", "$earned OKB")
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ scope.launch(Dispatchers.IO) { note = try { "Top-up sent ${Wallet.short(Chain.topUp(Chain.wei("0.001")))}" } catch (e: Exception) { "Top-up failed: ${e.message}" } } },
                colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Bg)) { Text("Prepay 0.001 OKB") }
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
        Text(k, color = Dim, modifier = Modifier.weight(1f)); Text(v, color = Color.White, fontWeight = FontWeight.SemiBold)
    }
}
