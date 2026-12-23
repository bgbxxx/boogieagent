# Changelog

## Последнее обновление
- Новый движок тем (DynamicTheme + SettingsActivity): выбор цветовой схемы («Система / Material You», «Niobi Pink», «Лаванда», «Мята», «Небо») через Md3eConnectedGroup и отдельный тумблер «Чистый чёрный фон (AMOLED)» с сохранением черновиков и автоподхватом в MainActivity
- ModelPickerDialog переведён на полный MD3E: Md3eConnectedGroup для вкладок провайдеров и слотов «Свой API», волнистый индикатор Md3eWavyProgressView на время проверки моделей, сегментированные списки внутри групп доступности и стилизованный диалог подтверждения для Gemini
- OnboardingActivity и AssistOverlayActivity дотянуты до MD3E: убран LayoutTransition.CHANGING (заменён на VSync-индикатор точек на Canvas), карточки обучения собраны в сегментированные стопки, а переключатель «Чат | Агент» в оверлее переведён на Md3eConnectedGroup
