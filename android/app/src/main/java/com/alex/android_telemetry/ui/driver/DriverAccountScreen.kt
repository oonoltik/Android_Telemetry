package com.alex.android_telemetry.ui.driver

import com.alex.android_telemetry.telemetry.analytics.UsageAnalytics
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.alex.android_telemetry.R
import android.content.Context
import com.alex.android_telemetry.telemetry.domain.model.TelemetryMode
import com.alex.android_telemetry.telemetry.domain.model.TripRuntimeState
import com.alex.android_telemetry.telemetry.driver.AccountDeleteManager
import com.alex.android_telemetry.telemetry.driver.AccountDeleteResult
import com.alex.android_telemetry.telemetry.driver.DriverLoginManager
import com.alex.android_telemetry.telemetry.driver.DriverLoginResult
import com.alex.android_telemetry.telemetry.driver.DriverPrepareManager
import com.alex.android_telemetry.telemetry.driver.DriverPrepareResult
import com.alex.android_telemetry.telemetry.driver.DriverRegisterManager
import com.alex.android_telemetry.telemetry.driver.DriverRegisterResult
import com.alex.android_telemetry.telemetry.driver.DriverRepository
import com.alex.android_telemetry.telemetry.runtime.TelemetryFacade
import com.alex.android_telemetry.ui.design.TelemetrySpacing
import com.alex.android_telemetry.ui.design.TelemetrySwiftColors
import com.alex.android_telemetry.ui.design.TelemetryTypography
import kotlinx.coroutines.launch

private sealed class DriverSetupStage {
    data object EnterId : DriverSetupStage()
    data class NeedPassword(val isNew: Boolean) : DriverSetupStage()
    data object Working : DriverSetupStage()
}

@Composable
fun DriverAccountScreen(
    state: TripRuntimeState,
    deviceId: String,
    driverRepository: DriverRepository,
    driverPrepareManager: DriverPrepareManager,
    driverRegisterManager: DriverRegisterManager,
    driverLoginManager: DriverLoginManager,
    accountDeleteManager: AccountDeleteManager,
    telemetryFacade: TelemetryFacade,
    videoAttemptId: String? = null,
    videoCamera: String? = null,
    onSuccess: () -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var stage by remember { mutableStateOf<DriverSetupStage>(DriverSetupStage.EnterId) }
    var driverId by remember { mutableStateOf(driverRepository.getCurrentDriverId().orEmpty()) }
    var password by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf<String?>(null) }
    var deleteStatus by remember { mutableStateOf<String?>(null) }
    var openedLogged by rememberSaveable { mutableStateOf(false) }
    var terminal by rememberSaveable { mutableStateOf(false) }
    val setupKind = if (videoAttemptId != null) "video_setup" else "setup"

    fun setupResult(result: String, kind: String = setupKind) {
        UsageAnalytics.record("account_auth_result", video = videoAttemptId,
            camera = videoCamera, kind = kind, result = result)
    }
    fun cancelSetup() {
        if (terminal) return
        terminal = true
        setupResult("cancelled")
        onBack()
    }
    LaunchedEffect(Unit) {
        if (!openedLogged) {
            UsageAnalytics.record("account_opened", video = videoAttemptId,
                camera = videoCamera, kind = setupKind)
            openedLogged = true
        }
    }
    BackHandler { cancelSetup() }

    val currentDriverId = driverRepository.getCurrentDriverId().orEmpty()
    val isTripActive = state.telemetryMode != TelemetryMode.IDLE

    fun trimmedDriverId(): String = driverId.trim()
    fun trimmedPassword(): String = password.trim()

    fun resetToDriverId() {
        errorText = null
        password = ""
        stage = DriverSetupStage.EnterId
    }

    fun handleKnownDevice(knownDriverId: String) {
        if (terminal) return
        driverRepository.setCurrentDriverId(knownDriverId)
        terminal = true
        setupResult("ok")
        onSuccess()
    }

    fun prepareDriver() {
        val id = trimmedDriverId()
        if (id.isEmpty()) return

        errorText = null
        deleteStatus = null
        stage = DriverSetupStage.Working

        scope.launch {
            val result = driverPrepareManager.prepare(deviceId = deviceId, driverId = id)
            if (terminal) return@launch
            when (result) {
                is DriverPrepareResult.Success -> {
                    when (normalizeDriverStatus(result.status)) {
                        "known_device" -> handleKnownDevice(id)
                        "need_password" -> {
                            password = ""
                            stage = DriverSetupStage.NeedPassword(isNew = false)
                        }
                        "new_driver" -> {
                            password = ""
                            stage = DriverSetupStage.NeedPassword(isNew = true)
                        }
                        else -> {
                            stage = DriverSetupStage.EnterId
                            errorText = context.getString(R.string.driver_error_unknown_server_response, result.status)
                            setupResult("error", "prepare")
                        }
                    }
                }

                is DriverPrepareResult.Failed -> {
                    stage = DriverSetupStage.EnterId
                    errorText = localizedDriverAuthError(context, result.message)
                    setupResult("error", "prepare")
                }
            }
        }
    }

    fun submitPassword(isNew: Boolean) {
        val id = trimmedDriverId()
        val pw = trimmedPassword()
        if (id.isEmpty() || pw.isEmpty()) return

        errorText = null
        deleteStatus = null
        stage = DriverSetupStage.Working

        scope.launch {
            val authSuccess = if (isNew) {
                when (val result = driverRegisterManager.register(deviceId = deviceId, driverId = id, password = pw)) {
                    is DriverRegisterResult.Success -> true
                    is DriverRegisterResult.Failed -> {
                        errorText = localizedDriverAuthError(context, result.message)
                        false
                    }
                }
            } else {
                when (val result = driverLoginManager.login(deviceId = deviceId, driverId = id, password = pw)) {
                    is DriverLoginResult.Success -> true
                    is DriverLoginResult.Failed -> {
                        errorText = localizedDriverAuthError(context, result.message)
                        false
                    }
                }
            }

            if (terminal) return@launch
            setupResult(if (authSuccess) "ok" else "error", if (isNew) "register" else "login")
            if (!authSuccess) {
                stage = DriverSetupStage.EnterId
                return@launch
            }

            val check = driverPrepareManager.prepare(deviceId = deviceId, driverId = id)
            if (terminal) return@launch
            when (check) {
                is DriverPrepareResult.Success -> {
                    when (normalizeDriverStatus(check.status)) {
                        "known_device" -> handleKnownDevice(id)
                        "need_password" -> {
                            stage = DriverSetupStage.NeedPassword(isNew = false)
                            errorText = context.getString(R.string.driver_error_server_still_requires_password)
                            setupResult("error", "confirmation")
                        }
                        "new_driver" -> {
                            stage = DriverSetupStage.NeedPassword(isNew = true)
                            errorText = context.getString(R.string.driver_error_driver_not_created)
                            setupResult("error", "confirmation")
                        }
                        else -> {
                            stage = DriverSetupStage.EnterId
                            errorText = context.getString(R.string.driver_error_unknown_server_response, check.status)
                            setupResult("error", "confirmation")
                        }
                    }
                }

                is DriverPrepareResult.Failed -> {
                    stage = DriverSetupStage.EnterId
                    errorText = localizedDriverAuthError(context, check.message)
                    setupResult("error", "confirmation")
                }
            }
        }
    }

    fun deleteAccount() {
        val id = currentDriverId.ifBlank { trimmedDriverId() }
        if (id.isBlank()) return

        errorText = null
        deleteStatus = null
        stage = DriverSetupStage.Working

        scope.launch {
            when (val result = accountDeleteManager.delete(deviceId = deviceId, driverId = id)) {
                is AccountDeleteResult.Success -> {
                    driverId = ""
                    password = ""
                    deleteStatus = context.getString(R.string.driver_account_deleted)
                    stage = DriverSetupStage.EnterId
                }

                is AccountDeleteResult.Failed -> {
                    UsageAnalytics.record("account_delete_result", result = "error")
                    errorText = localizedDriverAuthError(context, result.message)
                    stage = DriverSetupStage.EnterId
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TelemetrySwiftColors.ScreenBackground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = TelemetrySpacing.ScreenHorizontal)
            .padding(top = 10.dp, bottom = 28.dp),
    ) {
        DriverNavigationBar(
            onBack = { cancelSetup() },
        )

        Spacer(Modifier.height(12.dp))

        Text(
            text = stringResource(R.string.driver_title),
            color = TelemetrySwiftColors.TextPrimary,
            style = TelemetryTypography.LargeTitle,
        )

        if (videoAttemptId != null) {
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.driver_video_registration_reason),
                color = TelemetrySwiftColors.TextPrimary,
                style = TelemetryTypography.Body,
            )
        }

        Spacer(Modifier.height(24.dp))

        DriverHeroCard(
            driverName = currentDriverId.ifBlank { stringResource(R.string.driver_not_selected) },
            subtitle = when {
                isTripActive -> stringResource(R.string.driver_hero_trip_active)
                currentDriverId.isNotBlank() -> stringResource(R.string.driver_hero_existing_profile)
                else -> stringResource(R.string.driver_hero_enter_id)
            },
        )

        Spacer(Modifier.height(24.dp))

        DriverSectionTitle(stringResource(R.string.driver_id_section))

        DriverGroup {
            DriverIdInputRow(
                value = driverId,
                enabled = stage !is DriverSetupStage.Working,
                onValueChange = {
                    driverId = it
                    errorText = null
                    if (stage is DriverSetupStage.NeedPassword) {
                        password = ""
                        stage = DriverSetupStage.EnterId
                    }
                },
            )

            if (stage is DriverSetupStage.NeedPassword) {
                DriverDivider()

                PasswordInputRow(
                    value = password,
                    enabled = true,
                    onValueChange = {
                        password = it
                        errorText = null
                    },
                )
            }
        }

        DriverFootnote(
            text = when (val currentStage = stage) {
                DriverSetupStage.EnterId -> stringResource(R.string.driver_footnote_enter_id)
                is DriverSetupStage.NeedPassword -> {
                    if (currentStage.isNew) {
                        stringResource(R.string.driver_footnote_new_driver)
                    } else {
                        stringResource(R.string.driver_footnote_existing_driver)
                    }
                }
                DriverSetupStage.Working -> stringResource(R.string.driver_checking_data)
            },
        )

        if (errorText != null) {
            Spacer(Modifier.height(12.dp))
            DriverErrorText(errorText.orEmpty())
        }

        if (deleteStatus != null) {
            Spacer(Modifier.height(12.dp))
            DriverSuccessText(deleteStatus.orEmpty())
        }

        Spacer(Modifier.height(24.dp))

        DriverPrimaryAction(
            stage = stage,
            driverId = trimmedDriverId(),
            password = trimmedPassword(),
            onContinue = { prepareDriver() },
            onSubmitPassword = { isNew -> submitPassword(isNew) },
            onBackToDriverId = { resetToDriverId() },
        )

        Spacer(Modifier.height(24.dp))

        DriverSectionTitle(stringResource(R.string.driver_section_status))

        DriverGroup {
            DriverInfoRow(
                title = stringResource(R.string.driver_active_driver),
                value = currentDriverId.ifBlank { stringResource(R.string.driver_not_selected_short) },
            )

            DriverDivider()

            DriverInfoRow(
                title = stringResource(R.string.driver_device),
                value = deviceId,
            )

            DriverDivider()

            DriverInfoRow(
                title = stringResource(R.string.driver_trip_recording),
                value = if (currentDriverId.isNotBlank()) stringResource(R.string.driver_recording_ready) else stringResource(R.string.driver_recording_needs_driver),
            )
        }

        Spacer(Modifier.height(24.dp))

        DriverSectionTitle(stringResource(R.string.driver_section_account))

        DriverGroup {
            DriverDestructiveRow(
                title = stringResource(R.string.driver_delete_account),
                enabled = currentDriverId.isNotBlank() && stage !is DriverSetupStage.Working,
                onClick = { deleteAccount() },
            )
        }

        Spacer(Modifier.height(18.dp))

        Text(
            text = stringResource(R.string.driver_setup_footer),
            modifier = Modifier.fillMaxWidth(),
            color = TelemetrySwiftColors.TextSecondary,
            style = TelemetryTypography.Caption,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun DriverNavigationBar(
    onBack: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onBack) {
            Text(
                text = stringResource(R.string.common_back_chevron),
                color = Color(0xFF0A84FF),
                style = TelemetryTypography.BodyEmphasis,
            )
        }
    }
}

@Composable
private fun DriverHeroCard(
    driverName: String,
    subtitle: String,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(Color(0xFFEFEFF4))
            .padding(horizontal = 22.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "🚘",
            style = TelemetryTypography.ScoreHero,
            textAlign = TextAlign.Center,
        )

        Text(
            text = driverName,
            color = TelemetrySwiftColors.TextPrimary,
            style = TelemetryTypography.Title1,
            textAlign = TextAlign.Center,
        )

        Text(
            text = subtitle,
            color = TelemetrySwiftColors.TextSecondary,
            style = TelemetryTypography.Body,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun DriverSectionTitle(
    text: String,
) {
    Text(
        text = text.uppercase(),
        modifier = Modifier.padding(start = 16.dp, bottom = 7.dp),
        color = TelemetrySwiftColors.TextSecondary,
        style = TelemetryTypography.CaptionEmphasis,
    )
}

@Composable
private fun DriverGroup(
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(TelemetrySwiftColors.CardBackground),
        content = content,
    )
}

@Composable
private fun DriverIdInputRow(
    value: String,
    enabled: Boolean,
    onValueChange: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.driver_id_label),
            color = TelemetrySwiftColors.TextPrimary,
            style = TelemetryTypography.BodyEmphasis,
        )

        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = {
                Text(
                    text = stringResource(R.string.driver_id_placeholder),
                    color = TelemetrySwiftColors.TextSecondary,
                    style = TelemetryTypography.Body,
                )
            },
            textStyle = TelemetryTypography.Body,
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Color(0xFF0A84FF),
                unfocusedBorderColor = TelemetrySwiftColors.Divider,
                focusedContainerColor = Color.White,
                unfocusedContainerColor = Color.White,
                disabledContainerColor = Color.White,
            ),
        )
    }
}

@Composable
private fun PasswordInputRow(
    value: String,
    enabled: Boolean,
    onValueChange: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.driver_password),
            color = TelemetrySwiftColors.TextPrimary,
            style = TelemetryTypography.BodyEmphasis,
        )

        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            placeholder = {
                Text(
                    text = stringResource(R.string.driver_password_placeholder),
                    color = TelemetrySwiftColors.TextSecondary,
                    style = TelemetryTypography.Body,
                )
            },
            textStyle = TelemetryTypography.Body,
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Color(0xFF0A84FF),
                unfocusedBorderColor = TelemetrySwiftColors.Divider,
                focusedContainerColor = Color.White,
                unfocusedContainerColor = Color.White,
            ),
        )
    }
}

@Composable
private fun DriverPrimaryAction(
    stage: DriverSetupStage,
    driverId: String,
    password: String,
    onContinue: () -> Unit,
    onSubmitPassword: (Boolean) -> Unit,
    onBackToDriverId: () -> Unit,
) {
    when (stage) {
        DriverSetupStage.EnterId -> {
            DriverBlueButton(
                text = stringResource(R.string.common_continue),
                enabled = driverId.isNotBlank(),
                onClick = onContinue,
            )
        }

        is DriverSetupStage.NeedPassword -> {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DriverBlueButton(
                    text = if (stage.isNew) stringResource(R.string.driver_create) else stringResource(R.string.driver_sign_in),
                    enabled = driverId.isNotBlank() && password.isNotBlank(),
                    onClick = { onSubmitPassword(stage.isNew) },
                )

                DriverSecondaryButton(
                    text = stringResource(R.string.common_back),
                    onClick = onBackToDriverId,
                )
            }
        }

        DriverSetupStage.Working -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(58.dp)
                    .clip(RoundedCornerShape(29.dp))
                    .background(Color(0xFFE5E5EA)),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.padding(end = 12.dp),
                    color = Color(0xFF0A84FF),
                    strokeWidth = 2.dp,
                )

                Text(
                    text = stringResource(R.string.driver_checking),
                    color = TelemetrySwiftColors.TextPrimary,
                    style = TelemetryTypography.Headline,
                )
            }
        }
    }
}

@Composable
private fun DriverBlueButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .height(58.dp),
        shape = RoundedCornerShape(29.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0xFF0A84FF),
            disabledContainerColor = Color(0xFFE5E5EA),
            contentColor = Color.White,
            disabledContentColor = Color(0xFF8A8A8E),
        ),
    ) {
        Text(
            text = text,
            style = TelemetryTypography.Headline,
        )
    }
}

@Composable
private fun DriverSecondaryButton(
    text: String,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp),
        shape = RoundedCornerShape(27.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0xFFE5E5EA),
            contentColor = Color(0xFF0A84FF),
        ),
    ) {
        Text(
            text = text,
            style = TelemetryTypography.Headline,
        )
    }
}

@Composable
private fun DriverInfoRow(
    title: String,
    value: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            color = TelemetrySwiftColors.TextPrimary,
            style = TelemetryTypography.Body,
        )

        Text(
            text = value,
            color = TelemetrySwiftColors.TextSecondary,
            style = TelemetryTypography.Body,
            textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun DriverDestructiveRow(
    title: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            color = if (enabled) Color(0xFFFF3B30) else TelemetrySwiftColors.TextSecondary,
            style = TelemetryTypography.Body,
        )
    }
}

@Composable
private fun DriverDivider() {
    Spacer(
        modifier = Modifier
            .padding(start = 16.dp)
            .fillMaxWidth()
            .height(1.dp)
            .background(TelemetrySwiftColors.Divider),
    )
}

@Composable
private fun DriverFootnote(
    text: String,
) {
    Text(
        text = text,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 7.dp),
        color = TelemetrySwiftColors.TextSecondary,
        style = TelemetryTypography.Caption,
    )
}

@Composable
private fun DriverErrorText(
    text: String,
) {
    Text(
        text = text,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFFFFE5E5))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        color = Color(0xFFFF3B30),
        style = TelemetryTypography.CaptionEmphasis,
    )
}

@Composable
private fun DriverSuccessText(
    text: String,
) {
    Text(
        text = text,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFFE6F7EA))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        color = Color(0xFF248A3D),
        style = TelemetryTypography.CaptionEmphasis,
    )
}

private fun normalizeDriverStatus(status: String): String {
    return status
        .trim()
        .replace("-", "_")
        .replace(" ", "_")
        .let { raw ->
            raw.replace(Regex("([a-z])([A-Z])"), "$1_$2")
        }
        .lowercase()
}

private fun localizedDriverAuthError(
    context: Context,
    message: String?,
): String {
    val raw = message.orEmpty().lowercase()

    return when {
        raw.contains("driver_id not found") || raw.contains("not found") -> {
            context.getString(R.string.driver_auth_error_not_found)
        }

        raw.contains("invalid password") || raw.contains("wrong password") -> {
            context.getString(R.string.driver_auth_error_invalid_password)
        }

        raw.contains("device confirmation failed") -> {
            context.getString(R.string.driver_auth_error_device_confirmation_failed)
        }

        raw.contains("device is not authorized for this driver_id") -> {
            context.getString(R.string.driver_auth_error_device_not_authorized)
        }

        raw.contains("temporarily unavailable") ||
                raw.contains("unreachable") ||
                raw.contains("timed out") ||
                raw.contains("timeout") -> {
            context.getString(R.string.driver_auth_error_service_unavailable)
        }

        raw.isBlank() -> {
            context.getString(R.string.driver_auth_error_generic)
        }

        else -> {
            context.getString(R.string.driver_auth_error_generic)
        }
    }
}
