# Changelog

## Niobi 2.1
- **Защита `dev`-сборок шифрованием AES-256-GCM (`DevApkCrypto`, `UpdateChecker`, `DevToolsActivity`, `build.yml`):**
  - Workflow `build.yml` при наличии GitHub Secret `NIOBI_DEV_APK_KEY` шифрует `dev`-APK потоковым AES-256-GCM (блоки по 64 КБ + проверка целостности) и публикует `Niobi_<ver>.apk.enc` / `Niobi_dev.apk.enc`, удаляя старые незашифрованные `.apk` и отключая загрузку артефакта `Niobi-release` на `dev`-сборках
  - В `dev settings` добавлен раздел «Ключ доступа к Dev APK» с генерацией стойкого ключа в один тап (ключ скрыт в просмотрщике SharedPreferences и Debug-отчётах)
  - `UpdateChecker` автоматически распознаёт `.apk.enc`, запрашивает ключ при необходимости, расшифровывает APK локально перед установкой и проверяет целостность архива
