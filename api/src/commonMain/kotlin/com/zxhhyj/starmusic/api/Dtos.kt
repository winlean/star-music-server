package com.zxhhyj.starmusic.api

import kotlinx.serialization.Serializable

@Serializable
data class CodeRequest(
    val email: String,
    val purpose: String = "register",
)

@Serializable
data class RegisterRequest(
    val email: String,
    val code: String,
    val password: String,
    val deviceId: String,
)

@Serializable
data class LoginRequest(
    val email: String,
    val password: String,
    val deviceId: String,
)

@Serializable
data class RefreshRequest(
    val refreshToken: String,
)

@Serializable
data class LogoutRequest(
    val refreshToken: String,
)

@Serializable
data class AuthResponse(
    val userId: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,
)

@Serializable
data class HealthResponse(
    val status: String,
    val runtime: String,
)

@Serializable
data class ErrorResponse(
    val error: String,
)
