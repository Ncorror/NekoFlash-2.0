package ru.forum.adbfastboottool

import android.content.Context
import android.os.Build
import android.text.format.DateFormat
import java.util.Date

/** The transcript starts with one selectable entry. The full reference is always in terminal settings. */
internal object TerminalWelcomeMessage {
    const val HELP_COMMAND = "local help"
    private fun host(context: Context) = context.getString(
        R.string.terminal_welcome_host_value, Build.VERSION.RELEASE, Build.VERSION.SDK_INT,
    )
    private val abi get() = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"

    fun cleared(context: Context): String = context.withAppLanguage().getString(R.string.log_cleared)
    fun truncated(context: Context): String = context.withAppLanguage().getString(R.string.terminal_truncated)

    fun build(context: Context): List<String> = with(context.withAppLanguage()) {
        if (!getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean(TerminalSettings.WELCOME, true)) {
            return@with emptyList()
        }
        listOf(summary("NekoFlash ${BuildConfig.VERSION_NAME} · ${host(this)}", abi, getString(R.string.terminal_welcome_transport),
            getString(R.string.terminal_welcome_help_hint)))
    }

    internal fun summary(host: String, abi: String, routes: String, hint: String): String =
        "$host · $abi\n$routes\n$HELP_COMMAND  $hint"

    fun showReference(context: Context, now: Date = Date()) {
        fun label(id: Int) = context.getString(id)
        fun field(id: Int, value: String) = label(id) + " · " + value
        AppPanel(context, R.string.terminal_welcome_title, R.drawable.ic_panel_terminal).apply {
            info(label(R.string.terminal_welcome_subtitle), label(R.string.terminal_welcome_transport))
            section(R.string.terminal_welcome_command_source)
            text(listOf(
                R.string.terminal_welcome_host_route, R.string.terminal_welcome_local_alias,
                R.string.terminal_welcome_adb_route, R.string.terminal_welcome_fastboot_route,
                R.string.terminal_welcome_mixed_fastboot,
            ).joinToString("\n") { label(it) })
            info(label(R.string.terminal_welcome_help), "$HELP_COMMAND  " + label(R.string.terminal_welcome_help_hint))
            section(R.string.terminal_session_title)
            text(label(R.string.terminal_pty_guide))
            text(label(R.string.terminal_su_guide))
            text(label(R.string.terminal_tools_guide))
            section(R.string.terminal_welcome_environment)
            text(listOf(
                field(R.string.terminal_welcome_host_label, host(context)),
                field(R.string.terminal_welcome_abi_label, abi),
                field(R.string.terminal_welcome_workspace_label, label(R.string.terminal_welcome_workspace_value)),
                field(R.string.terminal_welcome_binary_label, label(R.string.terminal_welcome_binary_enabled)),
                field(R.string.terminal_welcome_access_label, label(R.string.terminal_welcome_access_value)),
                label(R.string.terminal_welcome_system_shell),
                label(R.string.terminal_welcome_shell_executable),
                label(R.string.terminal_welcome_shell_path),
                field(R.string.terminal_welcome_time_label, DateFormat.getTimeFormat(context).format(now)),
                field(R.string.terminal_welcome_date_label, DateFormat.getDateFormat(context).format(now)),
            ).joinToString("\n"))
            text(label(R.string.terminal_copy_description))
        }.show()
    }
}
