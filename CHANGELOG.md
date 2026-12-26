# Changelog

## Niobi 2.0
- **Инструменты разработчика — Шаг 3 + полировка `dev settings` (`DevToolsActivity`, `AgentDebugSnapshotHolder`, `GeminiChatClient`, `MultiProviderAdapter`, `GeminiApiClient`, `AgentAccessibilityService`, `AssistBackgroundManager`, `NiobiAssistServices`):**
  - **API и роутинг:** тумблер **Verbose HTTP/SSE логи** (полные JSON-ошибки, `promptFeedback`, `finishReason` в `NiobiEventBus`), режим **Strict Model** (жёсткая фиксация активного провайдера и модели без фолбэков), ползунок **множителя таймаутов OkHttp** (`0.50x–3.00x`) и **менеджер банов/кулдаунов** с точечным снятием отдельных записей
  - **UI-агент и оверлеи:** **отложенный снимок экрана агента (таймер 3 сек)** с сохранением UI-дампа JSON и кадра зрения с координатной сеткой + просмотрщик и копирование JSON, инспектор последнего `AssistContextHolder` (текст экрана + скриншот) и тест-триггеры фоновой кометы (`ответ` / `ошибка`)
  - **UI-правки `dev settings`:** выровнена тройка кнопок «Сводного Debug-отчёта» (`Экспорт | Поделиться | Копия`) с контрастным фоном, строка паспорта «ИИ и ключи» заменена на лаконичную «API-ключи (N шт.)»
