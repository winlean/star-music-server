package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zxhhyj.music.protocol.admin.AdminCreatePlanRequest
import com.zxhhyj.music.protocol.admin.AdminPlanDto
import com.zxhhyj.starmusic.admin.resources.Res
import com.zxhhyj.starmusic.admin.resources.ic_material_refresh
import com.zxhhyj.ui.basic.Button
import com.zxhhyj.ui.basic.ButtonDefaults
import com.zxhhyj.ui.basic.Icon
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.basic.item.ItemDivider
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.adaptiveContentHorizontalPadding
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.vectorResource

/**
 * 套餐管理（精简版）：
 * - 默认以紧凑列表展示各档套餐（价格、空间、流量、状态），点击「编辑」展开编辑区
 * - 「新建套餐」默认折叠，点击按钮才展开，不再常驻占满上半屏
 */
@Composable
fun PlansScreen(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var plans by remember { mutableStateOf<List<AdminPlanDto>>(emptyList()) }
    var enforced by remember { mutableStateOf(false) }
    var editingCode by remember { mutableStateOf<String?>(null) }
    var showCreate by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    suspend fun reload() {
        runSuspendCatching { api.plans() }
            .onSuccess {
                plans = it.plans
                enforced = it.deviceLimitEnforced
                error = null
            }
            .onFailure { error = it.message }
    }

    LaunchedEffect(Unit) { reload() }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = adaptiveContentHorizontalPadding,
                    vertical = StarTheme.spacing.md,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
        ) {
            Text(
                text = strings.plansHint(enforced),
                style = StarTheme.typography.caption,
                color = StarTheme.colors.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (api.canWrite) {
                Button(
                    onClick = {
                        showCreate = !showCreate
                        if (showCreate) editingCode = null
                    },
                ) {
                    Text(
                        if (showCreate) strings.collapseAction else strings.newPlanTitle,
                        style = StarTheme.typography.caption,
                    )
                }
            }
            TextButton(onClick = { scope.launch { reload() } }) {
                Icon(
                    imageVector = vectorResource(Res.drawable.ic_material_refresh),
                    contentDescription = null,
                    tint = StarTheme.colors.primary,
                    modifier = Modifier.size(StarTheme.sizes.icon),
                )
                Spacer(Modifier.width(StarTheme.spacing.xs))
                Text(strings.refreshAction, style = StarTheme.typography.caption)
            }
        }

        error?.let {
            Column(Modifier.padding(horizontal = adaptiveContentHorizontalPadding)) {
                Hint(it, isError = true)
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            if (api.canWrite && showCreate) {
                NewPlanEditor(
                    api = api,
                    onCreated = {
                        showCreate = false
                        scope.launch { reload() }
                    },
                )
                Spacer(Modifier.height(StarTheme.spacing.md))
            }

            AdminRowsSection(strings.navPlans) {
                plans.forEachIndexed { index, plan ->
                    val expanded = editingCode == plan.code
                    ListRow(
                        title = "${plan.name} (${plan.code})",
                        subtitle = buildString {
                            append(strings.pricePreview(plan.priceCents.toString()))
                            append(" / ").append(plan.durationDays).append("d")
                            append(" · ").append(formatBytes(plan.quotaBytes))
                            append(" / ").append(formatBytes(plan.trafficBytes))
                            append(" · ").append(plan.maxDevices).append(" dev")
                        },
                        detail = buildString {
                            append(if (plan.active) strings.enabledLabel else strings.disabledLabel)
                            if (plan.maxBitrate > 0) append(" · <= ${plan.maxBitrate / 1000}kbps")
                            plan.huaweiProductId?.takeIf { it.isNotBlank() }?.let { append(" · IAP: $it") }
                        },
                        actions = {
                            TextButton(
                                onClick = {
                                    editingCode = if (expanded) null else plan.code
                                    if (!expanded) showCreate = false
                                },
                            ) {
                                Text(
                                    if (expanded) strings.collapseAction else strings.editAction,
                                    style = StarTheme.typography.caption,
                                )
                            }
                        },
                    )
                    if (expanded) {
                        PlanEditor(
                            api = api,
                            plan = plan,
                            onSaved = { updated ->
                                plans = plans.map { if (it.code == updated.code) updated else it }
                                editingCode = null
                            },
                            onDeleted = {
                                plans = plans.filterNot { it.code == plan.code }
                                editingCode = null
                                scope.launch { reload() }
                            },
                        )
                    }
                    if (index != plans.lastIndex) ItemDivider()
                }
            }
            Spacer(Modifier.height(StarTheme.spacing.xl))
        }
    }
}

@Composable
private fun NewPlanEditor(api: AdminApi, onCreated: () -> Unit) {
    val strings = LocalAdminStrings.current
    var code by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var price by remember { mutableStateOf("0") }
    var quotaGb by remember { mutableStateOf("5") }
    var trafficGb by remember { mutableStateOf("10") }
    var devices by remember { mutableStateOf("3") }
    var bitrate by remember { mutableStateOf("0") }
    var sortOrder by remember { mutableStateOf("0") }
    var durationDays by remember { mutableStateOf("30") }
    var huaweiProductId by remember { mutableStateOf("") }
    var huaweiProductType by remember { mutableStateOf("non_renewable") }
    var allowMedia by remember { mutableStateOf(true) }
    var active by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    AdminSection(strings.newPlanTitle) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
            verticalAlignment = Alignment.Bottom,
        ) {
            LabeledField(strings.fieldCode, code, { code = it }, Modifier.width(120.dp))
            LabeledField(strings.fieldName, name, { name = it }, Modifier.width(180.dp))
            NumberField(strings.fieldPriceCents, price, { price = it }, 120.dp)
            NumberField(strings.fieldDurationDays, durationDays, { durationDays = it }, 110.dp)
            NumberField(strings.fieldQuotaGb, quotaGb, { quotaGb = it }, 110.dp)
            NumberField(strings.fieldTrafficGb, trafficGb, { trafficGb = it }, 120.dp)
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
            verticalAlignment = Alignment.Bottom,
        ) {
            NumberField(strings.fieldDevices, devices, { devices = it }, 100.dp)
            NumberField(strings.fieldBitrate, bitrate, { bitrate = it }, 120.dp)
            NumberField(strings.fieldSortOrder, sortOrder, { sortOrder = it }, 100.dp)
            LabeledField(strings.fieldHuaweiProductId, huaweiProductId, { huaweiProductId = it }, Modifier.width(180.dp))
            LabeledField(strings.fieldHuaweiProductType, huaweiProductType, { huaweiProductType = it }, Modifier.width(150.dp))
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.xl),
        ) {
            ToggleRow("${strings.allowStream} / ${strings.allowDownload}", allowMedia, onChange = { allowMedia = it })
            ToggleRow(strings.fieldActive, active, onChange = { active = it })
            Spacer(Modifier.weight(1f))
            Button(
                enabled = !busy && code.isNotBlank() && name.isNotBlank(),
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        runSuspendCatching {
                            api.createPlan(
                                AdminCreatePlanRequest(
                                    code = code.trim().lowercase(),
                                    name = name.trim(),
                                    priceCents = price.toIntOrNull() ?: 0,
                                    quotaBytes = (quotaGb.toLongOrNull() ?: 0L) * GB,
                                    trafficBytes = (trafficGb.toLongOrNull() ?: 0L) * GB,
                                    maxDevices = devices.toIntOrNull() ?: 0,
                                    allowStream = allowMedia,
                                    maxBitrate = bitrate.toIntOrNull() ?: 0,
                                    allowDownload = allowMedia,
                                    active = active,
                                    sortOrder = sortOrder.toIntOrNull() ?: 0,
                                    durationDays = durationDays.toIntOrNull() ?: 30,
                                    huaweiProductId = huaweiProductId.trim().takeIf { it.isNotEmpty() },
                                    huaweiProductType = huaweiProductType.trim().ifEmpty { "non_renewable" },
                                ),
                            )
                        }.onSuccess { onCreated() }.onFailure { error = it.message }
                        busy = false
                    }
                },
            ) { Text(strings.createPlanAction, style = StarTheme.typography.caption) }
        }
        error?.let { Hint(it, isError = true) }
    }
}

@Composable
private fun PlanEditor(
    api: AdminApi,
    plan: AdminPlanDto,
    onSaved: (AdminPlanDto) -> Unit,
    onDeleted: () -> Unit,
) {
    val strings = LocalAdminStrings.current
    var name by remember(plan) { mutableStateOf(plan.name) }
    var price by remember(plan) { mutableStateOf(plan.priceCents.toString()) }
    var quotaGb by remember(plan) { mutableStateOf((plan.quotaBytes / GB).toString()) }
    var trafficGb by remember(plan) { mutableStateOf((plan.trafficBytes / GB).toString()) }
    var devices by remember(plan) { mutableStateOf(plan.maxDevices.toString()) }
    var bitrate by remember(plan) { mutableStateOf(plan.maxBitrate.toString()) }
    var sortOrder by remember(plan) { mutableStateOf(plan.sortOrder.toString()) }
    var durationDays by remember(plan) { mutableStateOf(plan.durationDays.toString()) }
    var huaweiProductId by remember(plan) { mutableStateOf(plan.huaweiProductId.orEmpty()) }
    var huaweiProductType by remember(plan) { mutableStateOf(plan.huaweiProductType) }
    var allowMedia by remember(plan) { mutableStateOf(plan.allowStream || plan.allowDownload) }
    var active by remember(plan) { mutableStateOf(plan.active) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = StarTheme.spacing.lg, vertical = StarTheme.spacing.md),
        verticalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
    ) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
            verticalAlignment = Alignment.Bottom,
        ) {
            LabeledField(strings.fieldName, name, { name = it }, Modifier.width(180.dp))
            NumberField(strings.fieldPriceCents, price, { price = it }, 120.dp)
            NumberField(strings.fieldDurationDays, durationDays, { durationDays = it }, 110.dp)
            NumberField(strings.fieldQuotaGb, quotaGb, { quotaGb = it }, 110.dp)
            NumberField(strings.fieldTrafficGb, trafficGb, { trafficGb = it }, 120.dp)
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
            verticalAlignment = Alignment.Bottom,
        ) {
            NumberField(strings.fieldDevices, devices, { devices = it }, 100.dp)
            NumberField(strings.fieldBitrate, bitrate, { bitrate = it }, 120.dp)
            NumberField(strings.fieldSortOrder, sortOrder, { sortOrder = it }, 100.dp)
            LabeledField(strings.fieldHuaweiProductId, huaweiProductId, { huaweiProductId = it }, Modifier.width(180.dp))
            LabeledField(strings.fieldHuaweiProductType, huaweiProductType, { huaweiProductType = it }, Modifier.width(150.dp))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.lg),
        ) {
            ToggleRow("${strings.allowStream} / ${strings.allowDownload}", allowMedia, onChange = { allowMedia = it }, enabled = api.canWrite)
            ToggleRow(strings.fieldActive, active, onChange = { active = it }, enabled = api.canWrite)
            Spacer(Modifier.weight(1f))
            Button(
                enabled = !busy && api.canWrite,
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        runSuspendCatching {
                            api.updatePlan(
                                plan.copy(
                                    name = name.trim(),
                                    priceCents = price.toIntOrNull() ?: 0,
                                    quotaBytes = (quotaGb.toLongOrNull() ?: 0L) * GB,
                                    trafficBytes = (trafficGb.toLongOrNull() ?: 0L) * GB,
                                    maxDevices = devices.toIntOrNull() ?: 0,
                                    allowStream = allowMedia,
                                    maxBitrate = bitrate.toIntOrNull() ?: 0,
                                    allowDownload = allowMedia,
                                    active = active,
                                    sortOrder = sortOrder.toIntOrNull() ?: 0,
                                    durationDays = durationDays.toIntOrNull() ?: 30,
                                    huaweiProductId = huaweiProductId.trim().takeIf { it.isNotEmpty() },
                                    huaweiProductType = huaweiProductType.trim().ifEmpty { "non_renewable" },
                                ),
                            )
                        }.onSuccess(onSaved).onFailure { error = it.message }
                        busy = false
                    }
                },
            ) { Text(strings.saveAction, style = StarTheme.typography.caption) }
            TextButton(
                enabled = !busy && api.canWrite,
                colors = ButtonDefaults.textButtonColors(contentColor = StarTheme.colors.error),
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        runSuspendCatching { api.deletePlan(plan.code) }
                            .onSuccess { onDeleted() }
                            .onFailure { error = it.message }
                        busy = false
                    }
                },
            ) { Text(strings.deletePlanAction, style = StarTheme.typography.caption) }
        }
        error?.let { Hint(it, isError = true) }
    }
}
