package me.rerere.rikkahub.ui.pages.setting

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Stop
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
import me.rerere.rikkahub.data.qq.QqBotConfig
import me.rerere.rikkahub.data.qq.QqBotGateway
import me.rerere.rikkahub.data.qq.QqBotPreferences
import me.rerere.rikkahub.data.qq.QqConnectionState
import me.rerere.rikkahub.data.qq.QqOfficialIntentsPreset
import me.rerere.rikkahub.data.qq.QqProtocolMode
import me.rerere.rikkahub.data.qq.parseQqWhitelist
import me.rerere.rikkahub.service.QqBotHealthWorker
import me.rerere.rikkahub.service.QqBotService
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject

@Composable
fun SettingQqPage() {
    val prefs: QqBotPreferences = koinInject()
    val gateway: QqBotGateway = koinInject()
    val cfg by prefs.flow.collectAsStateWithLifecycle(initialValue = QqBotConfig())
    val rtStatus by gateway.status.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val invalidConfigToast = stringResource(R.string.setting_page_qq_invalid_config_toast)

    var wsUrlText by remember(cfg.oneBotWsUrl) { mutableStateOf(cfg.oneBotWsUrl) }
    var obTokenText by remember(cfg.oneBotAccessToken) { mutableStateOf(cfg.oneBotAccessToken) }
    var obTokenVisible by remember { mutableStateOf(false) }
    var revPortText by remember(cfg.oneBotReversePort) { mutableStateOf(cfg.oneBotReversePort.toString()) }
    var revPathText by remember(cfg.oneBotReversePath) { mutableStateOf(cfg.oneBotReversePath) }

    var appIdText by remember(cfg.officialAppId) { mutableStateOf(cfg.officialAppId) }
    var appSecretText by remember(cfg.officialAppSecret) { mutableStateOf(cfg.officialAppSecret) }
    var secretVisible by remember { mutableStateOf(false) }

    var whitelistText by remember(cfg.whitelist) { mutableStateOf(cfg.whitelist.sorted().joinToString(",")) }
    var defaultChatText by remember(cfg.defaultChatKey) { mutableStateOf(cfg.defaultChatKey.orEmpty()) }
    var verifying by remember { mutableStateOf(false) }

    val rejected = remember(rtStatus, cfg.whitelist) { QqBotService.RejectedSenderLog.latest() }

    fun startService() {
        scope.launch {
            prefs.update { it.copy(enabled = true) }
            QqBotService.start(context)
            QqBotHealthWorker.schedule(context)
        }
    }

    fun stopService() {
        scope.launch {
            prefs.update { it.copy(enabled = false) }
            QqBotService.stop(context)
            QqBotHealthWorker.cancel(context)
        }
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.setting_page_qq)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    if (!cfg.enabled && !cfg.hasValidEndpoint) {
                        toaster.show(invalidConfigToast)
                        return@ExtendedFloatingActionButton
                    }
                    if (cfg.enabled) stopService() else startService()
                },
                icon = {
                    Icon(
                        imageVector = if (cfg.enabled) HugeIcons.Stop else HugeIcons.Play,
                        contentDescription = null,
                    )
                },
                text = {
                    Text(
                        if (cfg.enabled) stringResource(R.string.setting_page_qq_stop)
                        else stringResource(R.string.setting_page_qq_start)
                    )
                },
                containerColor = if (cfg.enabled) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.primaryContainer
                },
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Live status + Protocol mode selector
            item {
                CardGroup(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                ) {
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_qq_status_title)) },
                        supportingContent = {
                            val statusText = buildString {
                                append(
                                    if (cfg.enabled && QqBotService.isRunning) {
                                        rtStatus.state.name
                                    } else if (cfg.enabled) {
                                        stringResource(R.string.setting_page_telegram_status_starting)
                                    } else {
                                        stringResource(R.string.setting_page_telegram_status_stopped)
                                    }
                                )
                                if (rtStatus.detail.isNotBlank() && cfg.enabled) {
                                    append(" · ").append(rtStatus.detail)
                                }
                                if (!rtStatus.selfId.isNullOrBlank()) {
                                    append("\nID: ${rtStatus.selfId}")
                                    if (!rtStatus.selfName.isNullOrBlank()) {
                                        append(" (${rtStatus.selfName})")
                                    }
                                }
                            }
                            Text(
                                text = statusText,
                                color = when {
                                    rtStatus.state == QqConnectionState.CONNECTED -> MaterialTheme.colorScheme.primary
                                    rtStatus.state == QqConnectionState.ERROR -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_qq_protocol_mode)) },
                        supportingContent = {
                            Column {
                                Text(stringResource(R.string.setting_page_qq_protocol_mode_desc))
                                val modes = listOf(
                                    QqProtocolMode.ONEBOT_FORWARD_WS to stringResource(R.string.setting_page_qq_mode_forward_ws),
                                    QqProtocolMode.ONEBOT_REVERSE_WS to stringResource(R.string.setting_page_qq_mode_reverse_ws),
                                    QqProtocolMode.OFFICIAL_BOT to stringResource(R.string.setting_page_qq_mode_official),
                                )
                                SingleChoiceSegmentedButtonRow(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp),
                                ) {
                                    modes.forEachIndexed { idx, (mode, label) ->
                                        SegmentedButton(
                                            shape = SegmentedButtonDefaults.itemShape(index = idx, count = modes.size),
                                            selected = cfg.protocolMode == mode,
                                            onClick = {
                                                scope.launch { prefs.update { it.copy(protocolMode = mode) } }
                                            },
                                            enabled = !cfg.enabled,
                                        ) {
                                            Text(
                                                text = label,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.labelSmall,
                                            )
                                        }
                                    }
                                }
                            }
                        },
                    )
                }
            }

            // Protocol-specific configuration card
            item {
                CardGroup(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                ) {
                    when (cfg.protocolMode) {
                        QqProtocolMode.ONEBOT_FORWARD_WS -> {
                            item(
                                headlineContent = { Text(stringResource(R.string.setting_page_qq_ob_ws_url)) },
                                supportingContent = { Text(stringResource(R.string.setting_page_qq_ob_ws_url_desc)) },
                                trailingContent = {
                                    QqTextField(
                                        value = wsUrlText,
                                        onValueChange = { v ->
                                            wsUrlText = v.trim()
                                            scope.launch { prefs.update { it.copy(oneBotWsUrl = wsUrlText) } }
                                        },
                                        enabled = !cfg.enabled,
                                        widthDp = 210,
                                    )
                                },
                            )
                            item(
                                headlineContent = { Text(stringResource(R.string.setting_page_qq_ob_token)) },
                                supportingContent = { Text(stringResource(R.string.setting_page_qq_ob_token_desc)) },
                                trailingContent = {
                                    QqSecretField(
                                        value = obTokenText,
                                        visible = obTokenVisible,
                                        onToggleVisible = { obTokenVisible = !obTokenVisible },
                                        onValueChange = { v ->
                                            obTokenText = v.trim()
                                            scope.launch { prefs.update { it.copy(oneBotAccessToken = obTokenText) } }
                                        },
                                        enabled = !cfg.enabled,
                                    )
                                },
                            )
                            item(
                                headlineContent = { Text(stringResource(R.string.setting_page_qq_ob_group_at)) },
                                supportingContent = { Text(stringResource(R.string.setting_page_qq_ob_group_at_desc)) },
                                trailingContent = {
                                    Switch(
                                        checked = cfg.oneBotGroupRequireAt,
                                        onCheckedChange = { checked ->
                                            scope.launch { prefs.update { it.copy(oneBotGroupRequireAt = checked) } }
                                        },
                                    )
                                },
                            )
                        }

                        QqProtocolMode.ONEBOT_REVERSE_WS -> {
                            item(
                                headlineContent = { Text(stringResource(R.string.setting_page_qq_ob_rev_port)) },
                                supportingContent = { Text(stringResource(R.string.setting_page_qq_ob_rev_port_desc)) },
                                trailingContent = {
                                    QqTextField(
                                        value = revPortText,
                                        onValueChange = { v ->
                                            val cleaned = v.filter { it.isDigit() }.take(5)
                                            revPortText = cleaned
                                            val p = cleaned.toIntOrNull()
                                            if (p != null && p in 1024..65535) {
                                                scope.launch { prefs.update { it.copy(oneBotReversePort = p) } }
                                            }
                                        },
                                        enabled = !cfg.enabled,
                                        widthDp = 110,
                                        keyboardType = KeyboardType.Number,
                                    )
                                },
                            )
                            item(
                                headlineContent = { Text(stringResource(R.string.setting_page_qq_ob_rev_path)) },
                                supportingContent = { Text(stringResource(R.string.setting_page_qq_ob_rev_path_desc)) },
                                trailingContent = {
                                    QqTextField(
                                        value = revPathText,
                                        onValueChange = { v ->
                                            revPathText = v.trim()
                                            scope.launch {
                                                prefs.update {
                                                    it.copy(oneBotReversePath = revPathText.ifBlank { "/" })
                                                }
                                            }
                                        },
                                        enabled = !cfg.enabled,
                                        widthDp = 180,
                                    )
                                },
                            )
                            item(
                                headlineContent = { Text(stringResource(R.string.setting_page_qq_ob_token)) },
                                supportingContent = { Text(stringResource(R.string.setting_page_qq_ob_token_desc)) },
                                trailingContent = {
                                    QqSecretField(
                                        value = obTokenText,
                                        visible = obTokenVisible,
                                        onToggleVisible = { obTokenVisible = !obTokenVisible },
                                        onValueChange = { v ->
                                            obTokenText = v.trim()
                                            scope.launch { prefs.update { it.copy(oneBotAccessToken = obTokenText) } }
                                        },
                                        enabled = !cfg.enabled,
                                    )
                                },
                            )
                            item(
                                headlineContent = { Text(stringResource(R.string.setting_page_qq_ob_group_at)) },
                                supportingContent = { Text(stringResource(R.string.setting_page_qq_ob_group_at_desc)) },
                                trailingContent = {
                                    Switch(
                                        checked = cfg.oneBotGroupRequireAt,
                                        onCheckedChange = { checked ->
                                            scope.launch { prefs.update { it.copy(oneBotGroupRequireAt = checked) } }
                                        },
                                    )
                                },
                            )
                        }

                        QqProtocolMode.OFFICIAL_BOT -> {
                            item(
                                headlineContent = { Text(stringResource(R.string.setting_page_qq_official_appid)) },
                                trailingContent = {
                                    QqTextField(
                                        value = appIdText,
                                        onValueChange = { v ->
                                            appIdText = v.trim()
                                            scope.launch { prefs.update { it.copy(officialAppId = appIdText) } }
                                        },
                                        enabled = !cfg.enabled,
                                        widthDp = 200,
                                        keyboardType = KeyboardType.Number,
                                    )
                                },
                            )
                            item(
                                headlineContent = { Text(stringResource(R.string.setting_page_qq_official_secret)) },
                                trailingContent = {
                                    QqSecretField(
                                        value = appSecretText,
                                        visible = secretVisible,
                                        onToggleVisible = { secretVisible = !secretVisible },
                                        onValueChange = { v ->
                                            appSecretText = v.trim()
                                            scope.launch { prefs.update { it.copy(officialAppSecret = appSecretText) } }
                                        },
                                        enabled = !cfg.enabled,
                                    )
                                },
                            )
                            item(
                                headlineContent = { Text(stringResource(R.string.setting_page_qq_official_sandbox)) },
                                supportingContent = { Text(stringResource(R.string.setting_page_qq_official_sandbox_desc)) },
                                trailingContent = {
                                    Switch(
                                        checked = cfg.officialSandbox,
                                        onCheckedChange = { checked ->
                                            scope.launch { prefs.update { it.copy(officialSandbox = checked) } }
                                        },
                                        enabled = !cfg.enabled,
                                    )
                                },
                            )
                            item(
                                headlineContent = { Text(stringResource(R.string.setting_page_qq_official_intents)) },
                                supportingContent = {
                                    val presets = listOf(
                                        QqOfficialIntentsPreset.GROUP_AND_C2C to stringResource(R.string.setting_page_qq_intent_group_c2c),
                                        QqOfficialIntentsPreset.GROUP_C2C_AND_GUILD to stringResource(R.string.setting_page_qq_intent_all),
                                        QqOfficialIntentsPreset.GUILD_ONLY to stringResource(R.string.setting_page_qq_intent_guild),
                                    )
                                    SingleChoiceSegmentedButtonRow(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 8.dp),
                                    ) {
                                        presets.forEachIndexed { idx, (preset, label) ->
                                            SegmentedButton(
                                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = presets.size),
                                                selected = cfg.officialIntentsPreset == preset,
                                                onClick = {
                                                    scope.launch { prefs.update { it.copy(officialIntentsPreset = preset) } }
                                                },
                                                enabled = !cfg.enabled,
                                            ) {
                                                Text(
                                                    text = label,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    style = MaterialTheme.typography.labelSmall,
                                                )
                                            }
                                        }
                                    }
                                },
                            )
                            item(
                                headlineContent = {
                                    Row(modifier = Modifier.fillMaxWidth()) {
                                        Button(
                                            enabled = !verifying && cfg.officialAppId.isNotBlank() && cfg.officialAppSecret.isNotBlank(),
                                            onClick = {
                                                verifying = true
                                                scope.launch {
                                                    val res = runCatching { gateway.verifyOfficialCredentials() }
                                                    verifying = false
                                                    res.onSuccess { me ->
                                                        val name = me["username"]?.jsonPrimitive?.contentOrNull
                                                            ?: me["id"]?.jsonPrimitive?.contentOrNull
                                                            ?: "OK"
                                                        toaster.show(context.getString(R.string.setting_page_qq_verify_ok, name))
                                                    }.onFailure { err ->
                                                        toaster.show(
                                                            context.getString(
                                                                R.string.setting_page_qq_verify_failed,
                                                                err.message ?: err::class.simpleName ?: "error",
                                                            )
                                                        )
                                                    }
                                                }
                                            },
                                        ) {
                                            Text(stringResource(R.string.setting_page_qq_verify_official))
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            // Whitelist & Routing card
            item {
                CardGroup(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                ) {
                    if (rejected != null) {
                        item(
                            headlineContent = {
                                Text(
                                    stringResource(
                                        R.string.setting_page_qq_rejected_banner,
                                        rejected.senderId,
                                        rejected.chatKey,
                                    )
                                )
                            },
                            trailingContent = {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            prefs.update { it.copy(whitelist = it.whitelist + rejected.senderId) }
                                            QqBotService.RejectedSenderLog.clear()
                                        }
                                    },
                                ) {
                                    Text(stringResource(R.string.setting_page_qq_add_rejected))
                                }
                            },
                        )
                    }
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_qq_whitelist)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_qq_whitelist_desc)) },
                        trailingContent = {
                            QqTextField(
                                value = whitelistText,
                                onValueChange = { v ->
                                    whitelistText = v
                                    val parsed = parseQqWhitelist(v)
                                    scope.launch { prefs.update { it.copy(whitelist = parsed) } }
                                },
                                enabled = true,
                                widthDp = 210,
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_qq_allow_all)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_qq_allow_all_desc)) },
                        trailingContent = {
                            Switch(
                                checked = cfg.allowAll,
                                onCheckedChange = { checked ->
                                    scope.launch { prefs.update { it.copy(allowAll = checked) } }
                                },
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_qq_default_chat)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_qq_default_chat_desc)) },
                        trailingContent = {
                            QqTextField(
                                value = defaultChatText,
                                onValueChange = { v ->
                                    defaultChatText = v.trim()
                                    scope.launch {
                                        prefs.update {
                                            it.copy(defaultChatKey = defaultChatText.ifBlank { null })
                                        }
                                    }
                                },
                                enabled = true,
                                widthDp = 190,
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_qq_stream_screenshots)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_qq_stream_screenshots_desc)) },
                        trailingContent = {
                            Switch(
                                checked = cfg.streamScreenshots,
                                onCheckedChange = { checked ->
                                    scope.launch { prefs.update { it.copy(streamScreenshots = checked) } }
                                },
                            )
                        },
                    )
                }
            }

            // Battery optimization helper
            item {
                QqBatteryOptimizationCard()
            }
        }
    }
}

@Composable
private fun QqTextField(
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    widthDp: Int,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    TextField(
        value = value,
        onValueChange = onValueChange,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        singleLine = true,
        modifier = Modifier.width(widthDp.dp),
        enabled = enabled,
        shape = CircleShape,
        colors = TextFieldDefaults.colors(
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
        ),
    )
}

@Composable
private fun QqSecretField(
    value: String,
    visible: Boolean,
    onToggleVisible: () -> Unit,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
) {
    TextField(
        value = value,
        onValueChange = onValueChange,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = onToggleVisible) {
                Icon(
                    imageVector = if (visible) HugeIcons.ViewOff else HugeIcons.View,
                    contentDescription = stringResource(
                        if (visible) R.string.accessibility_hide_password else R.string.accessibility_show_password
                    ),
                )
            }
        },
        singleLine = true,
        modifier = Modifier.width(210.dp),
        enabled = enabled,
        shape = CircleShape,
        colors = TextFieldDefaults.colors(
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
        ),
    )
}

@Composable
private fun QqBatteryOptimizationCard() {
    val ctx = LocalContext.current
    val toaster = LocalToaster.current
    var resumeTick by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val whitelisted = remember(resumeTick) {
        PermissionHelper.ignoresBatteryOptimizations(ctx)
    }
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {}

    CardGroup(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
    ) {
        item(
            onClick = {
                if (whitelisted) {
                    toaster.show(ctx.getString(R.string.setting_page_telegram_battery_already_ok))
                    return@item
                }
                val intent = PermissionHelper.requestIgnoreBatteryOptimizationsIntent(ctx)
                try {
                    launcher.launch(intent)
                } catch (_: Throwable) {
                    launcher.launch(PermissionHelper.batteryOptimizationsListIntent())
                }
            },
            headlineContent = {
                Text(
                    text = if (whitelisted)
                        stringResource(R.string.setting_page_telegram_battery_ok)
                    else
                        stringResource(R.string.setting_page_telegram_battery_needed),
                    style = MaterialTheme.typography.titleSmall,
                    color = if (whitelisted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
            },
            supportingContent = {
                Text(
                    text = stringResource(R.string.setting_page_telegram_battery_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
        )
    }
}
