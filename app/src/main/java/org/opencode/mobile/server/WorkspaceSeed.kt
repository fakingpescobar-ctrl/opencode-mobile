package org.opencode.mobile.server

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Стартовый комплект для свежей установки.
 *
 * APK несёт код Memory Core и инструкции по работе с ним, но не operator-log
 * разработчика. Файлы ниже — минимальный каркас, который агент развивает сам.
 * Пишем только отсутствующие файлы: пользовательские правки и журнал не трогаем.
 */
object WorkspaceSeed {
    private const val TAG = "WorkspaceSeed"

    private data class Item(
        val asset: String,
        val relative: String,
    )

    /** Инструкция кладётся в cwd serve — оттуда её автоматически читает OpenCode. */
    private val AGENT_ITEM = Item("agent/AGENTS.md", "AGENTS.md")

    /**
     * Маркеры для мягкого обновления инструкции. Старый сид честно заявлял себя
     * «постоянными инструкциями» и содержал MEMORY CORE; новый — единственный
     * источник правил. Если файл не менялся пользователем, его можно заменить,
     * иначе после апдейта APK агент годами живёт по устаревшим правилам.
     */
    private const val AGENT_SEED_MARKER = "Отдельного файла правил нет"
    private const val LEGACY_AGENT_MARKER = "MEMORY CORE — ЭТО МОЙ МОЗГ"

    /** Документы индексируются ядром из MCP_DOCS_DIR (= externalRoot/MOBILE_AGENT). */
    private val MEMORY_ITEMS =
        listOf(
            Item("agent/state.md", "СОСТОЯНИЕ.md"),
            Item("agent/journal.md", "ЖУРНАЛ.md"),
            Item("agent/harness.md", "ХАРНЕС.md"),
        )

    /** [workspace] — cwd serve; документы памяти идут в MCP_DOCS_DIR, а не в чужой проект. */
    fun ensure(
        context: Context,
        workspace: File,
    ) {
        ensureAgentFile(context, workspace)
        val docsRoot = Workspace.externalRoot()?.takeIf { Workspace.usingExternal(context) } ?: return
        val dir = File(docsRoot, "MOBILE_AGENT")
        for (item in MEMORY_ITEMS) writeIfMissing(context, item, dir)
    }

    private fun ensureAgentFile(
        context: Context,
        workspace: File,
    ) {
        val dest = File(workspace, AGENT_ITEM.relative)
        if (dest.exists()) {
            val text = runCatching { dest.readText() }.getOrNull() ?: return
            val legacy = text.contains(LEGACY_AGENT_MARKER) && !text.contains(AGENT_SEED_MARKER)
            if (!legacy) return
            runCatching {
                dest.copyTo(File(workspace, AGENT_ITEM.relative + ".seed-backup"), overwrite = true)
            }.onFailure { error ->
                Log.w(TAG, "не удалось сохранить копию старого AGENTS.md: ${error.message}")
            }
        }
        writeAsset(context, AGENT_ITEM, workspace)
    }

    private fun writeIfMissing(
        context: Context,
        item: Item,
        dir: File,
    ) {
        val dest = File(dir, item.relative)
        if (dest.exists()) return
        writeAsset(context, item, dir)
    }

    private fun writeAsset(
        context: Context,
        item: Item,
        dir: File,
    ) {
        val dest = File(dir, item.relative)
        runCatching {
            dir.mkdirs()
            context.assets.open(item.asset).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
        }.onFailure { error ->
            Log.w(TAG, "не удалось записать ${item.relative}: ${error.message}")
        }
    }
}
