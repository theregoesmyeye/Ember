package com.lilithivey.ember

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Vibe presets. The chosen text lands in SOUL.md verbatim, so the
 *  user can read exactly what they signed Ember up for. */
object VibePresets {
    val presets = listOf(
        "Warm & casual" to "Direct, warm, casual. Talk like a person, not a press release.",
        "Direct & dry" to "Direct and dry, with a sardonic streak. No performative fluff, no pep talks.",
        "Playful" to "Playful and quick-witted. Humor welcome, competence mandatory.",
        "Calm & concise" to "Calm and concise. Few words, no drama, answers first.",
        "Custom" to ""
    )

    fun textFor(vibe: String, custom: String): String =
        if (vibe == "Custom") custom.trim().ifBlank { presets[0].second }
        else presets.firstOrNull { it.first == vibe }?.second ?: presets[0].second
}

/**
 * First-run setup: name, vibe, weather city, voice, model. Every step is
 * skippable, the whole thing is skippable, and Settings can re-run it.
 * Before v1.9 a fresh install inherited the developer's name, city,
 * and preferences, which is a lot of intimacy for a first launch.
 */
@Composable
fun OnboardingScreen(vm: ChatViewModel, online: Boolean) {
    var step by rememberSaveable { mutableIntStateOf(0) }
    var name by rememberSaveable { mutableStateOf(vm.profile.userName) }
    var vibe by rememberSaveable {
        mutableStateOf(vm.profile.vibe.ifBlank { VibePresets.presets[0].first })
    }
    var vibeCustom by rememberSaveable { mutableStateOf(vm.profile.vibeCustom) }
    var city by rememberSaveable { mutableStateOf(vm.profile.weatherCity) }
    var whisperId by rememberSaveable { mutableStateOf(vm.voiceStore.selected.id) }
    val whisperDownloading by vm.voiceStore.downloading.collectAsStateWithLifecycle()
    val whisperProgress by vm.voiceStore.progress.collectAsStateWithLifecycle()
    val hasModel by vm.modelStore.hasModel.collectAsStateWithLifecycle()
    val downloading by vm.downloading.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { vm.importModel(it) } }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(24.dp).imePadding()
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Ember setup", color = Amber, fontWeight = FontWeight.Bold, fontSize = 20.sp)
            TextButton(onClick = { vm.skipOnboarding() }) { Text("Skip setup") }
        }
        Text("Step ${step + 1} of 6", color = Muted, fontSize = 13.sp)
        Spacer(Modifier.height(20.dp))

        when (step) {
            0 -> {
                Text("Hi. I'm Ember.", color = Bone, fontWeight = FontWeight.Bold, fontSize = 22.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    "I run on this phone. The model lives here, thinks here, " +
                        "answers here. No cloud, no account, no subscription.\n\n" +
                        "Thirty seconds of setup makes me yours instead of a " +
                        "stranger's assistant with your name taped over it. " +
                        "Skip anything; Settings can re-run this later.",
                    color = Muted, fontSize = 15.sp
                )
            }
            1 -> {
                Text("What should I call you?", color = Bone, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("Your name") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Blank is fine. I'll call you \"User\" and judge silently.",
                    color = Muted, fontSize = 13.sp)
            }
            2 -> {
                Text("How should Ember talk?", color = Bone, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Spacer(Modifier.height(12.dp))
                VibePresets.presets.forEach { (label, _) ->
                    Row(Modifier.fillMaxWidth()) {
                        RadioButton(
                            selected = vibe == label, onClick = { vibe = label },
                            colors = RadioButtonDefaults.colors(selectedColor = Amber)
                        )
                        Text(label, color = Bone, fontSize = 15.sp,
                            modifier = Modifier.padding(top = 12.dp))
                    }
                }
                if (vibe == "Custom") {
                    OutlinedTextField(
                        value = vibeCustom, onValueChange = { vibeCustom = it },
                        label = { Text("Describe the vibe") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            3 -> {
                Text("Weather where?", color = Bone, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = city, onValueChange = { city = it },
                    label = { Text("City (e.g. Austin, TX)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Used only when you ask for weather. No location " +
                        "permission, no tracking; just a city name you typed. " +
                        "Blank means I'll ask each time, like a goldfish.",
                    color = Muted, fontSize = 13.sp
                )
            }
            4 -> {
                // Optional voice setup. Skip = Android recognizer for
                // now, Whisper later in Settings. Enabling is the only
                // path that asks for the microphone, and the model
                // downloads in the background while setup continues.
                val model = WhisperModel.byId(whisperId)
                val downloaded = vm.voiceStore.isDownloaded(model)
                Text("Talk to Ember?", color = Bone, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Voice input transcribes on this phone with Whisper — " +
                        "no audio leaves the device. Pick a model and it " +
                        "downloads in the background. Skip this and the mic " +
                        "uses Android's recognizer instead (which may use " +
                        "the network), or set Whisper up later in Settings.",
                    color = Muted, fontSize = 15.sp
                )
                Spacer(Modifier.height(12.dp))
                WhisperModel.entries.forEach { entry ->
                    Row(Modifier.fillMaxWidth()) {
                        RadioButton(
                            selected = whisperId == entry.id,
                            onClick = { whisperId = entry.id },
                            colors = RadioButtonDefaults.colors(selectedColor = Amber)
                        )
                        Column(Modifier.padding(top = 10.dp)) {
                            Text(
                                "${entry.label} · ~${entry.sizeMb} MB" +
                                    if (vm.voiceStore.isDownloaded(entry)) " · downloaded" else "",
                                color = Bone, fontSize = 15.sp, fontWeight = FontWeight.Bold
                            )
                            Text(entry.tradeoff, color = Muted, fontSize = 13.sp)
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                if (whisperDownloading != null) {
                    LinearProgressIndicator(
                        progress = { whisperProgress ?: 0f }, color = Amber,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        "Downloading Whisper ${whisperDownloading?.label} in the background… " +
                            "${((whisperProgress ?: 0f) * 100).toInt()}%. Keep going with setup.",
                        color = Muted, fontSize = 13.sp
                    )
                } else {
                    Button(
                        onClick = { vm.enableVoice(model) },
                        enabled = downloaded || online,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Amber, contentColor = Charcoal)
                    ) {
                        Text(when {
                            downloaded -> "Enable voice (${model.label})"
                            online -> "Enable + download ${model.label}"
                            else -> "Download (offline — later in Settings)"
                        })
                    }
                    Text(
                        "Enabling asks for microphone access now; skipping never does.",
                        color = Muted, fontSize = 13.sp
                    )
                }
            }
            else -> {
                Text("The brain", color = Bone, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    when {
                        hasModel -> "Model installed. We're in business."
                        downloading -> "Downloading in the background… finish setup anyway; she'll be here, and a notification will say when she's ready."
                        importing -> "Importing… copying gigabytes. Finish setup anyway."
                        online -> "Download Gemma 4 E2B (~2.9 GB, once) or import a .litertlm file you already have. Without a model I'm a very pretty paperweight."
                        else -> "You're offline, so no download right now. Import a .litertlm from storage, or finish setup and download later in Settings."
                    },
                    color = Muted, fontSize = 15.sp
                )
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { vm.downloadModel() },
                        enabled = online && !hasModel && !downloading && !importing,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Amber, contentColor = Charcoal)
                    ) {
                        Text(when {
                            downloading -> "Downloading…"
                            hasModel -> "Model installed"
                            online -> "Download E2B"
                            else -> "Download (offline)"
                        })
                    }
                    Button(
                        onClick = { importLauncher.launch(arrayOf("*/*")) },
                        enabled = !downloading && !importing,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Amber, contentColor = Charcoal)
                    ) { Text(if (importing) "Importing…" else "Import .litertlm") }
                }
            }
        }

        Spacer(Modifier.height(28.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            if (step > 0) TextButton(onClick = { step-- }) { Text("Back") }
            else Spacer(Modifier.width(1.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (step in 1..4) TextButton(onClick = { step++ }) { Text("Skip") }
                Button(
                    onClick = {
                        if (step < 5) step++
                        else vm.finishOnboarding(name, vibe, vibeCustom, city)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Amber, contentColor = Charcoal)
                ) { Text(if (step < 5) "Next" else "Finish setup") }
            }
        }
    }
}
