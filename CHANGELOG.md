# Changelog

## Niobi 2.0
- **Два канала сборок (`dev` + `latest`) и скрытый раздел «Для разработчиков» (`DevToolsActivity`, `UpdateChecker`, `EasterEggActivity`, `build.yml`):**
  - В `.github/workflows/build.yml` разделены каналы релизов: обычный пуш в `main` собирает пререлиз `dev` (`Niobi_<ver>.apk` + `Niobi_dev.apk`), не перезаписывая публичный `latest`; стабильный `latest` обновляется по `[release]` в коммите, тегу `v*` или ручному запуску workflow с галочкой `publish_stable`
  - В `EasterEggActivity` добавлена секретная комбинация (`d-l-l-d-l-d`), разблокирующая скрытый раздел «Для разработчиков» в Настройках
  - Создан экран `DevToolsActivity` (Шаг 1): переключение канала обновлений (`Стабильный latest` / `Тестовый dev`), принудительная проверка мимо ETag, копирование прямой ссылки на `Niobi_dev.apk` и команды `pm install -r` для aShell/Shizuku, паспорт сборки (версия, `versionCode`, SHA-256 подписи, ROM, службы), быстрые сбросы кэша/кулдаунов и тумблер скрытия раздела
