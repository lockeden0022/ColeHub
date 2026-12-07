package com.nuvio.app.features.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.config.ColeHubRemoteConfig
import com.nuvio.app.core.ui.NuvioInputField
import com.nuvio.app.core.ui.NuvioPrimaryButton
import com.nuvio.app.core.ui.nuvio
import kotlinx.coroutines.launch

/** ColeHub Premium activation section: install ID, tier status, activation code input. */
internal fun LazyListScope.activationSettingsContent(isTablet: Boolean) {
    item {
        ActivationSection(isTablet = isTablet)
    }
}

@Composable
private fun ActivationSection(isTablet: Boolean) {
    val state by ColeHubRemoteConfig.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }
    val tokens = MaterialTheme.nuvio

    SettingsSection(
        title = "ColeHub Premium",
        isTablet = isTablet,
    ) {
        SettingsGroup(isTablet = isTablet) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Text(
                    text = if (state.tier == "premium") "Trạng thái: Premium" else "Trạng thái: Free",
                    style = MaterialTheme.typography.titleMedium,
                    color = if (state.tier == "premium") tokens.colors.accent else tokens.colors.textPrimary,
                )
                state.expires_at?.let {
                    Text(
                        text = "Hết hạn: $it",
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.colors.textMuted,
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "ID thiết bị (gửi kèm khi donate): ${ColeHubRemoteConfig.displayId()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.colors.textMuted,
                )
                Spacer(modifier = Modifier.height(4.dp))
                NuvioPrimaryButton(
                    text = "Sao chép ID",
                    onClick = {
                        clipboard.setText(AnnotatedString(ColeHubRemoteConfig.displayId()))
                    },
                )
                Spacer(modifier = Modifier.height(12.dp))
                NuvioInputField(
                    value = code,
                    onValueChange = { code = it.uppercase() },
                    placeholder = "Nhập mã kích hoạt (XXXX-XXXX)",
                )
                Spacer(modifier = Modifier.height(8.dp))
                NuvioPrimaryButton(
                    text = if (busy) "Đang kích hoạt…" else "Kích hoạt Premium",
                    enabled = !busy && code.isNotBlank(),
                    onClick = {
                        busy = true
                        message = null
                        scope.launch {
                            when (val result = ColeHubRemoteConfig.activate(code)) {
                                is ColeHubRemoteConfig.ActivateResult.Success -> {
                                    message = "Kích hoạt thành công! Chúc bạn xem phim vui vẻ."
                                    messageIsError = false
                                    code = ""
                                }
                                is ColeHubRemoteConfig.ActivateResult.Error -> {
                                    message = result.message
                                    messageIsError = true
                                }
                            }
                            busy = false
                        }
                    },
                )
                message?.let {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                        color = if (messageIsError) tokens.colors.textMuted else tokens.colors.accent,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
