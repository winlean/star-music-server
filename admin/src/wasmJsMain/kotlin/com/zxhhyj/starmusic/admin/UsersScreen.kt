package com.zxhhyj.starmusic.admin

import kotlin.coroutines.cancellation.CancellationException

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zxhhyj.music.protocol.admin.AdminPlanDto
import com.zxhhyj.music.protocol.admin.AdminSubscriptionEventDto
import com.zxhhyj.music.protocol.admin.AdminTrackDto
import com.zxhhyj.music.protocol.admin.AdminUsageResponse
import com.zxhhyj.music.protocol.admin.AdminUserDeviceDto
import com.zxhhyj.music.protocol.admin.AdminUserDto
import com.zxhhyj.music.protocol.admin.AdminUserSessionDto
import com.zxhhyj.starmusic.admin.resources.Res
import com.zxhhyj.starmusic.admin.resources.ic_material_search
import com.zxhhyj.ui.basic.AppSearchTextField
import com.zxhhyj.ui.basic.AppTab
import com.zxhhyj.ui.basic.Button
import com.zxhhyj.ui.basic.ButtonDefaults
import com.zxhhyj.ui.basic.Icon
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.basic.item.Item
import com.zxhhyj.ui.basic.item.ItemDivider
import com.zxhhyj.ui.basic.item.ItemTint
import com.zxhhyj.ui.theme.LocalAppWindowSize
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.adaptiveContentHorizontalPadding
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.vectorResource

/**
 * 用户页：左边是筛选 + 搜索 + 列表，右边是详情。
 *
 * 宽屏（≥960dp）左右并排；中等窗口和窄屏把详情作为整页浮层盖上来——
 * 与播放器的列表/详情处理一致，不会在 600dp 宽的窗口里挤成两条。
 */
@Composable
fun UsersScreen(api: AdminApi) {
    val strings = LocalAdminStrings.current
    val sideBySide = LocalAppWindowSize.current.isExpanded
    var query by remember { mutableStateOf("") }
    var statusFilter by remember { mutableStateOf("") }
    var planFilter by remember { mutableStateOf("") }
    var expiringOnly by remember { mutableStateOf(false) }
    var expiredOnly by remember { mutableStateOf(false) }
    var plans by remember { mutableStateOf<List<AdminPlanDto>>(emptyList()) }
    var rows by remember { mutableStateOf<List<AdminUserDto>>(emptyList()) }
    var total by remember { mutableStateOf(0) }
    var nextCursor by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<AdminUserDto?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun currentStatus(): String? = statusFilter.ifBlank { null }
    fun currentPlan(): String? = planFilter.ifBlank { null }
    fun currentExpiringDays(): Int? = if (expiringOnly) 7 else null
    fun currentExpired(): Boolean? = if (expiredOnly) true else null

    suspend fun load(reset: Boolean) {
        busy = true
        error = null
        try {
            val page = api.users(
                query = query,
                cursor = if (reset) null else nextCursor,
                status = currentStatus(),
                plan = currentPlan(),
                expiringDays = currentExpiringDays(),
                expired = currentExpired(),
            )
            rows = if (reset) page.users else rows + page.users
            nextCursor = page.nextCursor
            total = page.total
            loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: strings.loadFailed
        } finally {
            busy = false
        }
    }

    LaunchedEffect(Unit) {
        runSuspendCatching { api.plans() }.onSuccess { plans = it.plans }
        load(true)
    }

    Box(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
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
                    AppSearchTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = strings.searchLabel,
                        leadingIcon = {
                            Icon(
                                imageVector = vectorResource(Res.drawable.ic_material_search),
                                contentDescription = null,
                                modifier = Modifier.size(StarTheme.sizes.icon),
                            )
                        },
                        modifier = Modifier.weight(1f).widthIn(max = StarTheme.layout.searchMaxWidth),
                    )
                    Button(enabled = !busy, onClick = { scope.launch { load(true) } }) {
                        Text(strings.searchAction, style = StarTheme.typography.caption)
                    }
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            query = ""
                            statusFilter = ""
                            planFilter = ""
                            expiringOnly = false
                            expiredOnly = false
                            scope.launch { load(true) }
                        },
                    ) { Text(strings.resetAction, style = StarTheme.typography.caption) }
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            error = null
                            scope.launch {
                                runSuspendCatching {
                                    api.exportUsers(
                                        query = query,
                                        status = currentStatus(),
                                        plan = currentPlan(),
                                        expiringDays = currentExpiringDays(),
                                        expired = currentExpired(),
                                    )
                                }.onSuccess { downloadTextFile("users.csv", it) }
                                    .onFailure { error = it.message ?: strings.loadFailed }
                                busy = false
                            }
                        },
                    ) { Text(strings.exportUsersAction, style = StarTheme.typography.caption) }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = adaptiveContentHorizontalPadding),
                    verticalArrangement = Arrangement.spacedBy(StarTheme.spacing.xs),
                ) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
                    ) {
                        Text(
                            text = strings.fieldStatus,
                            style = StarTheme.typography.caption,
                            color = StarTheme.colors.onSurfaceVariant,
                        )
                        ChoiceChips(
                            options = listOf(
                                "" to strings.allLabel,
                                "active" to strings.statusActive,
                                "disabled" to strings.statusDisabled,
                            ),
                            selected = statusFilter,
                            onSelect = { statusFilter = it },
                        )
                        Spacer(Modifier.width(StarTheme.spacing.md))
                        Text(
                            text = strings.filterPlanLabel,
                            style = StarTheme.typography.caption,
                            color = StarTheme.colors.onSurfaceVariant,
                        )
                        ChoiceChips(
                            options = listOf("" to strings.allLabel) + plans.map { it.code to it.code },
                            selected = planFilter,
                            onSelect = { planFilter = it },
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.xl),
                    ) {
                        ToggleRow(strings.filterExpiring, expiringOnly, onChange = { expiringOnly = it })
                        ToggleRow(strings.filterExpired, expiredOnly, onChange = { expiredOnly = it })
                    }
                }

                error?.let {
                    Column(
                        Modifier
                            .padding(horizontal = adaptiveContentHorizontalPadding)
                            .padding(top = StarTheme.spacing.xs),
                    ) {
                        Hint(it, isError = true)
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = strings.totalUsers(total),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = adaptiveContentHorizontalPadding)
                            .padding(top = StarTheme.spacing.sm, bottom = StarTheme.spacing.xs),
                        style = StarTheme.typography.caption,
                        color = StarTheme.colors.onSurfaceVariant,
                    )
                    AdminRowsSection(null) {
                        if (!loaded && error == null) {
                            ItemTint { Text(strings.loading) }
                        } else if (rows.isEmpty()) {
                            ItemTint { Text(strings.noUsers) }
                        }
                        rows.forEachIndexed { index, row ->
                            UserRow(
                                row = row,
                                selected = selected?.id == row.id,
                                onClick = { selected = row },
                            )
                            if (index != rows.lastIndex) ItemDivider()
                        }
                    }
                    if (nextCursor != null) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                            TextButton(
                                enabled = !busy,
                                onClick = { scope.launch { load(false) } },
                            ) { Text(strings.loadMore, style = StarTheme.typography.caption) }
                        }
                    }
                    Spacer(Modifier.height(StarTheme.spacing.xl))
                }
            }

            if (sideBySide) {
                Box(
                    Modifier
                        .width(StarTheme.sizes.border)
                        .fillMaxHeight()
                        .background(StarTheme.colors.outline),
                )
                Box(Modifier.width(460.dp).fillMaxHeight()) {
                    val current = selected
                    if (current == null) {
                        EmptyHint(strings.selectUserHint)
                    } else {
                        UserDetailPane(
                            api = api,
                            user = current,
                            onUpdated = { updated ->
                                selected = updated
                                rows = rows.map { if (it.id == updated.id) updated else it }
                            },
                        )
                    }
                }
            }
        }

        if (!sideBySide) {
            val current = selected
            if (current != null) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(StarTheme.colors.background),
                ) {
                    UserDetailPane(
                        api = api,
                        user = current,
                        onClose = { selected = null },
                        onUpdated = { updated ->
                            selected = updated
                            rows = rows.map { if (it.id == updated.id) updated else it }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyHint(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text = text,
            style = StarTheme.typography.caption,
            color = StarTheme.colors.onSurfaceVariant,
        )
    }
}

@Composable
private fun UserRow(row: AdminUserDto, selected: Boolean, onClick: () -> Unit) {
    val strings = LocalAdminStrings.current
    Box(
        Modifier.background(
            if (selected) StarTheme.colors.selectedContainer else Color.Transparent,
        ),
    ) {
        Item(
            text = {
                Text(
                    text = row.email.ifBlank { row.id },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            subText = {
                Text(
                    text = row.id,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            actions = {
                Text(
                    text = if (row.status == "active") row.plan else "${row.plan} · ${row.status}",
                    style = StarTheme.typography.caption,
                    color = StarTheme.colors.primary,
                )
                Text(
                    text = strings.usedOf(formatBytes(row.usedBytes), formatBytes(row.quotaBytes)),
                    style = StarTheme.typography.micro,
                    color = StarTheme.colors.onSurfaceVariant,
                )
            },
            onClick = onClick,
        )
    }
}

@Composable
private fun UserDetailPane(
    api: AdminApi,
    user: AdminUserDto,
    onUpdated: (AdminUserDto) -> Unit,
    onClose: (() -> Unit)? = null,
) {
    val strings = LocalAdminStrings.current
    val scope = rememberCoroutineScope()
    var plans by remember { mutableStateOf<List<AdminPlanDto>>(emptyList()) }
    var deviceLimitEnforced by remember { mutableStateOf(false) }
    var selectedPlan by remember(user.id) { mutableStateOf(user.plan) }
    var days by remember(user.id) { mutableStateOf("30") }
    var quotaGb by remember(user.id) { mutableStateOf((user.quotaBytes / GB).toString()) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var usage by remember { mutableStateOf<AdminUsageResponse?>(null) }
    var history by remember { mutableStateOf<List<AdminSubscriptionEventDto>?>(null) }
    var sessions by remember { mutableStateOf<List<AdminUserSessionDto>?>(null) }
    var devices by remember { mutableStateOf<List<AdminUserDeviceDto>?>(null) }
    var tracks by remember { mutableStateOf<List<AdminTrackDto>?>(null) }

    suspend fun reloadSessions() {
        runSuspendCatching { api.userSessions(user.id) }.onSuccess { sessions = it.sessions }.onFailure { error = it.message }
    }

    suspend fun reloadTracks() {
        runSuspendCatching { api.userTracks(user.id, includeDeleted = true) }
            .onSuccess { tracks = it.tracks }
            .onFailure { error = it.message }
    }

    suspend fun reloadHistory() {
        runSuspendCatching { api.subscriptionHistory(user.id) }.onSuccess { history = it.events }.onFailure { error = it.message }
    }

    LaunchedEffect(user.id) {
        usage = null
        history = null
        sessions = null
        devices = null
        tracks = null
        error = null
        notice = null
        runSuspendCatching { api.usage(user.id) }.onSuccess { usage = it }.onFailure { error = it.message }
        reloadHistory()
        reloadSessions()
        runSuspendCatching { api.userDevices(user.id) }.onSuccess { devices = it.devices }.onFailure { error = it.message }
        reloadTracks()
    }

    LaunchedEffect(Unit) {
        runSuspendCatching {
            val response = api.plans()
            plans = response.plans
            deviceLimitEnforced = response.deviceLimitEnforced
        }.onFailure { error = it.message }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        if (onClose != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = adaptiveContentHorizontalPadding,
                        vertical = StarTheme.spacing.sm,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onClose) {
                    Text(strings.closeAction, style = StarTheme.typography.caption)
                }
            }
        }

        AdminSection(strings.userDetail) {
            InfoLine(strings.fieldId, user.id)
            InfoLine(strings.fieldEmail, user.email)
            InfoLine(strings.fieldStatus, user.status)
            InfoLine(strings.fieldCurrentPlan, user.plan)
            InfoLine(strings.fieldPlanSource, user.planSource ?: "-")
            InfoLine(strings.fieldExpiresAt, user.planExpiresAt?.let { formatMillis(it) } ?: "-")
            InfoLine(
                label = strings.fieldStorage,
                value = strings.storageSummary(
                    formatBytes(user.usedBytes),
                    formatBytes(user.pendingBytes),
                    formatBytes(user.quotaBytes),
                ),
            )
            if (!api.canWrite) Hint(strings.readOnlyHint)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    enabled = !busy && api.canWrite,
                    colors = if (user.status == "active") {
                        ButtonDefaults.buttonColors(backgroundColor = StarTheme.colors.error)
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                    onClick = {
                        busy = true
                        error = null
                        notice = null
                        scope.launch {
                            runSuspendCatching {
                                api.setUserStatus(user.id, if (user.status == "active") "disabled" else "active")
                            }.onSuccess(onUpdated).onFailure { error = it.message }
                            busy = false
                        }
                    },
                ) {
                    Text(
                        text = if (user.status == "active") strings.disableUserAction else strings.enableUserAction,
                        style = StarTheme.typography.caption,
                    )
                }
                TextButton(
                    enabled = !busy && api.canWrite,
                    onClick = {
                        busy = true
                        error = null
                        notice = null
                        scope.launch {
                            runSuspendCatching { api.sendResetCode(user.id) }
                                .onSuccess { notice = strings.resetCodeSent }
                                .onFailure { error = it.message }
                            busy = false
                        }
                    },
                ) { Text(strings.resetCodeAction, style = StarTheme.typography.caption) }
            }
        }

        AdminSection(strings.grantTitle) {
            PlanChooser(
                plans = plans,
                selected = selectedPlan,
                onSelect = { selectedPlan = it },
            )
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
            ) {
                LabeledField(
                    label = strings.daysLabel,
                    value = days,
                    onValueChange = { days = it.filter { c -> c.isDigit() } },
                    modifier = Modifier.width(110.dp),
                )
                Button(
                    enabled = !busy && api.canWrite,
                    onClick = {
                        busy = true
                        error = null
                        notice = null
                        scope.launch {
                            runSuspendCatching {
                                api.grantPlan(user.id, selectedPlan, days.toIntOrNull() ?: 0)
                            }.onSuccess {
                                onUpdated(it)
                                reloadHistory()
                            }.onFailure { error = it.message }
                            busy = false
                        }
                    },
                ) { Text(strings.grantAction, style = StarTheme.typography.caption) }
            }
            Hint(strings.grantHint)
            TextButton(
                enabled = !busy && api.canWrite && user.plan != "free",
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        runSuspendCatching { api.revokePlan(user.id) }
                            .onSuccess {
                                onUpdated(it)
                                reloadHistory()
                            }
                            .onFailure { error = it.message }
                        busy = false
                    }
                },
                colors = ButtonDefaults.textButtonColors(contentColor = StarTheme.colors.error),
            ) { Text(strings.revokeAction, style = StarTheme.typography.caption) }
        }

        AdminSection(strings.quotaTitle) {
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
            ) {
                LabeledField(
                    label = strings.gbLabel,
                    value = quotaGb,
                    onValueChange = { quotaGb = it.filter { c -> c.isDigit() } },
                    modifier = Modifier.width(140.dp),
                )
                Button(
                    enabled = !busy && api.canWrite,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            runSuspendCatching {
                                api.setQuota(user.id, (quotaGb.toLongOrNull() ?: 0L) * GB)
                            }.onSuccess(onUpdated).onFailure { error = it.message }
                            busy = false
                        }
                    },
                ) { Text(strings.saveAction, style = StarTheme.typography.caption) }
            }
        }

        AdminSection(strings.trafficTitle) {
            val used = usage
            when {
                used == null -> Hint(strings.loading)
                used.days.isEmpty() -> Hint(strings.noTraffic)
                else -> {
                    Text(
                        text = strings.trafficTotals(
                            formatBytes(used.totalBytesOut),
                            formatBytes(used.totalBytesIn),
                        ),
                        style = StarTheme.typography.micro,
                    )
                    val peak = used.days.maxOfOrNull { it.bytesOut }?.coerceAtLeast(1L) ?: 1L
                    used.days.takeLast(7).forEach { day ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = day.day,
                                style = StarTheme.typography.micro,
                                fontFamily = FontFamily.Monospace,
                                color = StarTheme.colors.onSurfaceVariant,
                                modifier = Modifier.width(84.dp),
                            )
                            Box(
                                Modifier
                                    .width((160 * day.bytesOut / peak).toInt().coerceAtLeast(2).dp)
                                    .height(10.dp)
                                    .background(StarTheme.colors.primary, StarTheme.shapes.pill),
                            )
                            Spacer(Modifier.width(StarTheme.spacing.sm))
                            Text(formatBytes(day.bytesOut), style = StarTheme.typography.micro)
                        }
                    }
                }
            }
        }

        AdminSection(strings.historyTitle) {
            val events = history
            when {
                events == null -> Hint(strings.loading)
                events.isEmpty() -> Hint(strings.noHistory)
                else -> events.forEach { event ->
                    Column(Modifier.fillMaxWidth()) {
                        Text(
                            text = "${event.action} · ${event.plan ?: "-"}",
                            style = StarTheme.typography.caption,
                        )
                        Text(
                            text = buildString {
                                event.days?.let { append("${it}d · ") }
                                append(event.source ?: "-")
                                append(" · ")
                                append(formatMillis(event.createdAt))
                                event.expiresAt?.let { append(" → ").append(formatMillis(it)) }
                            },
                            style = StarTheme.typography.micro,
                            color = StarTheme.colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        AdminSection(strings.sessionsTitle) {
            val list = sessions
            when {
                list == null -> Hint(strings.loading)
                list.isEmpty() -> Hint(strings.noSessions)
                else -> {
                    TextButton(
                        enabled = !busy && api.canWrite,
                        onClick = {
                            busy = true
                            error = null
                            notice = null
                            scope.launch {
                                runSuspendCatching { api.revokeUserSessions(user.id) }
                                    .onSuccess { notice = strings.revokedCount(it.revoked); reloadSessions() }
                                    .onFailure { error = it.message }
                                busy = false
                            }
                        },
                    ) { Text(strings.revokeAllSessionsAction, style = StarTheme.typography.caption) }
                    list.forEach { session ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = session.deviceId,
                                    style = StarTheme.typography.caption,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = buildString {
                                        append(session.userAgent ?: "-")
                                        append(" · ")
                                        append(formatMillis(session.lastSeenAt))
                                        append(" · ")
                                        append(if (session.active) strings.sessionActive else strings.sessionRevoked)
                                    },
                                    style = StarTheme.typography.micro,
                                    color = StarTheme.colors.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (session.active) {
                                TextButton(
                                    enabled = !busy && api.canWrite,
                                    onClick = {
                                        busy = true
                                        error = null
                                        notice = null
                                        scope.launch {
                                            runSuspendCatching { api.revokeUserSession(user.id, session.id) }
                                                .onSuccess { reloadSessions() }
                                                .onFailure { error = it.message }
                                            busy = false
                                        }
                                    },
                                ) { Text(strings.revokeSessionAction, style = StarTheme.typography.caption) }
                            }
                        }
                    }
                }
            }
        }

        AdminSection(strings.devicesTitle) {
            val list = devices
            when {
                list == null -> Hint(strings.loading)
                list.isEmpty() -> Hint(strings.noDevices)
                else -> list.forEach { device ->
                    Column(Modifier.fillMaxWidth()) {
                        Text(
                            text = device.name?.takeIf { it.isNotBlank() } ?: device.id,
                            style = StarTheme.typography.caption,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${device.id} · ${formatMillis(device.lastSeen)}",
                            style = StarTheme.typography.micro,
                            color = StarTheme.colors.onSurfaceVariant,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        AdminSection(strings.userTracksTitle) {
            val list = tracks
            when {
                list == null -> Hint(strings.loading)
                list.isEmpty() -> Hint(strings.noTracks)
                else -> list.forEach { track ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = track.title?.takeIf { it.isNotBlank() } ?: track.id,
                                style = StarTheme.typography.caption,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = buildString {
                                    append(track.artist ?: "-")
                                    append(" · ")
                                    append(formatBytes(track.sizeBytes))
                                    if (track.deletedAt != null) append(" · ").append(strings.deletedLabel)
                                },
                                style = StarTheme.typography.micro,
                                color = StarTheme.colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (track.deletedAt != null) {
                            TextButton(
                                enabled = !busy && api.canWrite,
                                onClick = {
                                    busy = true
                                    error = null
                                    scope.launch {
                                        runSuspendCatching { api.restoreTrack(track.id) }
                                            .onSuccess { reloadTracks() }
                                            .onFailure { error = it.message }
                                        busy = false
                                    }
                                },
                            ) { Text(strings.restoreAction, style = StarTheme.typography.caption) }
                        } else {
                            TextButton(
                                enabled = !busy && api.canWrite,
                                onClick = {
                                    busy = true
                                    error = null
                                    scope.launch {
                                        runSuspendCatching { api.deleteTrack(track.id) }
                                            .onSuccess { reloadTracks() }
                                            .onFailure { error = it.message }
                                        busy = false
                                    }
                                },
                                colors = ButtonDefaults.textButtonColors(contentColor = StarTheme.colors.error),
                            ) { Text(strings.takedownAction, style = StarTheme.typography.caption) }
                        }
                    }
                }
            }
        }

        Text(
            text = strings.deviceLimit(deviceLimitEnforced),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = adaptiveContentHorizontalPadding)
                .padding(vertical = StarTheme.spacing.md),
            style = StarTheme.typography.micro,
            color = StarTheme.colors.onSurfaceVariant,
        )

        notice?.let {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = adaptiveContentHorizontalPadding)
                    .padding(bottom = StarTheme.spacing.sm),
            ) {
                Hint(it)
            }
        }

        error?.let {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = adaptiveContentHorizontalPadding)
                    .padding(bottom = StarTheme.spacing.lg),
            ) {
                Hint(it, isError = true)
            }
        }
    }
}

/** 套餐选择：芯片式单选，和播放器的分段控件同一套形状。 */
@Composable
private fun PlanChooser(plans: List<AdminPlanDto>, selected: String, onSelect: (String) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (plans.isEmpty()) {
            Text(
                text = selected,
                style = StarTheme.typography.caption,
                color = StarTheme.colors.onSurfaceVariant,
            )
        }
        plans.forEach { plan ->
            AppTab(selected = plan.code == selected, onClick = { onSelect(plan.code) }) {
                Text(
                    text = "${plan.code} · ${plan.name}",
                    style = StarTheme.typography.caption,
                    maxLines = 1,
                )
            }
        }
    }
}
