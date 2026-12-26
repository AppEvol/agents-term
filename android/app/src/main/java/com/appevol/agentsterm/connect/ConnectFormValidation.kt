package com.appevol.agentsterm.connect

/** Validation failures for individual fields on [ConnectScreen]. */
enum class ConnectFieldError(val isMissingValue: Boolean) {
    HOST_REQUIRED(isMissingValue = true),
    HOST_INVALID(isMissingValue = false),
    USERNAME_REQUIRED(isMissingValue = true),
    USERNAME_INVALID(isMissingValue = false),
    SSH_PORT_INVALID(isMissingValue = false),
    DAEMON_PORT_INVALID(isMissingValue = false),
    PORT_INVALID(isMissingValue = false),
    PASSWORD_REQUIRED(isMissingValue = true),
    PRIVATE_KEY_REQUIRED(isMissingValue = true),
    TOKEN_REQUIRED(isMissingValue = true),
}

/** Parses a port string, returning [defaultPort] when blank or `null` when out of `1..65535`. */
internal fun parsePortOrDefault(raw: String, defaultPort: Int): Int? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return defaultPort
    return trimmed.toIntOrNull()?.takeIf { it in 1..65535 }
}

/** Validation state for the SSH Auto-Setup form. */
internal data class SshFormValidation(
    val hostError: ConnectFieldError?,
    val usernameError: ConnectFieldError?,
    val sshPortError: ConnectFieldError?,
    val daemonPortError: ConnectFieldError?,
    val passwordError: ConnectFieldError?,
    val privateKeyError: ConnectFieldError?,
    val parsedSshPort: Int?,
    val parsedDaemonPort: Int?,
) {
    val blockingIssues: List<ConnectFieldError> =
        listOfNotNull(
            hostError,
            usernameError,
            sshPortError,
            daemonPortError,
            passwordError,
            privateKeyError,
        )

    val isValid: Boolean
        get() = blockingIssues.isEmpty()

    val hasInvalidValue: Boolean
        get() = blockingIssues.any { !it.isMissingValue }

    fun visibleError(error: ConnectFieldError?, showMissing: Boolean): ConnectFieldError? =
        when {
            error == null -> null
            !error.isMissingValue -> error
            showMissing -> error
            else -> null
        }
}

/** Validation state for the Direct / Pairing URI form. */
internal data class DirectFormValidation(
    val hostError: ConnectFieldError?,
    val portError: ConnectFieldError?,
    val tokenError: ConnectFieldError?,
    val parsedPort: Int?,
) {
    val blockingIssues: List<ConnectFieldError> = listOfNotNull(hostError, portError, tokenError)

    val isValid: Boolean
        get() = blockingIssues.isEmpty()

    val hasInvalidValue: Boolean
        get() = blockingIssues.any { !it.isMissingValue }

    fun visibleError(error: ConnectFieldError?, showMissing: Boolean): ConnectFieldError? =
        when {
            error == null -> null
            !error.isMissingValue -> error
            showMissing -> error
            else -> null
        }
}

internal fun validateSshForm(
    host: String,
    username: String,
    sshPortText: String,
    daemonPortText: String,
    authMethod: SshAuthMethod,
    password: String,
    privateKey: String,
): SshFormValidation {
    val hostError =
        when {
            host.isBlank() -> ConnectFieldError.HOST_REQUIRED
            !isValidHost(host) -> ConnectFieldError.HOST_INVALID
            else -> null
        }
    val usernameError =
        when {
            username.isBlank() -> ConnectFieldError.USERNAME_REQUIRED
            !isValidUsername(username) -> ConnectFieldError.USERNAME_INVALID
            else -> null
        }
    val parsedSshPort = parsePortOrDefault(sshPortText, defaultPort = 22)
    val sshPortError = if (parsedSshPort == null) ConnectFieldError.SSH_PORT_INVALID else null
    val parsedDaemonPort = parsePortOrDefault(daemonPortText, defaultPort = 7501)
    val daemonPortError =
        if (parsedDaemonPort == null) ConnectFieldError.DAEMON_PORT_INVALID else null
    val passwordError =
        if (authMethod == SshAuthMethod.PASSWORD && password.isEmpty()) {
            ConnectFieldError.PASSWORD_REQUIRED
        } else {
            null
        }
    val privateKeyError =
        if (authMethod == SshAuthMethod.PRIVATE_KEY && privateKey.isBlank()) {
            ConnectFieldError.PRIVATE_KEY_REQUIRED
        } else {
            null
        }
    return SshFormValidation(
        hostError = hostError,
        usernameError = usernameError,
        sshPortError = sshPortError,
        daemonPortError = daemonPortError,
        passwordError = passwordError,
        privateKeyError = privateKeyError,
        parsedSshPort = parsedSshPort,
        parsedDaemonPort = parsedDaemonPort,
    )
}

internal fun validateDirectForm(
    host: String,
    portText: String,
    token: String,
): DirectFormValidation {
    val hostError =
        when {
            host.isBlank() -> ConnectFieldError.HOST_REQUIRED
            !isValidHost(host) -> ConnectFieldError.HOST_INVALID
            else -> null
        }
    val parsedPort = parseDirectConnectPort(portText)
    val portError = if (parsedPort == null) ConnectFieldError.PORT_INVALID else null
    val tokenError = if (token.isBlank()) ConnectFieldError.TOKEN_REQUIRED else null
    return DirectFormValidation(
        hostError = hostError,
        portError = portError,
        tokenError = tokenError,
        parsedPort = parsedPort,
    )
}
