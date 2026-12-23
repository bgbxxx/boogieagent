# Changelog

## Последнее обновление
- Устранены рывки в MD3E-анимациях (Md3eComponents.kt): Md3eConnectedGroup переписан на прямой Canvas-рендер с субпиксельной геометрией и 0 вызовами requestLayout() во время анимации
- Md3eConnectedGroup и Md3eToggleView переведены на настоящую VSync-физику пружин (4 мс substepping — идентичная плавность на 60/90/120 Гц и непрерывность скорости при быстрых нажатиях)
- В SettingsActivity убран двойной пересчёт ProgressiveBlurView на каждом кадре анимации тумблеров/кнопок (переведено на invalidateThrottled) и отключён конфликтный LayoutTransition.CHANGING
