package org.channeleditor

// Запуск на JVM вместе с SavedChannel.kt, без подключения к Telegram.
fun main() {
    check(resolveSavedChannel({ 42 }) { error("Лишняя загрузка") } == 42)
    val pages = mutableListOf<String>()
    val id = resolveSavedChannel({
        if (pages.size < 4) throw TelegramFailure(400, "Chat not found")
        42
    }) {
        pages.add(it)
        if (it == "chatListMain") throw TelegramFailure(404, "End")
    }
    check(id == 42 && pages == listOf("chatListMain", "chatListArchive", "chatListArchive", "chatListArchive"))
    var count = 0
    val missing = TelegramFailure(400, "Chat not found")
    check(runCatching { resolveSavedChannel<Unit>({ throw missing }) {
        count++
        throw TelegramFailure(404, "End")
    } }.exceptionOrNull() === missing && count == 2)
    for (failure in listOf(IllegalStateException("Нет прав"), TelegramFailure(429, "Wait"))) {
        check(runCatching { resolveSavedChannel<Unit>({ throw failure }) {
            error("Повтор запрещён")
        } }.exceptionOrNull() === failure)
    }
}
