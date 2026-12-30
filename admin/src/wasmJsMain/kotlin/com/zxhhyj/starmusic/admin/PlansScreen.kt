package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zxhhyj.music.protocol.admin.AdminCreatePlanRequest
import com.zxhhyj.music.protocol.admin.AdminPlanDto
import com.zxhhyj.ui.basic.Button
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.basic.item.ItemDivider
import com.zxhhyj.ui.theme.StarTheme
import kotlinx.coroutines.launch

@Composable
fun PlansScreen(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var plans by remember { mutableStateOf<List<AdminPlanDto>>(emptyList()) }
    var enforced by remember { mutableStateOf(false) }
    var editingCode by remember { mutableStateOf<String?>(null) }
    var showCreate by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    val scroll = rememberScrollState()

    suspend fun reload() {
        loading = true
        runSuspendCatching { api.plans() }
            .onSuccess {
                plans = it.plans
                enforced = it.deviceLimitEnforced
                error = null
            }
            .onFailure { error = it.message ?: strings.loadFailed }
        loading = false
    }

    LaunchedEffect(Unit) { reload() }

    Column(Modifier.fillMaxSize()) {
        PageHeader(strings.navPlans, loading, onRefresh = { scope.launch { reload() } }) {
            if (api.canWrite) {
                if (showCreate) {
                    TextButton(onClick = { showCreate = false }) { Text(strings.cancelAction) }
                } else {
                    CreateAction(strings.newPlanTitle, !loading) {
                        showCreate = true
                        editingCode = null
                        scope.launch { scroll.scrollTo(0) }
                    }
                }
            }
        }
        MessageLine(error, error = true)
        if (!api.canWrite) MessageLine(strings.readOnlyHint)

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(scroll),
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

            if (!loading && error == null) MessageLine(strings.plansHint(enforced))
            AdminRowsSection(null) {
                if (plans.isEmpty() && error == null) ListMessage(if (loading) strings.loading else strings.noPlans)
                val table = hasTableSpace
                if (table && plans.isNotEmpty()) {
                    PlanRow(null, true, api.canWrite)
                    DividerLine()
                }
                plans.forEachIndexed { index, plan ->
                    val expanded = editingCode == plan.code
                    PlanRow(plan, table, api.canWrite, expanded) {
                        editingCode = if (expanded) null else plan.code
                        if (!expanded) showCreate = false
                    }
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
private fun PlanRow(
    plan: AdminPlanDto?, table: Boolean, editable: Boolean,
    expanded: Boolean = false, onEdit: () -> Unit = {},
) {
    val s = LocalAdminStrings.current
    val price = plan?.let { "${s.yuan(formatYuan(it.priceCents))} / ${s.planDuration(it.durationDays)}" }
    val bitrate = plan?.maxBitrate?.takeIf { it > 0 }?.let { "≤ ${it / 1000} kbps" }
    val status = if (plan?.active == true) s.enabledLabel else s.disabledLabel
    val action: @Composable () -> Unit = {
        if (editable) {
            if (plan == null) Spacer(Modifier.width(84.dp))
            else TextButton(onClick = onEdit, modifier = Modifier.width(84.dp)) {
                Text(if (expanded) s.collapseAction else s.editAction, style = StarTheme.typography.label)
            }
        }
    }
    if (table) {
        TableRow {
            val header = plan == null
            TableCell(plan?.name ?: s.fieldName, 1.45f, header, plan?.let { listOfNotNull(it.code, it.huaweiProductId).joinToString(" · ") })
            TableCell(price ?: s.planPrice, 1.25f, header)
            TableCell(plan?.let { formatBytes(it.quotaBytes) } ?: s.fieldStorage, .82f, header)
            TableCell(plan?.let { formatBytes(it.trafficBytes) } ?: s.monthlyTraffic, 1.04f, header, bitrate)
            TableCell(plan?.maxDevices?.toString() ?: s.fieldDevices, .76f, header)
            if (plan == null) TableCell(s.fieldStatus, .9f, true)
            else Box(Modifier.weight(.9f)) { StatusLabel(status, plan.active) }
            action()
        }
    } else if (plan != null) {
        ListRow(
            title = "${plan.name} (${plan.code})",
            subtitle = "$price · $status",
            detail = listOfNotNull(
                "${s.fieldStorage} ${formatBytes(plan.quotaBytes)}",
                "${s.monthlyTraffic} ${formatBytes(plan.trafficBytes)}",
                "${s.fieldDevices} ${plan.maxDevices}", bitrate, plan.huaweiProductId,
            ).joinToString(" · "),
        ) { action() }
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
        FormGrid(3, minWidth = 156.dp) { width ->
            LabeledField(strings.fieldCode, code, { code = it }, Modifier.width(width))
            LabeledField(strings.fieldName, name, { name = it }, Modifier.width(width))
            NumberField(strings.fieldPriceCents, price, { price = it }, width)
            NumberField(strings.fieldDurationDays, durationDays, { durationDays = it }, width)
            NumberField(strings.fieldQuotaGb, quotaGb, { quotaGb = it }, width)
            NumberField(strings.fieldTrafficGb, trafficGb, { trafficGb = it }, width)
        }
        FormGrid(3, minWidth = 156.dp) { width ->
            NumberField(strings.fieldDevices, devices, { devices = it }, width)
            NumberField(strings.fieldBitrate, bitrate, { bitrate = it }, width)
            NumberField(strings.fieldSortOrder, sortOrder, { sortOrder = it }, width)
            LabeledField(strings.fieldHuaweiProductId, huaweiProductId, { huaweiProductId = it }, Modifier.width(width))
            LabeledField(strings.fieldHuaweiProductType, huaweiProductType, { huaweiProductType = it }, Modifier.width(width))
        }
        ActionRow {
            ToggleRow("${strings.allowStream} / ${strings.allowDownload}", allowMedia, onChange = { allowMedia = it })
            ToggleRow(strings.fieldActive, active, onChange = { active = it })
        }
        Hint(strings.planHint)
        ActionRow {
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
        FormGrid(3, minWidth = 156.dp) { width ->
            LabeledField(strings.fieldName, name, { name = it }, Modifier.width(width))
            NumberField(strings.fieldPriceCents, price, { price = it }, width)
            NumberField(strings.fieldDurationDays, durationDays, { durationDays = it }, width)
            NumberField(strings.fieldQuotaGb, quotaGb, { quotaGb = it }, width)
            NumberField(strings.fieldTrafficGb, trafficGb, { trafficGb = it }, width)
        }
        FormGrid(3, minWidth = 156.dp) { width ->
            NumberField(strings.fieldDevices, devices, { devices = it }, width)
            NumberField(strings.fieldBitrate, bitrate, { bitrate = it }, width)
            NumberField(strings.fieldSortOrder, sortOrder, { sortOrder = it }, width)
            LabeledField(strings.fieldHuaweiProductId, huaweiProductId, { huaweiProductId = it }, Modifier.width(width))
            LabeledField(strings.fieldHuaweiProductType, huaweiProductType, { huaweiProductType = it }, Modifier.width(width))
        }
        ActionRow {
            ToggleRow("${strings.allowStream} / ${strings.allowDownload}", allowMedia, onChange = { allowMedia = it }, enabled = api.canWrite)
            ToggleRow(strings.fieldActive, active, onChange = { active = it }, enabled = api.canWrite)
        }
        Hint(strings.planHint)
        ActionRow {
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
            DestructiveAction(strings.deletePlanAction, plan.name, !busy && api.canWrite) {
                busy = true
                error = null
                scope.launch {
                    runSuspendCatching { api.deletePlan(plan.code) }
                        .onSuccess { onDeleted() }
                        .onFailure { error = it.message }
                    busy = false
                }
            }
        }
        error?.let { Hint(it, isError = true) }
    }
}
