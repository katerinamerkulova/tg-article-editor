package org.channeleditor

internal class TelegramFailure(val code: Int, message: String) : IllegalStateException(message)

// После перезапуска TDLib может ещё не знать сохранённый чат.
// Повторяем только чтение того же ID. Запись черновика остаётся за пределами повтора.
internal fun <T> resolveSavedChannel(read: () -> T, load: (String) -> Unit): T {
    var failure = try { return read() } catch (e: TelegramFailure) {
        if (e.code != 400) throw e
        e
    }
    val lists = mutableListOf("chatListMain", "chatListArchive")
    while (lists.isNotEmpty()) {
        for (list in lists.toList()) {
            try {
                load(list)
            } catch (e: TelegramFailure) {
                if (e.code != 404) throw e
                lists.remove(list)
            }
            try { return read() } catch (e: TelegramFailure) {
                if (e.code != 400) throw e
                failure = e
            }
        }
    }
    throw failure
}
