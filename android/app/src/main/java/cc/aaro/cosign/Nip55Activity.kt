package cc.aaro.cosign

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.aaro.cosign.Nip55Request.Stage
import cc.aaro.cosign.ui.CosignTheme
import cc.aaro.cosign.ui.Vault

/**
 * Android signer, when you need to say something (NIP-55's Intents): an app that isn't
 * connected yet, something destructive, or the first time an app wants your messages.
 * It opens over the app, asks once, answers, and closes. Everything else an app asks
 * goes to Nip55Provider and never opens this. What it asks and how it answers is the
 * Cosign library's [Nip55Request]; this draws it.
 */
class Nip55Activity : ComponentActivity() {
    private val request = Nip55Request(this)
    private val phone get() = request.phone
    private val label get() = request.label

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { CosignTheme { Sheet(request.stage.collectAsState().value) } }
        request.handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        request.handle(intent)
    }

    private fun reject() = request.reject()

    /** A yes, felt: the phone's confirm tick (the sheet closes a moment later, so this is the only sign it went through). */
    private fun confirm() {
        window.decorView.performHapticFeedback(if (android.os.Build.VERSION.SDK_INT >= 30) android.view.HapticFeedbackConstants.CONFIRM else android.view.HapticFeedbackConstants.KEYBOARD_TAP)
    }

    /** With several keys on this phone: which one this is about. */
    private fun whichKey() = if (request.several) ", as ${phone.label}" else ""

    @Composable
    private fun Sheet(s: Stage) {
        BackHandler { reject() }
        Box(Modifier.fillMaxSize().background(Vault.Scrim), contentAlignment = Alignment.BottomCenter) {
            Column(
                Modifier.fillMaxWidth().safeDrawingPadding().padding(12.dp)
                    .background(Vault.Surface, RoundedCornerShape(20.dp)).border(1.dp, Vault.Edge, RoundedCornerShape(20.dp)).padding(22.dp),
            ) {
                when (s) {
                    is Stage.Connect -> Ask(
                        "Let $label use your account?" + (if (request.several) " (${phone.label})" else ""),
                        (if (s.messages) "It can post, like and follow as you, and read and send your messages. " else "It can post, like and follow as you. ") +
                            "Anything destructive, like unfollowing everyone or deleting posts, comes to this phone first.",
                        "Remove it under Apps and sites in $appName any time.",
                        no = "Don't connect", yes = "Use it with $label",
                    ) { confirm(); request.connect() }
                    Stage.Dms -> Ask(
                        "Let $label read and send your messages?",
                        "It asked to encrypt or decrypt a message. Allow it once and it can do that from now on, until you remove it.",
                        null, no = "Not now", yes = "Allow",
                    ) { confirm(); request.allowDms() }
                    is Stage.Approve -> if (s.switch) SwitchAsk(s.what) else Ask(
                        cc.aaro.cosign.ui.question(s.what), "$label asked${whichKey()}.",
                        null,
                        no = "Don't", yes = "Yes", amber = true,
                    ) { confirm(); request.approve() }
                    is Stage.Switched -> Told("It has its own account now", s.text, "Done") { reject() }
                    is Stage.Moved -> Ask(
                        "$label is signing in again", s.text, null,
                        no = "Not now", yes = "Sign in with its own account",
                    ) { confirm(); request.signInMoved() }
                    is Stage.Working -> {
                        CircularProgressIndicator(color = Vault.Accent, modifier = Modifier.align(Alignment.CenterHorizontally))
                        Spacer(Modifier.height(14.dp))
                        Text(s.text, color = Vault.Muted, modifier = Modifier.align(Alignment.CenterHorizontally))
                    }
                    is Stage.Failed -> {
                        Text("Couldn't do that", style = MaterialTheme.typography.titleLarge, color = Vault.Text)
                        Spacer(Modifier.height(10.dp))
                        Text(s.text, style = MaterialTheme.typography.bodyMedium, color = Vault.Muted)
                        Spacer(Modifier.height(20.dp))
                        OutlinedButton({ reject() }, Modifier.fillMaxWidth().height(52.dp), border = BorderStroke(1.dp, Vault.Line)) { Text("Close", color = Vault.Text) }
                    }
                }
            }
        }
    }

    /**
     * An app on the main account changing your relay list or DM relays (Aaron, 2026-11-21): it is probably better on a
     * key of its own. Switch (the main button), let it change the main lists, or Don't (this change is refused, the app
     * stays connected).
     */
    @Composable
    private fun SwitchAsk(what: String) {
        Text("$label wants to control your relays", style = MaterialTheme.typography.titleLarge, color = Vault.Amber)
        Spacer(Modifier.height(10.dp))
        Text("Give it its own account, so it can't change your main one?", style = MaterialTheme.typography.titleMedium, color = Vault.Text)
        Spacer(Modifier.height(8.dp))
        Text("It asked to ${cc.aaro.cosign.ui.question(what).removeSuffix("?").replaceFirstChar { it.lowercase() }}${whichKey()}.", style = MaterialTheme.typography.bodyMedium, color = Vault.Muted)
        Spacer(Modifier.height(6.dp))
        Text("A plus: messages sent to your main account won't reach it, so it gets no spam meant for you.", style = MaterialTheme.typography.bodySmall, color = Vault.Muted)
        Spacer(Modifier.height(20.dp))
        Button({ confirm(); request.switchKey() }, Modifier.fillMaxWidth().height(52.dp), colors = ButtonDefaults.buttonColors(Vault.Accent, Vault.Ground)) {
            Text("Give it its own account", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton({ confirm(); request.approve() }, Modifier.fillMaxWidth().height(52.dp), border = BorderStroke(1.dp, Vault.Line)) {
            Text("Let it change my main lists", color = Vault.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton({ reject() }, Modifier.fillMaxWidth().height(52.dp), border = BorderStroke(1.dp, Vault.Line)) { Text("Don't", color = Vault.Text) }
    }

    @Composable
    private fun Told(title: String, body: String, button: String, onDone: () -> Unit) {
        Text(title, style = MaterialTheme.typography.titleLarge, color = Vault.Text)
        Spacer(Modifier.height(10.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = Vault.Muted)
        Spacer(Modifier.height(20.dp))
        Button(onDone, Modifier.fillMaxWidth().height(52.dp), colors = ButtonDefaults.buttonColors(Vault.Accent, Vault.Ground)) { Text(button) }
    }

    @Composable
    private fun Ask(title: String, body: String, small: String?, no: String, yes: String, amber: Boolean = false, onYes: () -> Unit) {
        Text(title, style = MaterialTheme.typography.titleLarge, color = if (amber) Vault.Amber else Vault.Text)
        Spacer(Modifier.height(10.dp))
        Text(body, style = if (amber) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium, color = if (amber) Vault.Text else Vault.Muted)
        small?.let { Spacer(Modifier.height(6.dp)); Text(it, style = MaterialTheme.typography.bodySmall, color = Vault.Muted) }
        Spacer(Modifier.height(20.dp))
        // Declining is never the weaker control; the affirmative one says what it does.
        OutlinedButton({ reject() }, Modifier.fillMaxWidth().height(52.dp), border = BorderStroke(1.dp, Vault.Line)) { Text(no, color = Vault.Text) }
        Spacer(Modifier.height(10.dp))
        Button(onYes, Modifier.fillMaxWidth().height(52.dp), colors = ButtonDefaults.buttonColors(if (amber) Vault.Amber else Vault.Accent, Vault.Ground)) {
            Text(yes, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
