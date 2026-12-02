package com.example.healthdatacollector.feature.help

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.healthdatacollector.assistant.HelpDesk
import com.example.healthdatacollector.assistant.HelpRules
import com.example.healthdatacollector.assistant.Triage
import com.example.healthdatacollector.assistant.WhyTemplates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Assistant help screen: Tier 1 "Why am I seeing this?" for the current agent issue, a question
 * box (Tier 2: answered by the server's Gemini call, or handed off), and the KakaoTalk hand-off (Tier 3). Explanations
 * follow the phone language (Korean or English); buttons stay English like the rest of the app.
 * Never leaves the participant waiting: no answer within the study's timeout → hand-off.
 */
@Composable
fun HelpScreen(issue: String?, entry: String, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ko = remember { HelpDesk.korean() }
    var question by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Triage?>(null) }
    var answer by remember { mutableStateOf<String?>(null) }
    var handoffReason by remember { mutableStateOf<String?>(null) }
    var pendingRef by remember { mutableStateOf<com.google.firebase.firestore.DocumentReference?>(null) }
    var feedbackGiven by remember { mutableStateOf(false) }
    var noChannel by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        HelpDesk.refreshConfig(context)
        HelpDesk.log(context, "help_opened", issue, org.json.JSONObject().put("entry", entry))
    }

    fun handoff(cleaned: String?, from: String) {
        val opened = HelpDesk.openKakao(context, issue, cleaned, from)
        noChannel = !opened
        Toast.makeText(context, WhyTemplates.copied(ko), Toast.LENGTH_SHORT).show()
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Help", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f))
                    TextButton(onClick = onClose) { Text("Close") }
                }

                // ------------------------------------------------ Tier 1: instant explanation
                if (WhyTemplates.known(issue) && issue != "general") {
                    val why = WhyTemplates.get(issue, ko)
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Why am I seeing this?", style = MaterialTheme.typography.titleMedium)
                            Text(why.stopped, style = MaterialTheme.typography.bodyMedium)
                            Text(why.todo, style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            HelpDesk.fixIntent(context, issue)?.let { target ->
                                Button(onClick = {
                                    HelpDesk.onSettingsOpened(context, issue!!)
                                    try { context.startActivity(target) } catch (_: Exception) { }
                                    onClose()
                                }) { Text("Fix it") }
                            }
                        }
                    }
                } else {
                    Text(WhyTemplates.get("general", ko).let { it.stopped + " " + it.todo },
                        style = MaterialTheme.typography.bodyMedium)
                }

                // ------------------------------------------------ Tier 2: question (shadow)
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Ask a question", style = MaterialTheme.typography.titleMedium)
                        OutlinedTextField(
                            value = question,
                            onValueChange = { if (it.length <= HelpRules.MAX_CHARS) question = it },
                            placeholder = { Text(WhyTemplates.askHint(ko)) },
                            enabled = !checking && result == null,
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 3
                        )
                        Text("${question.length}/${HelpRules.MAX_CHARS}", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        when {
                            checking -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                Text("Checking…")
                            }
                            result == null -> Button(enabled = question.isNotBlank(), onClick = {
                                checking = true
                                scope.launch {
                                    val asked = withContext(Dispatchers.IO) { HelpDesk.ask(context.applicationContext, question, issue) }
                                    val ref = asked.pending
                                    if (ref != null) {
                                        // Tier 2: the server checks again and asks Gemini; never wait past the study's timeout.
                                        pendingRef = ref
                                        val reply = HelpDesk.awaitReply(context.applicationContext, ref)
                                        answer = reply.answer
                                        handoffReason = if (reply.answer == null) reply.reason else null
                                    } else {
                                        delay(400)   // brief progress so the hand-off does not flash
                                        handoffReason = asked.triage.reason
                                    }
                                    result = asked.triage; checking = false
                                }
                            }) { Text("Send") }
                            answer != null -> {
                                Text(answer!!, style = MaterialTheme.typography.bodyMedium)
                                Text(WhyTemplates.answerNote(ko), style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (!feedbackGiven) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { feedbackGiven = true; HelpDesk.feedback(context, pendingRef, true, issue) }) { Text("This helped") }
                                    OutlinedButton(onClick = {
                                        feedbackGiven = true
                                        HelpDesk.feedback(context, pendingRef, false, issue)
                                        handoff(result?.cleaned, "not_helpful")
                                    }) { Text("Still need help") }
                                } else Text(WhyTemplates.thanks(ko), style = MaterialTheme.typography.bodySmall)
                            }
                            else -> {
                                Text(WhyTemplates.handoff(ko, handoffReason ?: result!!.reason), style = MaterialTheme.typography.bodyMedium)
                                Button(onClick = { handoff(result?.cleaned, "question") }) { Text("Open KakaoTalk") }
                            }
                        }
                    }
                }

                // ------------------------------------------------ Tier 3: always available
                OutlinedButton(onClick = { handoff(result?.cleaned, "direct") }, modifier = Modifier.fillMaxWidth()) {
                    Text("Talk to the study team")
                }
                if (noChannel) {
                    Text(WhyTemplates.noChannel(ko), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
                Text(
                    if (ko) "질문, 휴대폰 모델, Android 버전, 문제 코드만 전송됩니다. 센서 데이터나 위치는 전송되지 않습니다."
                    else "Only your question, phone model, Android version and the issue code are sent. No sensor data or location.",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** Dashboard banner offering help when the participant looks stuck (at most once per issue per day). */
@Composable
fun HelpOfferBanner(issue: String, onHelp: () -> Unit, onDismiss: () -> Unit) {
    val ko = remember { HelpDesk.korean() }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(WhyTemplates.offer(ko), style = MaterialTheme.typography.titleSmall)
            Text(WhyTemplates.get(issue, ko).stopped, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onHelp) { Text("Get help") }
                TextButton(onClick = onDismiss) { Text("Dismiss") }
            }
        }
    }
}
