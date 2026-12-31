package dev.kviklet.kviklet.service

import dev.kviklet.kviklet.service.dto.AuthenticationDetails
import dev.kviklet.kviklet.service.dto.DatasourceConnection
import dev.kviklet.kviklet.service.dto.DatasourceType

internal fun constructSQLDumpCommand(connection: DatasourceConnection, outputFile: String? = null): List<String> {
    if (connection.auth !is AuthenticationDetails.UserPassword) {
        throw IllegalArgumentException("Only UserPassword authentication is supported for SQL dumps")
    }
    return when (connection.type) {
        DatasourceType.MYSQL, DatasourceType.MARIADB -> {
            val database = if (connection.databaseName.isNullOrBlank()) {
                listOf("--all-databases")
            } else {
                listOf("--databases", connection.databaseName)
            }
            val sqlDumpCommand = listOfNotNull(
                "mysqldump",
                "-u${connection.auth.username}",
                "-p${connection.auth.password}",
                "-h${connection.hostname}",
                "-P${connection.port}",
                if (isSslDisabled(connection.additionalOptions)) "--skip-ssl" else null,
                outputFile?.let { "--result-file=$it" },
            )
            sqlDumpCommand + database
        }

        else -> {
            throw IllegalArgumentException("Unsupported database type: ${connection.type}")
        }
    }
}

private fun isSslDisabled(additionalOptions: String): Boolean {
    val params = additionalOptions
        .trimStart('?')
        .split('&')
        .mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) {
                null
            } else {
                part.substring(0, idx).lowercase() to part.substring(idx + 1).lowercase()
            }
        }
    return params.any { (key, value) ->
        (key == "usessl" && value == "false") ||
            (key == "sslmode" && (value == "disable" || value == "disabled"))
    }
}
