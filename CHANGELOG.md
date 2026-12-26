# Changelog

## Niobi 2.1
- **Ускорение и защита роутера Gemini от TLS/HTTP2-зависаний и холостых 429 (`GeminiChatClient`, `GeminiApiClient`, `DevToolsActivity`):**
  - При `SSLProtocolException` (`BAD_DECRYPT` / `BAD_RECORD_MAC`), `SSLHandshakeException` и HTTP/2 `stream was reset` клиент больше не гоняет все 8 ключей по кругу: сразу сбрасывается пул соединений, включается запасной транспорт `HTTP/1.1` на 10 мин (в том числе для дописывания оборванных SSE-ответов), а после 2 обрывов модель сразу уступает место следующей
  - После двух `HTTP 429` с `google_search` встроенный поиск Google отключается глобально на 30 мин с мгновенным повтором без поиска на том же ключе (оставляя быстрый веб-поиск Tavily/Exa)
  - Устаревшие модели AI Studio (`gemini-2.5-pro`, `gemini-2.5-flash`, `gemini-4-argon`, `gemini-2.0*`) автоматически исключены из очереди фолбэков; добавлена `gemini-3-flash-preview` в резервный список
