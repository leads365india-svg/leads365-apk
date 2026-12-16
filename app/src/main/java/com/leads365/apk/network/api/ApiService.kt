package com.leads365.apk.network.api

import com.leads365.apk.network.models.AppVersionResponse
import com.leads365.apk.network.models.HealthResponse
import com.leads365.apk.network.models.TokenRefreshRequest
import com.leads365.apk.network.models.TokenResponse
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.POST

interface ApiService {

    @Deprecated("Version gating is delivered via /mobile/v1/auth/login response; retained for test compatibility.")
    @GET("version/check")
    @Headers("No-Authentication: true")
    suspend fun checkAppVersion(): AppVersionResponse

    @POST("mobile/v1/auth/refresh")
    @Headers("No-Authentication: true")
    suspend fun refreshToken(@Body request: TokenRefreshRequest): TokenResponse

    @GET("health")
    @Headers("No-Authentication: true")
    suspend fun checkHealth(): HealthResponse
}
