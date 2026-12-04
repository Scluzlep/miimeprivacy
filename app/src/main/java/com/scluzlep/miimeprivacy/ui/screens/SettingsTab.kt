package com.scluzlep.miimeprivacy.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.scluzlep.miimeprivacy.BuildConfig
import com.scluzlep.miimeprivacy.config.MonetPaletteStyle
import com.scluzlep.miimeprivacy.config.ThemeMode
import com.scluzlep.miimeprivacy.ui.theme.MiInnerShape
import com.scluzlep.miimeprivacy.ui.theme.MiThemeExtras
import com.scluzlep.miimeprivacy.ui.theme.paletteStyleDescription
import com.scluzlep.miimeprivacy.ui.theme.paletteStyleLabel
import com.scluzlep.miimeprivacy.ui.theme.themeModeLabel
import com.scluzlep.miimeprivacy.model.ImeTarget
import com.scluzlep.miimeprivacy.update.UpdateMirrorPreset
import com.scluzlep.miimeprivacy.ui.viewmodel.PrivacyUiController
import com.scluzlep.miimeprivacy.ui.viewmodel.PrivacyUiState
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val GITHUB_REPO_URL = "https://github.com/Scluzlep/miimeprivacy"

@Composable
fun SettingsTab(
    state: PrivacyUiState,
    scrollBehavior: ScrollBehavior,
    contentPadding: PaddingValues,
    controller: PrivacyUiController
) {
    val cfg = state.config
    val svc = state.serviceState
    val colors = MiuixTheme.colorScheme
    val statusColors = MiThemeExtras.statusColors
    val supportsSystemMonet = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current

    var showImportDialog by remember { mutableStateOf(false) }
    var showMirrorDialog by remember { mutableStateOf(false) }
    var customMirrorInput by remember { mutableStateOf("") }
    var importText by remember { mutableStateOf("") }
    var importError by remember { mutableStateOf("") }

    val lsposedVersionText = if (svc.isServiceBound) {
        val fwName = svc.frameworkName.ifBlank { "LSPosed" }
        val fwVer = svc.frameworkVersion.trim()
        val base = if (fwVer.isNotBlank()) "$fwName $fwVer" else fwName
        if (svc.apiVersion > 0) "$base (API ${svc.apiVersion})" else base
    } else {
        "未连接"
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(
                top = contentPadding.calculateTopPadding(),
                bottom = contentPadding.calculateBottomPadding()
            )
            .clipToBounds()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 8.dp,
            bottom = 20.dp
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "theme_title") {
            SmallTitle(
                text = "外观",
                insideMargin = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
            )
        }

        item(key = "theme_card") {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "主题模式",
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurfaceContainer
                    )
                    val modes = ThemeMode.entries
                    MiSegmentedControl(
                        options = modes.map { themeModeLabel(it) },
                        selectedIndex = modes.indexOf(cfg.themeMode).coerceAtLeast(0),
                        onSelected = { idx -> controller.setThemeMode(modes[idx]) }
                    )
                }

                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    thickness = 0.5.dp,
                    color = colors.dividerLine
                )

                MiSwitchItem(
                    title = "莫奈取色",
                    summary = if (supportsSystemMonet) {
                        "随系统壁纸自动取色"
                    } else {
                        "系统低于 Android 12，使用默认取色"
                    },
                    checked = cfg.monetEnabled,
                    onCheckedChange = controller::setMonetEnabled,
                    showDivider = true
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "配色风格",
                            style = MiuixTheme.textStyles.body1,
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurfaceContainer
                        )
                        MiStatusBadge(
                            text = paletteStyleLabel(cfg.paletteStyle),
                            containerColor = if (cfg.monetEnabled) colors.primaryContainer else statusColors.neutralContainer,
                            contentColor = if (cfg.monetEnabled) colors.onPrimaryContainer else statusColors.onNeutralContainer
                        )
                    }

                    if (!cfg.monetEnabled) {
                        Text(
                            text = "已关闭莫奈取色，当前使用默认蓝主题，开启后生效",
                            style = MiuixTheme.textStyles.footnote1,
                            color = colors.onSurfaceVariantSummary
                        )
                    }

                    val styles = MonetPaletteStyle.entries
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        styles.chunked(3).forEach { rowItems ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                rowItems.forEach { style ->
                                    val selected = cfg.paletteStyle == style
                                    Surface(
                                        onClick = { controller.setPaletteStyle(style) },
                                        modifier = Modifier.weight(1f),
                                        shape = MiInnerShape,
                                        color = if (selected) colors.primaryContainer else colors.surfaceVariant,
                                        border = if (selected) {
                                            BorderStroke(1.dp, colors.primary)
                                        } else {
                                            BorderStroke(0.5.dp, colors.dividerLine)
                                        }
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            Text(
                                                text = paletteStyleLabel(style),
                                                style = MiuixTheme.textStyles.footnote1,
                                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                                color = if (selected) colors.onPrimaryContainer else colors.onSurfaceContainer,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = style.name,
                                                style = MiuixTheme.textStyles.footnote2,
                                                color = if (selected) {
                                                    colors.onPrimaryContainer.copy(alpha = 0.8f)
                                                } else {
                                                    colors.onSurfaceVariantSummary
                                                },
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MiInnerShape,
                        color = colors.surfaceVariant
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "配色预览 · ${paletteStyleDescription(cfg.paletteStyle)}",
                                style = MiuixTheme.textStyles.footnote1,
                                color = colors.onSurfaceVariantSummary
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ColorSwatchItem("主色", colors.primary)
                                ColorSwatchItem("主容器", colors.primaryContainer)
                                ColorSwatchItem("辅色", colors.secondary)
                                ColorSwatchItem("强调色", colors.tertiaryContainer)
                                ColorSwatchItem("卡片", colors.surfaceContainerHigh)
                            }
                        }
                    }
                }
            }
        }

        item(key = "backup_title") {
            SmallTitle(
                text = "配置备份与迁移",
                insideMargin = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
            )
        }

        item(key = "backup_card") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                insideMargin = PaddingValues(16.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "配置格式 v${cfg.configVersion}（含 ${cfg.ruleOverrides.size} 项 rule_overrides 覆盖，支持导入 v1.x/v2.0 JSON）",
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = {
                                val exported = controller.exportConfigJson()
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                clipboard?.setPrimaryClip(ClipData.newPlainText("miimeprivacy_config", exported))
                                controller.notifyFeedback("已复制 v${cfg.configVersion} 配置 JSON 到剪贴板")
                            },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(
                                color = colors.secondaryContainer,
                                contentColor = colors.onSecondaryContainer
                            )
                        ) {
                            Text(
                                text = "导出 JSON",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.onSecondaryContainer
                            )
                        }
                        Button(
                            onClick = {
                                importError = ""
                                importText = ""
                                showImportDialog = true
                            },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColorsPrimary()
                        ) {
                            Text(
                                text = "导入 JSON",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.onPrimary
                            )
                        }
                    }

                    if (state.actionFeedback.isNotBlank()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MiInnerShape,
                            color = statusColors.infoContainer
                        ) {
                            Text(
                                text = state.actionFeedback,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                style = MiuixTheme.textStyles.footnote1,
                                color = statusColors.onInfoContainer
                            )
                        }
                    }
                }
            }
        }

        item(key = "update_fastpath_title") {
            SmallTitle(
                text = "更新与 FastPath 规则包",
                insideMargin = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
            )
        }

        item(key = "update_fastpath_card") {
            val upd = state.updateState
            val mirrorPresets = UpdateMirrorPreset.entries
            val selectedPresetIndex = mirrorPresets.indexOfFirst { it.prefix == upd.mirrorPrefix }
            val currentMirrorLabel = when {
                upd.mirrorPrefix.isBlank() -> "GitHub 直连"
                selectedPresetIndex >= 0 -> mirrorPresets[selectedPresetIndex].label
                else -> "自定义镜像（${upd.mirrorPrefix}）"
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "下载线路",
                                style = MiuixTheme.textStyles.body1,
                                fontWeight = FontWeight.Medium,
                                color = colors.onSurfaceContainer
                            )
                            Text(
                                text = currentMirrorLabel,
                                style = MiuixTheme.textStyles.footnote1,
                                color = colors.onSurfaceVariantSummary
                            )
                        }
                        TextButton(
                            text = "自定义镜像",
                            onClick = {
                                customMirrorInput = upd.mirrorPrefix
                                showMirrorDialog = true
                            }
                        )
                    }

                    MiSegmentedControl(
                        options = mirrorPresets.map { it.label },
                        selectedIndex = selectedPresetIndex.coerceAtLeast(0),
                        onSelected = { idx ->
                            controller.setUpdateMirrorPrefix(mirrorPresets[idx].prefix)
                        }
                    )

                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = colors.dividerLine
                    )

                    Text(
                        text = "模块版本更新",
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurfaceContainer
                    )
                    val releaseSummary = upd.latestRelease?.let { rel ->
                        val base = "最新版本 ${rel.tagName}（code ${rel.versionCode}）"
                        if (rel.notes.isNotBlank()) {
                            "$base\n${rel.notes.lineSequence().take(4).joinToString("\n")}"
                        } else {
                            base
                        }
                    } ?: "当前版本 v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})，仅从应用进程请求 GitHub Releases"
                    Text(
                        text = releaseSummary,
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = {
                                controller.checkAppUpdate(
                                    currentVersionName = BuildConfig.VERSION_NAME,
                                    currentVersionCode = BuildConfig.VERSION_CODE
                                )
                            },
                            enabled = !upd.isCheckingAppUpdate && !upd.isDownloadingApk,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(
                                color = colors.secondaryContainer,
                                contentColor = colors.onSecondaryContainer
                            )
                        ) {
                            Text(
                                text = if (upd.isCheckingAppUpdate) "检查中…" else "检查模块更新",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.onSecondaryContainer
                            )
                        }
                        if (upd.hasAppUpdate && upd.latestRelease != null) {
                            Button(
                                onClick = { controller.downloadAndInstallAppUpdate(context) },
                                enabled = !upd.isDownloadingApk,
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColorsPrimary()
                            ) {
                                Text(
                                    text = if (upd.isDownloadingApk) {
                                        "下载校验 ${upd.apkDownloadProgress}%"
                                    } else {
                                        "下载并安装 ${upd.latestRelease.tagName}"
                                    },
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.onPrimary
                                )
                            }
                        }
                    }

                    if (upd.appUpdateMessage.isNotBlank()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MiInnerShape,
                            color = statusColors.infoContainer
                        ) {
                            Text(
                                text = upd.appUpdateMessage,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                style = MiuixTheme.textStyles.footnote1,
                                color = statusColors.onInfoContainer
                            )
                        }
                    }

                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = colors.dividerLine
                    )

                    Text(
                        text = "FastPath 按需符号规则包",
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurfaceContainer
                    )
                    val remoteListText = buildString {
                        val cards = state.imeCards.filter { it.installedInfo.installed }
                        if (cards.isEmpty()) {
                            append("未检测到已安装的目标输入法")
                        } else {
                            cards.forEachIndexed { idx, card ->
                                if (idx > 0) append('\n')
                                val vc = card.installedInfo.versionCode
                                val ext = upd.installedRemoteFastPath.firstOrNull {
                                    it.packageName == card.target.packageName && it.versionCode == vc
                                }
                                val tag = when {
                                    ext != null && ext.origin == com.scluzlep.miimeprivacy.xposed.FastPathBundleCodec.ORIGIN_LOCAL_PREWARM ->
                                        "本机预热 (${ext.entries.size} 项)"
                                    ext != null ->
                                        "云端规则 (${ext.entries.size} 项)"
                                    card.installedInfo.isBaselineVersion ->
                                        "内置规则已支持"
                                    else ->
                                        "未覆盖此版本（可拉取云端或本机预热）"
                                }
                                append("• ${card.target.displayName} ($vc)：$tag")
                            }
                        }
                    }
                    Text(
                        text = remoteListText,
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = { controller.syncRemoteFastPathBundles() },
                            enabled = !upd.isSyncingFastPath && !upd.isAnalyzingLocalApks,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColorsPrimary()
                        ) {
                            Text(
                                text = if (upd.isSyncingFastPath) "同步中…" else "拉取云端规则",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.onPrimary
                            )
                        }
                        Button(
                            onClick = { controller.analyzeLocalApksForFastPath(onlyUnmatched = false) },
                            enabled = !upd.isSyncingFastPath && !upd.isAnalyzingLocalApks,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(
                                color = colors.secondaryContainer,
                                contentColor = colors.onSecondaryContainer
                            )
                        ) {
                            Text(
                                text = if (upd.isAnalyzingLocalApks) "本机分析中…" else "本机分析预热",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.onSecondaryContainer
                            )
                        }
                    }

                    if (upd.installedRemoteFastPath.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = { controller.exportInstalledFastPathBundles(context) },
                                enabled = !upd.isSyncingFastPath && !upd.isAnalyzingLocalApks,
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(
                                    color = colors.secondaryContainer,
                                    contentColor = colors.onSecondaryContainer
                                )
                            ) {
                                Text(
                                    text = "导出规则 JSON",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.onSecondaryContainer
                                )
                            }
                            Button(
                                onClick = { controller.clearRemoteFastPathBundles() },
                                enabled = !upd.isSyncingFastPath && !upd.isAnalyzingLocalApks,
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(
                                    color = colors.secondaryContainer,
                                    contentColor = colors.onSecondaryContainer
                                )
                            ) {
                                Text(
                                    text = "清除扩展规则",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.onSecondaryContainer
                                )
                            }
                        }
                    }

                    if (upd.fastPathMessage.isNotBlank()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MiInnerShape,
                            color = statusColors.infoContainer
                        ) {
                            Text(
                                text = upd.fastPathMessage,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                style = MiuixTheme.textStyles.footnote1,
                                color = statusColors.onInfoContainer
                            )
                        }
                    }
                }
            }
        }

        item(key = "about_title") {
            SmallTitle(
                text = "关于",
                insideMargin = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
            )
        }

        item(key = "about_card") {
            Card(modifier = Modifier.fillMaxWidth()) {
                BasicComponent(
                    title = "软件名称",
                    summary = "Mi IMEPlus"
                )
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    thickness = 0.5.dp,
                    color = colors.dividerLine
                )
                BasicComponent(
                    title = "软件版本",
                    summary = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
                )
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    thickness = 0.5.dp,
                    color = colors.dividerLine
                )
                BasicComponent(
                    title = "模块开发者",
                    summary = "Scluzlep"
                )
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    thickness = 0.5.dp,
                    color = colors.dividerLine
                )
                BasicComponent(
                    title = "GitHub",
                    summary = GITHUB_REPO_URL,
                    onClick = {
                        runCatching { uriHandler.openUri(GITHUB_REPO_URL) }
                    }
                )
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    thickness = 0.5.dp,
                    color = colors.dividerLine
                )
                BasicComponent(
                    title = "LSPosed 版本",
                    summary = lsposedVersionText
                )
            }
        }
    }

    if (showImportDialog) {
        val dismissImportDialog = {
            if (importError.isNotBlank()) {
                controller.clearFeedback()
            }
            showImportDialog = false
        }
        Dialog(onDismissRequest = dismissImportDialog) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(CardDefaults.CornerRadius),
                color = colors.surfaceContainer,
                border = BorderStroke(0.5.dp, colors.dividerLine)
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "导入配置 JSON",
                        style = MiuixTheme.textStyles.title4,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurfaceContainer
                    )
                    Text(
                        text = "粘贴导出的配置 JSON（含 config_version 与 rule_overrides）",
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary
                    )

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 110.dp, max = 220.dp),
                        shape = MiInnerShape,
                        color = colors.surfaceVariant,
                        border = BorderStroke(0.5.dp, colors.dividerLine)
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(12.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            if (importText.isEmpty()) {
                                Text(
                                    text = "{\"config_version\": 2, \"rule_overrides\": {...}}",
                                    style = MiuixTheme.textStyles.footnote1,
                                    fontFamily = FontFamily.Monospace,
                                    color = colors.onSurfaceVariantSummary
                                )
                            }
                            BasicTextField(
                                value = importText,
                                onValueChange = {
                                    importText = it
                                    importError = ""
                                },
                                textStyle = MiuixTheme.textStyles.footnote1.copy(
                                    fontFamily = FontFamily.Monospace,
                                    color = colors.onSurfaceContainer
                                ),
                                cursorBrush = SolidColor(colors.primary),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    if (importError.isNotBlank()) {
                        Text(
                            text = importError,
                            style = MiuixTheme.textStyles.footnote1,
                            color = statusColors.error
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TextButton(
                            text = "从剪贴板粘贴",
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val clipText = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                                if (clipText.isBlank()) {
                                    importError = "剪贴板为空"
                                } else {
                                    importText = clipText
                                    importError = ""
                                }
                            },
                            insideMargin = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                        )
                        Box(modifier = Modifier.weight(1f))
                        TextButton(
                            text = "取消",
                            onClick = dismissImportDialog,
                            insideMargin = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                        )
                    }

                    Button(
                        onClick = {
                            if (controller.importConfigJson(importText)) {
                                showImportDialog = false
                            } else {
                                importError = "JSON 格式无效，请检查后重试"
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColorsPrimary()
                    ) {
                        Text(
                            text = "确认导入",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.onPrimary
                        )
                    }
                }
            }
        }
    }

    if (showMirrorDialog) {
        var mirrorError by remember { mutableStateOf("") }
        val dismissMirrorDialog = { showMirrorDialog = false }
        Dialog(onDismissRequest = dismissMirrorDialog) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(CardDefaults.CornerRadius),
                color = colors.surfaceContainer,
                border = BorderStroke(0.5.dp, colors.dividerLine)
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "自定义 GitHub 下载镜像前缀",
                        style = MiuixTheme.textStyles.title4,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurfaceContainer
                    )
                    Text(
                        text = "留空即恢复 GitHub 直连；填写须以 https:// 开头（例如 https://ghfast.top/）",
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary
                    )
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MiInnerShape,
                        color = colors.surfaceVariant,
                        border = BorderStroke(0.5.dp, colors.dividerLine)
                    ) {
                        Box(modifier = Modifier.padding(12.dp)) {
                            if (customMirrorInput.isEmpty()) {
                                Text(
                                    text = "https://ghfast.top/",
                                    style = MiuixTheme.textStyles.footnote1,
                                    fontFamily = FontFamily.Monospace,
                                    color = colors.onSurfaceVariantSummary
                                )
                            }
                            BasicTextField(
                                value = customMirrorInput,
                                onValueChange = {
                                    customMirrorInput = it
                                    mirrorError = ""
                                },
                                singleLine = true,
                                textStyle = MiuixTheme.textStyles.footnote1.copy(
                                    fontFamily = FontFamily.Monospace,
                                    color = colors.onSurfaceContainer
                                ),
                                cursorBrush = SolidColor(colors.primary),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    if (mirrorError.isNotBlank()) {
                        Text(
                            text = mirrorError,
                            style = MiuixTheme.textStyles.footnote1,
                            color = statusColors.error
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TextButton(
                            text = "清空直连",
                            onClick = {
                                customMirrorInput = ""
                                controller.setUpdateMirrorPrefix("")
                                showMirrorDialog = false
                            },
                            insideMargin = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                        )
                        Box(modifier = Modifier.weight(1f))
                        TextButton(
                            text = "取消",
                            onClick = dismissMirrorDialog,
                            insideMargin = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                        )
                    }
                    Button(
                        onClick = {
                            if (controller.setUpdateMirrorPrefix(customMirrorInput)) {
                                showMirrorDialog = false
                            } else {
                                mirrorError = "镜像地址必须以 https:// 开头或留空"
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColorsPrimary()
                    ) {
                        Text(
                            text = "保存镜像",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.onPrimary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ColorSwatchItem(label: String, swatchColor: Color) {
    val colors = MiuixTheme.colorScheme
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(swatchColor)
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote2,
            fontFamily = FontFamily.Default,
            color = colors.onSurfaceVariantSummary
        )
    }
}
