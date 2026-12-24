# Changelog

## Niobi 2.0
- **Исправление обновлений (HTTP 403 на VPN / общих IP):**
  - В `UpdateChecker` добавлено ETag-кэширование (`If-None-Match` / HTTP `304`, не расходует лимит GitHub API) и прозрачный фоллбэк на обычный веб-релиз `github.com/.../releases/latest` + `expanded_assets`, который не упирается в API-лимит 60 запросов/час
- **Material Design 3 Expressive (Canvas + VSync-физика 60/120 Гц):**
  - Нативные компоненты без рывков и `requestLayout()` во время анимации: пружинистые `Md3eConnectedGroup`, плоские `Md3eToggleView`, волнистый `Md3eWavyProgressView` и сегментированные списки-карточки по всему приложению
- **Движок тем и AMOLED:**
  - 5 цветовых схем в Настройках + отдельный тумблер чистого чёрного фона `#000000` (AMOLED)
- **Фоновый стриминг, умный роутинг и статистика провайдеров:**
  - `ChatStreamHub`, связка `ModelAvailabilityTester` с роутером, закрепление моделей (`★`) и карточка `ProviderStatsStore` на экране API-ключей
- **Шторка чатов, быстрые сценарии и модульный UI-агент:**
  - Живой поиск, закрепление и переименование чатов, редактор/скрытие быстрых сценариев, декомпозиция `AgentAccessibilityService` (`AgentSession`, `UiTreeDumper`, `ScreenVisionHelper`, `UiDiffWatcher`) и ZIP-бэкап v5
