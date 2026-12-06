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
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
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

private val Green = Color(0xFF12805C)
private const val FEE = "0.0001"                     // relay fee, charged only when the payment arrives

@Composable
fun App() {
    var tab by remember { mutableIntStateOf(0) }
    Scaffold(containerColor = Bg, bottomBar = {
        NavigationBar(containerColor = Color.White) {
            listOf("Pay" to Icons.Filled.Send, "Earn" to Icons.Filled.Savings).forEachIndexed { i, (label, icon) ->
                NavigationBarItem(selected = tab == i, onClick = { tab = i }, icon = { Icon(icon, label) }, label = { Text(label, fontWeight = FontWeight.Bold) },
                    colors = NavigationBarItemDefaults.colors(selectedIconColor = Color.White, indicatorColor = Mint))
            }
        }
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(horizontal = 22.dp)) {
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(androidx.compose.ui.text.buildAnnotatedString { append("Fish"); pushStyle(androidx.compose.ui.text.SpanStyle(color = Mint)); append("wire"); pop() },
                    color = Ink, fontWeight = FontWeight.ExtraBold, fontSize = 28.sp, fontFamily = Manrope, letterSpacing = (-0.5).sp)
                Spacer(Modifier.weight(1f))
                StatusPill()
            }
            Spacer(Modifier.height(18.dp))
            if (tab == 0) PayTab() else EarnTab()
        }
    }
}

/** One short line about the connection. Long-press switches the test mode "act as if I have no data". */
@Composable
fun StatusPill() {
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1000); tick++ } }
    tick.let { }
    val near = Relay.peers.size
    val (color, text) = when {
        Relay.online -> Green to "Online"
        Relay.dist < Relay.NO_ROUTE -> Mint to "No data · relay nearby"
        near > 0 -> Amber to "No data · looking for a relay"
        else -> Dim to "No data · nobody nearby"
    }
    Row(Modifier.clip(RoundedCornerShape(50)).background(Card).pointerInput(Unit) { detectTapGestures(onLongPress = { Relay.dataOff = !Relay.dataOff }) }
        .padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(8.dp))
        Text(text, color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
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
fun PayTab() {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("hop", Context.MODE_PRIVATE) }
    if (!PayForm.loaded) { PayForm.to = prefs.getString("to", "") ?: ""; PayForm.loaded = true }
    var to by PayForm::to
    var note by PayForm::note
    var amount by PayForm::amount
    val private = Privacy.isPrivateAddress(to)
    Column {
        Text("Amount", color = Dim, fontSize = 14.sp)
        Row(verticalAlignment = Alignment.Bottom) {
            BasicTextField(amount, { amount = it.trim() }, singleLine = true, modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), cursorBrush = SolidColor(Mint),
                textStyle = TextStyle(color = Ink, fontSize = 54.sp, fontWeight = FontWeight.ExtraBold, fontFamily = Manrope, letterSpacing = (-1).sp))
            Text("OKB", color = Dim, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 10.dp))
        }
        HorizontalDivider(color = Color(0xFFD5DFEA))
        Spacer(Modifier.height(14.dp))
        OutlinedTextField(to, { to = it.trim(); prefs.edit().putString("to", to).apply() }, label = { Text("To") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            leadingIcon = { Icon(if (private) Icons.Filled.Lock else Icons.Filled.Person, null, tint = if (private) Mint else Dim) },
            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp), shape = RoundedCornerShape(14.dp))
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(note, { note = it }, label = { Text("Note") }, singleLine = true, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp))
        if (private) Text("Private. Only the receiver can see who was paid, and why.", color = Mint, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(14.dp))
        Button(onClick = {
            val wei = try { Chain.wei(amount) } catch (_: Exception) { null }
            if ((to.length == 42 || private) && wei != null && wei.signum() > 0) {
                prefs.edit().putString("to", to).apply()
                Relay.send(to, note, wei, Chain.wei(FEE)); note = ""
            }
        }, modifier = Modifier.fillMaxWidth().height(58.dp), shape = RoundedCornerShape(16.dp), colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Color.White)) {
            Text("Pay", fontWeight = FontWeight.ExtraBold, fontSize = 19.sp)
        }
        Text(if (Relay.online) "Fee $FEE OKB" else "No data needed. Fee $FEE OKB, only if it arrives.", color = Dim, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        Spacer(Modifier.height(18.dp))
        Relay.outbox.take(2).forEach { PaidRow(it) }
        Relay.inbox.take(2).forEach { m -> MoneyRow(true, "+${Chain.okb(BigInteger(m.amount))} OKB", m.body.removePrefix("🔒 ").ifBlank { "Payment" }, "Received", Green, m.body.startsWith("🔒")) }
    }
}

@Composable
fun PaidRow(o: Outgoing) {
    val amount = "${Chain.okb(BigInteger(o.p.amount))} OKB"
    when (o.status) {
        "delivered" -> MoneyRow(true, amount, o.note.ifBlank { "Payment" }, "Delivered · ${o.secs} s", Green, o.p.isPrivate)
        "waiting" -> MoneyRow(false, amount, o.note.ifBlank { "Payment" }, "Waiting for a phone nearby", Dim, o.p.isPrivate)
        else -> MoneyRow(false, amount, o.note.ifBlank { "Payment" }, "On its way…", Mint, o.p.isPrivate)
    }
}

@Composable
fun MoneyRow(done: Boolean, amount: String, note: String, status: String, statusColor: Color, private: Boolean) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp).clip(RoundedCornerShape(16.dp)).background(Color.White).padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(38.dp).clip(CircleShape).background(if (done) Color(0xFFE2F3EC) else Card), contentAlignment = Alignment.Center) {
            if (done) Icon(Icons.Filled.Check, null, tint = Green) else CircularProgressIndicator(Modifier.size(20.dp), color = Mint, strokeWidth = 2.5.dp)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(amount, color = Ink, fontWeight = FontWeight.ExtraBold, fontSize = 17.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (private) { Icon(Icons.Filled.Lock, null, tint = Dim, modifier = Modifier.size(13.dp)); Spacer(Modifier.width(4.dp)) }
                Text(note, color = Dim, fontSize = 13.sp, maxLines = 1)
            }
        }
        Text(status, color = statusColor, fontSize = 14.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun EarnTab() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var bal by remember { mutableStateOf("…") }
    var dep by remember { mutableStateOf("…") }
    var note by remember { mutableStateOf("") }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1000); tick++ } }
    tick.let { }
    suspend fun refresh() = withContext(Dispatchers.IO) {
        try { bal = Chain.okb(Chain.balance()); dep = Chain.okb(Chain.deposit()) } catch (_: Exception) { }
    }
    LaunchedEffect(Unit) { while (true) { refresh(); delay(6000) } }
    fun copy(label: String, v: String) { (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, v)); note = "$label copied" }
    val near = Relay.peers.size
    Column {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(if (Relay.shareData) Card else Color.White).padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (Relay.shareData) "Relay is on" else "Relay is off", color = Ink, fontWeight = FontWeight.ExtraBold, fontSize = 22.sp)
                Text(if (!Relay.shareData) "Turn it on to earn." else if (near == 0) "Carrying payments for people nearby." else "$near phone${if (near == 1) "" else "s"} nearby.", color = Dim, fontSize = 14.sp)
            }
            Switch(Relay.shareData, { Relay.shareData = it })
        }
        Spacer(Modifier.height(22.dp))
        Text("Earned", color = Dim, fontSize = 14.sp)
        Row(verticalAlignment = Alignment.Bottom) {
            Text(Chain.okb(Relay.earned), color = if (Relay.earned.signum() > 0) Green else Ink, fontSize = 54.sp, fontWeight = FontWeight.ExtraBold, fontFamily = Manrope, letterSpacing = (-1).sp)
            Spacer(Modifier.width(8.dp))
            Text("OKB", color = Dim, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 10.dp))
        }
        Spacer(Modifier.height(10.dp))
        Button({ scope.launch(Dispatchers.IO) { note = try { Chain.withdraw(); "Sent to your wallet" } catch (e: Exception) { "Nothing to withdraw yet" } } },
            modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp), colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Color.White)) { Text("Withdraw", fontWeight = FontWeight.ExtraBold, fontSize = 17.sp) }
        if (note.isNotBlank()) Text(note, color = Dim, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        Spacer(Modifier.height(22.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color.White).padding(18.dp)) {
            Stat("Wallet", "$bal OKB")
            Stat("Fishwire balance", "$dep OKB")
            OutlinedButton({ scope.launch(Dispatchers.IO) { note = try { Chain.topUp(Chain.wei("0.003")); "Added to your Fishwire balance" } catch (e: Exception) { "Not enough in your wallet" } } },
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp), shape = RoundedCornerShape(14.dp)) { Text("Add 0.003 OKB", fontWeight = FontWeight.Bold) }
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton({ copy("Address", Wallet.address) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp)) { Text("Copy address", fontWeight = FontWeight.Bold) }
            OutlinedButton({ copy("Private address", Privacy.myPrivateAddress()) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp)) { Icon(Icons.Filled.Lock, null, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text("Private", fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable
fun Stat(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(k, color = Dim, modifier = Modifier.weight(1f)); Text(v, color = Ink, fontWeight = FontWeight.Bold)
    }
}
