package com.tongluosao.gallerysync.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.tongluosao.gallerysync.R
import com.tongluosao.gallerysync.core.Config
import com.tongluosao.gallerysync.ui.SettingsModel.TestState
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.ProgressIndicatorDefaults
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TextFieldDefaults
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.CloudFill
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * “云端存储”二级页：连接概况 → 服务器与账号 → 目录与布局 → 测试连接。
 *
 * <p>为什么不再是一列裸输入框：四个外观几乎一样的框没有任何分组，用户看不出“地址/账号”
 * 与“目录/结构”是两件事，测试连接又缩在地址行右边像一句说明文字。现在按 Miuix 的
 * “SmallTitle + Card 列表”骨架排：一张卡只回答一个问题，卡内每行 16dp 内边距 + 细分隔线，
 * 主按钮落在整页最后一行，测完的结果紧贴按钮显示。
 *
 * <p>配额的刷新时机放在这里的 [LaunchedEffect]：只有真正打开这一页才问一次服务器
 * （60 秒节流在 [SettingsModel.refreshQuotaIfStale] 里），不在首页平白多打一次 PROPFIND。
 */
@Composable
internal fun ServerPage(model: SettingsModel) {
    val focusManager = LocalFocusManager.current
    // 地址或账号一变，之前那份配额就不再代表这台服务器；ready 之前问也没意义
    LaunchedEffect(model.ready, model.baseUrl) {
        if (model.ready) model.refreshQuotaIfStale()
    }
    Column(verticalArrangement = Arrangement.spacedBy(BlockGap)) {
        SmallTitle(text = stringResource(R.string.server_section_status))
        ServerOverviewCard(model)

        SmallTitle(text = stringResource(R.string.server_section_account))
        Card(modifier = Modifier.padding(horizontal = ScreenMargin)) {
            Column {
                SERVER_ACCOUNT_FIELDS.forEachIndexed { index, id ->
                    if (index > 0) FormDivider()
                    FormField(id, model, focusManager)
                }
            }
        }

        SmallTitle(text = stringResource(R.string.server_section_layout))
        Card(modifier = Modifier.padding(horizontal = ScreenMargin)) {
            Column {
                FormField(SettingId.REMOTE_ROOT, model, focusManager)
                FormDivider()
                // 下拉框自带 16dp 内边距，与上面的输入行落在同一条竖线上，不再额外套一层
                PrefItem(SettingId.REMOTE_LAYOUT, model)
            }
        }

        TestConnectionButton(model)
    }
}

/**
 * 顶部概览卡：这台服务器是谁、连上没有、云端还剩多少。
 *
 * <p>三件事塞进一张卡而不是各占一行：它们回答的是同一个问题——“现在这套连接是什么状态”，
 * 分开排会让上面多出三条 SmallTitle，页面反而更像表单而不是概览。
 */
@Composable
private fun ServerOverviewCard(model: SettingsModel) {
    val configured = model.baseUrl.trim().isNotEmpty()
    val status = ServerOverview.status(configured, model.testState)
    val quota = model.remoteQuota
    val fraction = ServerOverview.usedFraction(quota)
    Card(modifier = Modifier.padding(horizontal = ScreenMargin)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(CardInset),
            verticalArrangement = Arrangement.spacedBy(BlockGap)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FeatureIcon(MiuixIcons.Symbol.CloudFill)
                Spacer(Modifier.width(12.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        // 只露主机名：地址里的账号口令不该在概览里再写一遍
                        text = if (configured) {
                            Config.safeHost(model.baseUrl.trim())
                        } else {
                            stringResource(R.string.server_unset_host)
                        },
                        style = MiuixTheme.textStyles.body1,
                        maxLines = 1
                    )
                    Text(
                        text = stringResource(
                            R.string.server_root_summary,
                            SettingsMirror.normalizeRoot(model.remoteRoot)
                        ),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1
                    )
                }
                OverviewBadge(status)
            }
            if (fraction != null && quota != null) {
                Column(verticalArrangement = Arrangement.spacedBy(HintGap)) {
                    Text(
                        text = stringResource(
                            R.string.server_quota_used,
                            formatBytes(quota.usedBytes),
                            formatBytes(quota.totalBytes())
                        ),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                    LinearProgressIndicator(progress = { fraction }, height = 6.dp)
                }
            } else {
                // 服务器不实现 RFC 4331（或只给了一半字段）时如实说"未知"，不要画一条空进度条
                Text(
                    text = if (quota != null && quota.hasAvailable()) {
                        stringResource(R.string.server_quota_available, formatBytes(quota.availableBytes))
                    } else {
                        stringResource(R.string.server_quota_unknown)
                    },
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
        }
    }
}

/** 概览卡右上角那个状态徽标：底色是主题色的 13% 薄雾，字用同一个色，深浅主题下都成立 */
@Composable
private fun OverviewBadge(status: ServerOverview.Status) {
    val color = when (status) {
        ServerOverview.Status.CONNECTED -> MiuixTheme.colorScheme.primary
        ServerOverview.Status.FAILED -> MiuixTheme.colorScheme.error
        // 未配置/已配置/测试中都不是"问题"，用次级文字色，避免页面一进来就红一片
        else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    val label = stringResource(
        when (status) {
            ServerOverview.Status.UNSET -> R.string.server_badge_unset
            ServerOverview.Status.CONFIGURED -> R.string.server_badge_configured
            ServerOverview.Status.TESTING -> R.string.server_badge_testing
            ServerOverview.Status.CONNECTED -> R.string.server_badge_connected
            ServerOverview.Status.FAILED -> R.string.server_badge_failed
        }
    )
    Box(
        modifier = Modifier
            .background(color.copy(alpha = 0.13f), RoundedCornerShape(percent = 50))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(text = label, style = MiuixTheme.textStyles.footnote2, color = color)
    }
}

/**
 * 卡内一行输入框。
 *
 * <p>内边距按“行”给（水平 16dp、垂直 8dp）而不是包一层大边框：卡片底色与输入框底色同为
 * surfaceContainer，输入框在卡里本来就只看得见浮起标签与聚焦描边，分隔线因此成了唯一的行界。
 */
@Composable
internal fun FormField(id: String, model: SettingsModel, focusManager: FocusManager) {
    val spec = fieldSpec(id, model)
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = CardInset, vertical = HintGap),
        verticalArrangement = Arrangement.spacedBy(HintGap)
    ) {
        SettingsField(
            value = spec.value,
            onValueChange = spec.onChange,
            label = stringResource(spec.label),
            keyboardType = spec.keyboardType,
            imeAction = spec.imeAction,
            focusManager = focusManager,
            masked = spec.masked,
            modifier = Modifier.fillMaxWidth()
        )
        spec.hint?.let { HintLine(stringResource(it)) }
    }
}

/** 卡内分隔线：右侧不留白，左侧与行文字对齐（Miuix 列表的惯例） */
@Composable
internal fun FormDivider() {
    HorizontalDivider(modifier = Modifier.padding(start = CardInset))
}

/**
 * 整页唯一的主操作：测试连接。
 *
 * <p>为什么从“地址行右边的小字链接”换成整宽主按钮：测试连接是这一页最重要的动作，
 * 链接形态让人根本不知道点了会发生什么；整宽按钮还能顺手把加载态画在里面
 * （转圈 + “正在测试连接…”），结果行紧贴按钮下方，成功/失败一眼可见。
 */
@Composable
private fun TestConnectionButton(model: SettingsModel) {
    val focusManager = LocalFocusManager.current
    val running = model.testState is TestState.Running
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = ScreenMargin),
        verticalArrangement = Arrangement.spacedBy(HintGap)
    ) {
        Button(
            onClick = {
                // 先收键盘再测，否则结果行会被输入法盖住
                focusManager.clearFocus()
                model.testConnection()
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !running,
            insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            colors = ButtonDefaults.buttonColorsPrimary()
        ) {
            if (running) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    colors = ProgressIndicatorDefaults.progressIndicatorColors(
                        foregroundColor = LocalContentColor.current,
                        backgroundColor = Color.Transparent
                    ),
                    strokeWidth = 2.dp
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.action_test_running),
                    style = MiuixTheme.textStyles.button
                )
            } else {
                Text(text = stringResource(R.string.action_test), style = MiuixTheme.textStyles.button)
            }
        }
        TestResultText(model.testState)
    }
}

/** 卡内一行的内边距：与 Miuix 组件自己的 16dp 对齐，改这里等于整页所有行一起挪 */
private val CardInset = 16.dp

private class FieldSpec(
    val value: String,
    val onChange: (String) -> Unit,
    val label: Int,
    val hint: Int?,
    val keyboardType: KeyboardType,
    val imeAction: ImeAction,
    val masked: Boolean = false
)

private fun fieldSpec(id: String, model: SettingsModel): FieldSpec = when (id) {
    SettingId.BASE_URL -> FieldSpec(
        value = model.baseUrl,
        onChange = model::onBaseUrlChange,
        label = R.string.hint_base_url,
        // 示例地址属于“怎么填”，二级页里不再重复一行
        hint = null,
        keyboardType = KeyboardType.Uri,
        imeAction = ImeAction.Next
    )

    SettingId.USERNAME -> FieldSpec(
        value = model.username,
        onChange = model::onUsernameChange,
        label = R.string.hint_username,
        hint = null,
        keyboardType = KeyboardType.Text,
        imeAction = ImeAction.Next
    )

    SettingId.PASSWORD -> FieldSpec(
        value = model.password,
        onChange = model::onPasswordChange,
        label = R.string.hint_password,
        hint = R.string.summary_password,
        keyboardType = KeyboardType.Password,
        imeAction = ImeAction.Next,
        masked = true
    )

    SettingId.REMOTE_ROOT -> FieldSpec(
        value = model.remoteRoot,
        onChange = model::onRemoteRootChange,
        label = R.string.hint_remote_root,
        hint = R.string.summary_remote_root,
        keyboardType = KeyboardType.Text,
        imeAction = ImeAction.Done
    )

    else -> error("没有为 $id 定义输入框")
}

/**
 * 表单输入框。标签走 Miuix 的浮起标签而不是占位符：占位符一旦输入就消失，
 * 四个外观相近的框会分不清哪个是哪个。
 *
 * <p>密码框右侧是“显示/隐藏”：Miuix 没有眼睛图标，文字按钮比自造一个图标更好认。
 */
@Composable
private fun SettingsField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    keyboardType: KeyboardType,
    imeAction: ImeAction,
    focusManager: FocusManager,
    masked: Boolean = false,
    modifier: Modifier = Modifier
) {
    var revealed by remember { mutableStateOf(false) }
    val colors = fieldColors()
    val trailingIcon: (@Composable () -> Unit)? = if (masked) {
        {
            Text(
                text = if (revealed) {
                    stringResource(R.string.action_hide)
                } else {
                    stringResource(R.string.action_show)
                },
                color = MiuixTheme.colorScheme.primary,
                style = MiuixTheme.textStyles.footnote1,
                modifier = Modifier
                    .clickable { revealed = !revealed }
                    .padding(horizontal = 16.dp, vertical = 16.dp)
            )
        }
    } else {
        null
    }
    TextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        singleLine = true,
        modifier = modifier,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
        // 不接这些回调时键盘的下一步/完成没有任何反应，输入完还得手动退键盘
        keyboardActions = KeyboardActions(
            onNext = { focusManager.moveFocus(FocusDirection.Down) },
            onDone = { focusManager.clearFocus() }
        ),
        visualTransformation = if (masked && !revealed) {
            PasswordVisualTransformation()
        } else {
            VisualTransformation.None
        },
        colors = colors,
        trailingIcon = trailingIcon
    )
}

/**
 * 输入框配色不走 Miuix 默认值，两个默认值在本页都不成立：
 * - 背景默认 secondaryContainer（浅色 #F0F0F0）与页面底色 surface（#F7F7F7）只差 3%，
 *   输入框几乎看不出边界；改用 surfaceContainer（浅色纯白）才有白底输入框的层次。
 * - 标签默认 onSecondaryContainer（浅色 #A9A9A9）对比度约 2:1，浮起后只有 10sp，基本读不清；
 *   改用与 Preference 副标题同一档的 onSurfaceVariantSummary（浅色下合成约 #666）。
 */
@Composable
private fun fieldColors() = TextFieldDefaults.textFieldColors(
    backgroundColor = MiuixTheme.colorScheme.surfaceContainer,
    labelColor = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    borderColor = MiuixTheme.colorScheme.primary
)
