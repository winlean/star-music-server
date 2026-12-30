package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zxhhyj.music.protocol.admin.AdminPlanDto
import com.zxhhyj.music.protocol.admin.AdminPlanListResponse
import com.zxhhyj.music.protocol.admin.AdminSubscriptionEventDto
import com.zxhhyj.music.protocol.admin.AdminTrackDto
import com.zxhhyj.music.protocol.admin.AdminUsageResponse
import com.zxhhyj.music.protocol.admin.AdminUserDeviceDto
import com.zxhhyj.music.protocol.admin.AdminUserDto
import com.zxhhyj.music.protocol.admin.AdminUserSessionDto
import com.zxhhyj.starmusic.admin.resources.Res
import com.zxhhyj.starmusic.admin.resources.ic_material_clear
import com.zxhhyj.starmusic.admin.resources.ic_material_export
import com.zxhhyj.starmusic.admin.resources.ic_material_filter_alt
import com.zxhhyj.starmusic.admin.resources.ic_material_keyboard_arrow_right
import com.zxhhyj.starmusic.admin.resources.ic_material_search
import com.zxhhyj.ui.basic.AppSearchTextField
import com.zxhhyj.ui.basic.Button
import com.zxhhyj.ui.basic.IconButton
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.theme.LocalAppWindowSize
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.adaptiveContentHorizontalPadding
import kotlinx.coroutines.launch

private data class UserFilter(
    val query: String = "",
    val status: String = "",
    val plan: String = "",
    val expiry: String = "",
) {
    val days get() = if (expiry == "soon") 7 else null
    val expired get() = if (expiry == "expired") true else null
}

@Composable
fun UsersScreen(api: AdminApi, expiring: Boolean = false) {
    val strings = LocalAdminStrings.current
    var filters by remember { mutableStateOf(UserFilter(expiry = if (expiring) "soon" else "")) }
    var query by remember { mutableStateOf("") }
    var showFilters by remember { mutableStateOf(expiring) }
    var catalog by remember { mutableStateOf<AdminPlanListResponse?>(null) }
    val plans = catalog?.plans.orEmpty()
    var rows by remember { mutableStateOf<List<AdminUserDto>>(emptyList()) }
    var total by remember { mutableStateOf(0) }
    var nextCursor by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<AdminUserDto?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(true) }
    var loaded by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val listScroll = rememberScrollState()

    suspend fun load(reset: Boolean, request: UserFilter) {
        busy = true
        error = null
        runSuspendCatching {
            api.users(
                query = request.query,
                cursor = if (reset) null else nextCursor,
                status = request.status.ifBlank { null },
                plan = request.plan.ifBlank { null },
                expiringDays = request.days,
                expired = request.expired,
            )
        }.onSuccess { page ->
            filters = request
            rows = if (reset) page.users else rows + page.users
            nextCursor = page.nextCursor
            total = page.total
            loaded = true
            if (reset) selected = null
        }.onFailure { error = it.message ?: strings.loadFailed }
        busy = false
    }

    fun search(request: UserFilter = filters.copy(query = query.trim())) {
        if (!busy) scope.launch {
            load(true, request)
            listScroll.scrollTo(0)
        }
    }

    fun export() {
        busy = true
        error = null
        scope.launch {
            runSuspendCatching {
                api.exportUsers(filters.query, filters.status.ifBlank { null }, filters.plan.ifBlank { null },
                    filters.days, filters.expired)
            }.onSuccess { downloadTextFile("users.csv", it) }
                .onFailure { error = it.message ?: strings.loadFailed }
            busy = false
        }
    }

    LaunchedEffect(api) {
        load(true, filters)
        runSuspendCatching { api.plans() }.onSuccess { catalog = it }.onFailure { error = it.message }
    }

    val current = selected
    val split = LocalAppWindowSize.current.width >= 1180.dp
    val showList = current == null || split
    Column(Modifier.fillMaxSize()) {
        PageHeader(if (showList) strings.navUsers else strings.userDetail) {
            if (showList) {
                if (LocalAppWindowSize.current.isCompact) {
                    IconButton(onClick = ::export, enabled = !busy) {
                        AdminIcon(Res.drawable.ic_material_export, strings.exportUsersAction, accentText)
                    }
                } else {
                    TextButton(onClick = ::export, enabled = !busy) {
                        AdminIcon(Res.drawable.ic_material_export)
                        Spacer(Modifier.width(6.dp))
                        Text(strings.exportUsersAction, style = StarTheme.typography.label)
                    }
                }
            }
        }
        Row(Modifier.fillMaxSize()) {
            if (showList) {
                Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(listScroll).padding(bottom = 24.dp)) {
                    AdminSection(null) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AppSearchTextField(
                                value = query,
                                onValueChange = { query = it },
                                placeholder = if (LocalAppWindowSize.current.width < 390.dp) strings.fieldEmail else strings.searchLabel,
                                modifier = Modifier.weight(1f),
                                leadingIcon = { AdminIcon(Res.drawable.ic_material_search) },
                                keyboardActions = KeyboardActions(onSearch = { search() }),
                            )
                            Button(enabled = !busy, onClick = { search() }) {
                                Text(strings.searchAction, style = StarTheme.typography.label)
                            }
                            val active = filters.status.isNotBlank() || filters.expiry.isNotBlank() || filters.plan.isNotBlank()
                            if (LocalAppWindowSize.current.isCompact) {
                                IconButton(onClick = { showFilters = !showFilters }) {
                                    AdminIcon(Res.drawable.ic_material_filter_alt, strings.filterAction, if (active || showFilters) accentText else secondaryText)
                                }
                            } else {
                                TextButton(onClick = { showFilters = !showFilters }) {
                                    AdminIcon(Res.drawable.ic_material_filter_alt)
                                    Spacer(Modifier.width(4.dp))
                                    Text(if (showFilters) strings.collapseAction else strings.filterAction, style = StarTheme.typography.label)
                                }
                            }
                        }
                        if (showFilters) {
                            DividerLine()
                            FilterOptions(strings.fieldStatus, listOf("active" to strings.statusActive,
                                "disabled" to strings.statusDisabled), filters.status, busy) {
                                search(filters.copy(status = it, query = query.trim()))
                            }
                            FilterOptions(strings.filterPlanLabel, plans.map { it.code to it.name.ifBlank { it.code } },
                                filters.plan, busy) { search(filters.copy(plan = it, query = query.trim())) }
                            FilterOptions(strings.expiryLabel, listOf("soon" to strings.filterExpiring,
                                "expired" to strings.filterExpired), filters.expiry, busy) {
                                search(filters.copy(expiry = it, query = query.trim()))
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal = adaptiveContentHorizontalPadding).height(48.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (loaded) {
                            val summary = buildList {
                                add(strings.totalUsers(total))
                                if (!showFilters) {
                                    if (filters.status.isNotBlank()) add(if (filters.status == "active") strings.statusActive else strings.statusDisabled)
                                    if (filters.plan.isNotBlank()) add(plans.firstOrNull { it.code == filters.plan }?.name ?: filters.plan)
                                    if (filters.days != null) add(strings.filterExpiring)
                                    if (filters.expired == true) add(strings.filterExpired)
                                }
                            }
                            Text(summary.joinToString(" · "), Modifier.weight(1f), style = StarTheme.typography.caption,
                                color = secondaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        } else Spacer(Modifier.weight(1f))
                        if (filters != UserFilter() || query.isNotBlank()) {
                            TextButton(enabled = !busy, onClick = {
                                query = ""
                                showFilters = false
                                search(UserFilter())
                            }) { Text(strings.resetAction, style = StarTheme.typography.label) }
                        }
                    }
                    MessageLine(error, error = true)
                    val table = current == null && hasTableSpace
                    AdminRowsSection(null) {
                        if (!loaded && busy) ListMessage(strings.loading)
                        if (loaded && rows.isEmpty()) ListMessage(strings.noUsers)
                        if (table && rows.isNotEmpty()) {
                            UserColumns(null, false, true, null)
                            DividerLine()
                        }
                        rows.forEachIndexed { index, row ->
                            if (index > 0) DividerLine()
                            UserColumns(row, row.id == current?.id, table,
                                plans.firstOrNull { it.code == row.plan }?.name) { selected = row }
                        }
                    }
                    if (nextCursor != null) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                            TextButton(enabled = !busy, onClick = { scope.launch { load(false, filters) } }) {
                                Text(strings.loadMore, style = StarTheme.typography.label)
                            }
                        }
                    }
                }
            }
            if (current != null) {
                Box(if (split) Modifier.width(470.dp).fillMaxHeight() else Modifier.fillMaxSize()) {
                    key(current.id) {
                        UserDetailPane(api, current, catalog, onClose = { selected = null }, onUpdated = { updated ->
                            selected = updated
                            rows = rows.map { if (it.id == updated.id) updated else it }
                        })
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterOptions(
    title: String, options: List<Pair<String, String>>, value: String, busy: Boolean, onChoose: (String) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.width(80.dp), color = secondaryText, style = StarTheme.typography.caption)
        ChoiceChips(listOf("" to LocalAdminStrings.current.allLabel) + options, value, onChoose, Modifier.weight(1f), !busy)
    }
}

@Composable
private fun UserColumns(
    row: AdminUserDto?, selected: Boolean, table: Boolean, plan: String?, onClick: (() -> Unit)? = null,
) {
    val s = LocalAdminStrings.current
    val active = row?.status == "active"
    Row(
        Modifier.fillMaxWidth()
            .background(if (selected) StarTheme.colors.selectedContainer else Color.Transparent)
            .then(if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (row == null) {
            Text(s.fieldEmail, Modifier.weight(2.1f), style = StarTheme.typography.labelStrong)
            Text(s.fieldStatus, Modifier.weight(.8f), style = StarTheme.typography.labelStrong)
            Text(s.fieldCurrentPlan, Modifier.weight(.9f), style = StarTheme.typography.labelStrong)
            Text(s.fieldStorage, Modifier.weight(1.25f), style = StarTheme.typography.labelStrong)
            Text(s.fieldExpiresAt, Modifier.weight(1.1f), style = StarTheme.typography.labelStrong)
            Spacer(Modifier.width(18.dp))
            return@Row
        }
        val usage = "${formatBytes(row.usedBytes)} / ${formatBytes(row.quotaBytes)}"
        Row(Modifier.weight(2.1f), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (LocalAppWindowSize.current.width >= 380.dp) InitialAvatar(row.email.ifBlank { row.id })
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(row.email.ifBlank { row.id }, style = StarTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Hint(if (table) row.id else "${plan ?: row.plan} · $usage")
            }
        }
        Box(if (table) Modifier.weight(.8f) else Modifier) {
            StatusLabel(if (active) s.statusActive else s.statusDisabled, active)
        }
        if (table) {
            Text(plan ?: row.plan, Modifier.weight(.9f), style = StarTheme.typography.label)
            Column(Modifier.weight(1.25f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(usage, style = StarTheme.typography.caption)
                if (row.quotaBytes > 0) {
                    val ratio = (row.usedBytes.toFloat() / row.quotaBytes).coerceIn(0f, 1f)
                    Box(Modifier.fillMaxWidth(.9f).height(4.dp).clip(StarTheme.shapes.pill).background(StarTheme.colors.background)) {
                        Spacer(Modifier.fillMaxHeight().fillMaxWidth(ratio).background(
                            if (ratio >= .9f) StarTheme.colors.error else StarTheme.colors.primary))
                    }
                }
            }
            Text(row.planExpiresAt?.let(::formatMillis) ?: "-", Modifier.weight(1.1f), style = StarTheme.typography.caption)
        }
        AdminIcon(Res.drawable.ic_material_keyboard_arrow_right, tint = secondaryText, size = 18.dp)
    }
}

@Composable
private fun UserDetailPane(
    api: AdminApi,
    user: AdminUserDto,
    catalog: AdminPlanListResponse?,
    onUpdated: (AdminUserDto) -> Unit,
    onClose: () -> Unit,
) {
    val strings = LocalAdminStrings.current
    val scope = rememberCoroutineScope()
    val plans = catalog?.plans.orEmpty()
    val deviceLimitEnforced = catalog?.deviceLimitEnforced == true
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

    var tab by remember { mutableStateOf(0) }
    // 详情随用户 ID 重新创建，标签切换只请求还没有读过的数据。
    LaunchedEffect(tab) {
        when (tab) {
            0 -> if (usage == null) {
                runSuspendCatching { api.usage(user.id) }.onSuccess { usage = it }.onFailure { error = it.message }
            }
            1 -> if (history == null) reloadHistory()
            2 -> {
                if (sessions == null) reloadSessions()
                if (devices == null) {
                    runSuspendCatching { api.userDevices(user.id) }.onSuccess { devices = it.devices }.onFailure { error = it.message }
                }
            }
            3 -> if (tracks == null) reloadTracks()
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = adaptiveContentHorizontalPadding).padding(bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(user.email.ifBlank { user.id }, Modifier.weight(1f), style = StarTheme.typography.emptyTitleStrong,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            IconButton(onClick = onClose) { AdminIcon(Res.drawable.ic_material_clear, strings.closeAction) }
        }
        AdminTabs(
            listOf(strings.navOverview, strings.navPlans, strings.securityLabel, strings.tracksTitle), tab,
            onSelect = { tab = it },
        )
        MessageLine(error, error = true)
        MessageLine(notice)
        key(tab) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                if (tab == 0) {
                    AdminSection(null) {
                        InfoLine(strings.fieldId, user.id)
                        InfoLine(strings.fieldEmail, user.email)
                        InfoLine(strings.fieldStatus, if (user.status == "active") strings.statusActive else strings.statusDisabled)
                        InfoLine(strings.fieldCurrentPlan, plans.firstOrNull { it.code == user.plan }?.name ?: user.plan)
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
                        ActionRow {
                            AccessAction(user.status == "active", strings.disableUserAction, strings.enableUserAction,
                                user.email.ifBlank { user.id }, !busy && api.canWrite) {
                                busy = true
                                error = null
                                notice = null
                                scope.launch {
                                    runSuspendCatching {
                                        api.setUserStatus(user.id, if (user.status == "active") "disabled" else "active")
                                    }.onSuccess(onUpdated).onFailure { error = it.message }
                                    busy = false
                                }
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
                                        Box(Modifier.weight(1f)) {
                                            Box(Modifier.fillMaxWidth((day.bytesOut.toFloat() / peak).coerceIn(0f, 1f))
                                                .height(8.dp).background(StarTheme.colors.primary, StarTheme.shapes.pill))
                                        }
                                        Spacer(Modifier.width(StarTheme.spacing.sm))
                                        Text(formatBytes(day.bytesOut), style = StarTheme.typography.micro)
                                    }
                                }
                            }
                        }
                    }
                }
                if (tab == 1) {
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
                        DestructiveAction(strings.revokeAction, user.email.ifBlank { user.id },
                            !busy && api.canWrite && user.plan != "free") {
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
                        }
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
                }
                if (tab == 2) {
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

                    Text(
                        text = strings.deviceLimit(deviceLimitEnforced),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = adaptiveContentHorizontalPadding)
                            .padding(vertical = StarTheme.spacing.md),
                        style = StarTheme.typography.micro,
                        color = StarTheme.colors.onSurfaceVariant,
                    )
                }
                if (tab == 3) {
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
                                        DestructiveAction(strings.takedownAction, track.title ?: track.id, !busy && api.canWrite) {
                                            busy = true
                                            error = null
                                            scope.launch {
                                                runSuspendCatching { api.deleteTrack(track.id) }
                                                    .onSuccess { reloadTracks() }
                                                    .onFailure { error = it.message }
                                                busy = false
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlanChooser(plans: List<AdminPlanDto>, selected: String, onSelect: (String) -> Unit) {
    if (plans.isEmpty()) Hint(selected)
    else ChoiceChips(plans.map { it.code to it.name.ifBlank { it.code } }, selected, onSelect)
}
