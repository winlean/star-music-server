package com.zxhhyj.starmusic.security

import kotlinx.serialization.Serializable

const val SECURITY_PATH = "/api/admin/security"

@Serializable
data class SecurityPolicy(
    val revision: Long = 0,
    val registration: Boolean = true,
    val mail: Boolean = true,
    val uploads: Boolean = true,
    val downloads: Boolean = true,
    val automatic: Boolean = true,
    val emergency: Boolean = false,
    val mailMinute: Int = 10,
    val mailHour: Int = 50,
    val mailDay: Int = 200,
    val warnPercent: Int = 80,
) {
    fun valid() = mailDay in 1..1_000_000 && mailHour in 1..mailDay &&
        mailMinute in 1..mailHour && warnPercent in 1..100
}

@Serializable
enum class Pressure { NORMAL, BUSY, OVERLOADED, EMERGENCY }

@Serializable
data class SecurityOverview(
    val policy: SecurityPolicy,
    val requests: Long,
    val limited: Long,
    val mailToday: Int,
    val playing: Int,
    val downloading: Int,
    val uploading: Int,
    val pressure: Pressure,
    val dataInstances: Int,
) {
    val mailWarning: Boolean get() = mailToday * 100L >= policy.mailDay.toLong() * policy.warnPercent
}
