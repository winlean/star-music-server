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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.zxhhyj.music.protocol.admin.AdminCreatePlanRequest
import com.zxhhyj.music.protocol.admin.AdminPlanDto
import com.zxhhyj.starmusic.admin.resources.Res
import com.zxhhyj.starmusic.admin.resources.ic_material_refresh
import com.zxhhyj.ui.basic.Button
import com.zxhhyj.ui.basic.ButtonDefaults
import com.zxhhyj.ui.basic.Icon
import com.zxhhyj.ui.basic.LinearProgressIndicator
import com.zxhhyj.ui.basic.RoundColumn
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.adaptiveContentHorizontalPadding
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.vectorResource

/**
 * 套餐编辑。
 *
 * 为什么值得单独一页：套餐是**权益的唯一来源**——能不能在线播放、码率上限、
 * 月流量、设备数、空间全在这里。改完立刻生效（取流时会重新读 `t_plan`），不用重启服务。
 */
@Composable
fun PlansScreen(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var plans by remember { mutableStateOf<List<AdminPlanDto>>(emptyList()) }
    var enforced by remember { mutableStateOf(false) }
    var usedBytes by remember { mutableStateOf(0L) }
    var capacityBytes by remember { mutableStateOf(0L) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    suspend fun reload() {
        runSuspendCatching { api.plans() }
            .onSuccess {
                plans = it.plans
                enforced = it.deviceLimitEnforced
                usedBytes = it.storageUsedBytes
                capacityBytes = it.storageCapacityBytes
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
        ) {
            Text(
                text = strings.plansHint(enforced),
                style = StarTheme.typography.caption,
                color = StarTheme.colors.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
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
        if (!api.canWrite) {
            Column(Modifier.padding(horizontal = adaptiveContentHorizontalPadding)) {
                Hint(strings.readOnlyHint)
            }
        }

        // 总容量护栏：桶只有固定额度时，这个数比单个用户的配额更关键。
        if (capacityBytes > 0) {
            val ratio = (usedBytes.toDouble() / capacityBytes).coerceIn(0.0, 1.0)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = adaptiveContentHorizontalPadding,
                        vertical = StarTheme.spacing.sm,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = strings.bucketLabel,
                    style = StarTheme.typography.caption,
                    color = StarTheme.colors.onSurfaceVariant,
                )
                Spacer(Modifier.width(StarTheme.spacing.md))
                LinearProgressIndicator(
                    progress = ratio.toFloat(),
                    modifier = Modifier.width(240.dp),
                    color = if (ratio > 0.9) StarTheme.colors.error else StarTheme.colors.primary,
                    strokeWidth = 10.dp,
                )
                Spacer(Modifier.width(StarTheme.spacing.md))
                Text(
                    text = strings.bucketSummary(
                        formatBytes(usedBytes),
                        formatBytes(capacityBytes),
                        formatBytes((capacityBytes - usedBytes).coerceAtLeast(0)),
                    ),
                    style = StarTheme.typography.micro,
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            if (api.canWrite) {
                NewPlanEditor(
                    api = api,
                    onCreated = {
                        scope.launch { reload() }
                    },
                )
                Spacer(Modifier.height(StarTheme.spacing.lg))
            }
            plans.forEach { plan ->
                PlanEditor(
                    api = api,
                    plan = plan,
                    onSaved = { updated ->
                        plans = plans.map { if (it.code == updated.code) updated else it }
                    },
                    onDeleted = {
                        plans = plans.filterNot { it.code == plan.code }
                        scope.launch { reload() }
                    },
                )
                Spacer(Modifier.height(StarTheme.spacing.lg))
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
    var quotaGb by remember { mutableStateOf("0") }
    var trafficGb by remember { mutableStateOf("0") }
    var devices by remember { mutableStateOf("1") }
    var bitrate by remember { mutableStateOf("0") }
    var sortOrder by remember { mutableStateOf("0") }
    var durationDays by remember { mutableStateOf("30") }
    var huaweiProductId by remember { mutableStateOf("") }
    var huaweiProductType by remember { mutableStateOf("non_renewable") }
    var allowStream by remember { mutableStateOf(true) }
    var allowDownload by remember { mutableStateOf(true) }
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
            LabeledField(strings.fieldCode, code, { code = it }, Modifier.width(140.dp))
            LabeledField(strings.fieldName, name, { name = it }, Modifier.width(220.dp))
            NumberField(strings.fieldPriceCents, price, { price = it }, 120.dp)
            NumberField(strings.fieldQuotaGb, quotaGb, { quotaGb = it }, 120.dp)
            NumberField(strings.fieldTrafficGb, trafficGb, { trafficGb = it }, 140.dp)
            NumberField(strings.fieldDevices, devices, { devices = it }, 100.dp)
            NumberField(strings.fieldBitrate, bitrate, { bitrate = it }, 130.dp)
            NumberField(strings.fieldSortOrder, sortOrder, { sortOrder = it }, 100.dp)
            NumberField(strings.fieldDurationDays, durationDays, { durationDays = it }, 110.dp)
            LabeledField(strings.fieldHuaweiProductId, huaweiProductId, { huaweiProductId = it }, Modifier.width(200.dp))
            LabeledField(strings.fieldHuaweiProductType, huaweiProductType, { huaweiProductType = it }, Modifier.width(160.dp))
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.xl),
        ) {
            ToggleRow(strings.allowStream, allowStream, onChange = { allowStream = it })
            ToggleRow(strings.allowDownload, allowDownload, onChange = { allowDownload = it })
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
                                    allowStream = allowStream,
                                    maxBitrate = bitrate.toIntOrNull() ?: 0,
                                    allowDownload = allowDownload,
                                    active = active,
                                    sortOrder = sortOrder.toIntOrNull() ?: 0,
                                    durationDays = durationDays.toIntOrNull() ?: 30,
                                    huaweiProductId = huaweiProductId.trim().takeIf { it.isNotEmpty() },
                                    huaweiProductType = huaweiProductType.trim().ifEmpty { "non_renewable" },
                                ),
                            )
                        }.onSuccess {
                            code = ""
                            name = ""
                            price = "0"
                            quotaGb = "0"
                            trafficGb = "0"
                            devices = "1"
                            bitrate = "0"
                            sortOrder = "0"
                            durationDays = "30"
                            huaweiProductId = ""
                            huaweiProductType = "non_renewable"
                            allowStream = true
                            allowDownload = true
                            active = true
                            onCreated()
                        }.onFailure { error = it.message }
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
    // 以 plan 为 key：保存后列表刷新，输入框会同步成服务端返回的新值。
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
    var allowStream by remember(plan) { mutableStateOf(plan.allowStream) }
    var allowDownload by remember(plan) { mutableStateOf(plan.allowDownload) }
    var active by remember(plan) { mutableStateOf(plan.active) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    RoundColumn {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(StarTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
        ) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.Bottom,
            ) {
                Text(
                    text = plan.code,
                    style = StarTheme.typography.labelStrong,
                    fontFamily = FontFamily.Monospace,
                )
                Spacer(Modifier.width(StarTheme.spacing.md))
                LabeledField(
                    label = strings.fieldName,
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.width(240.dp),
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = strings.pricePreview(price.ifBlank { "0" }),
                    style = StarTheme.typography.micro,
                    color = StarTheme.colors.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
                verticalAlignment = Alignment.Bottom,
            ) {
                NumberField(strings.fieldPriceCents, price, { price = it }, 120.dp)
                NumberField(strings.fieldQuotaGb, quotaGb, { quotaGb = it }, 120.dp)
                NumberField(strings.fieldTrafficGb, trafficGb, { trafficGb = it }, 140.dp)
                NumberField(strings.fieldDevices, devices, { devices = it }, 100.dp)
                NumberField(strings.fieldBitrate, bitrate, { bitrate = it }, 130.dp)
                NumberField(strings.fieldSortOrder, sortOrder, { sortOrder = it }, 100.dp)
                NumberField(strings.fieldDurationDays, durationDays, { durationDays = it }, 110.dp)
                LabeledField(strings.fieldHuaweiProductId, huaweiProductId, { huaweiProductId = it }, Modifier.width(200.dp))
                LabeledField(strings.fieldHuaweiProductType, huaweiProductType, { huaweiProductType = it }, Modifier.width(160.dp))
            }

            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.xl),
            ) {
                ToggleRow(strings.allowStream, allowStream, onChange = { allowStream = it }, enabled = api.canWrite)
                ToggleRow(strings.allowDownload, allowDownload, onChange = { allowDownload = it }, enabled = api.canWrite)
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
                                        allowStream = allowStream,
                                        maxBitrate = bitrate.toIntOrNull() ?: 0,
                                        allowDownload = allowDownload,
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

            Hint(strings.planHint)
            error?.let { Hint(it, isError = true) }
        }
    }
}
