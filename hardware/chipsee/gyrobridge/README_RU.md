# DriveTelemetry — самостоятельный GyroBridge для Chipsee
Дата: 2026-11-12
Платформа: Chipsee CS-RK3576-BOX / Android 14 / RK3576
Статус: лабораторный прототип работающего канала I²C -> native root service -> Android app.

## Подтверждено экспериментально
1. Нативная программа "gyroprobe" собрана Android NDK 27.2.12479018 для Android arm64-v8a.
2. Измерения 12 секунд: 1248 отсчётов, частота 104.001 Гц (по timestamp), 0 ошибок I²C, 0 срывов расписания; p95 интервала 9.9385 мс, максимальный 34.0124 мс (2 интервала >20 мс).
3. Нативная служба "gyrobridge" работает с I²C 2, 0x6A, передаёт X/Y/Z в rad/s через loopback 127.0.0.1:17776. При испытании через host/ADB клиент получил 929 последовательных отсчётов, 103.96 Гц, 0 пропусков номеров.
4. Android-тестовое приложение без root (com.drivetelemetry.cameraprobe.GyroClientProbeActivity) само подключилось к 127.0.0.1:17776: получено 781 отсчёт, 104.01 Гц, seqGaps=0, errors=0.
5. На Chipsee в /data/local/tmp/dt_gyrobridge находится ARM64 исполняемый файл (~15 КБ); в /data/local/tmp/dt_gyroprobe диагностический бинарник (~11 КБ).
6. Регистры после испытаний: CTRL2_G(0x11)=0x00; штатный акселерометр CTRL1_XL(0x10)=0x40, CTRL5_C(0x14)=0x00; сторож подтвердил восстановление. Ранее диагностированы WHO_AM_I=0x6A, рабочая самопроверка всех трёх осей.
7. AOSP-only клиент `app/src/aosp/java/com/alex/android_telemetry/sensors/platform/GyroBridgeClient.kt` добавлен в текущий исходный проект, собран `:app:assembleAospDebug` BUILD SUCCESSFUL in 1m 1s. Установлена новая AOSP-debug сборка на Chipsee, MainActivity запущена PID 6093. Google Play/GMS flavor не менялся.

## Исходники и инструменты
C:\DriveTelemetry\Chipsee\GyroBridge\src\gyroprobe.c — безопасный однократный сборщик CSV 104 Гц, без постоянной установки
C:\DriveTelemetry\Chipsee\GyroBridge\src\gyrobridge.c — короткоживущая нативная служба локального потока
C:\DriveTelemetry\Chipsee\GyroBridge\bin\gyroprobe
C:\DriveTelemetry\Chipsee\GyroBridge\bin\gyrobridge
C:\DriveTelemetry\Chipsee\GyroBridge\build_and_stage.ps1
C:\DriveTelemetry\Chipsee\GyroBridge\build_bridge.ps1
C:\DriveTelemetry\Chipsee\GyroBridge\run_guarded_probe.ps1
C:\DriveTelemetry\Chipsee\GyroBridge\run_bridge_guarded.ps1
C:\DriveTelemetry\Chipsee\GyroBridge\Logs\gyroprobe_104hz.csv
C:\DriveTelemetry\Chipsee\GyroBridge\Logs\gyroprobe_104hz_stats.json
C:\DriveTelemetry\Chipsee\GyroBridge\Logs\combined_bridge_test_output2.txt
C:\DriveTelemetry\Chipsee\GyroBridge\Logs\android_client_end_to_end.txt
C:\DriveTelemetry\Chipsee\GyroBridge\Logs\install_safe_adapter.txt

## Защита устройства
- Нет изменений boot/vendor/system, ядра, device tree и HAL, нет перепрошивки и автозагрузки.
- Предусловие WHO_AM_I=0x6A, CTRL1_XL=0x40, CTRL2_G=0x00, CTRL3_C bit2=1, CTRL5_C=0x00. При несовпадении программа прекращает работу.
- В ходе испытания меняется только CTRL2_G(0x11), на 0x4C (104 Гц, ±2000 dps). По завершении программа возвращает 0x00; независимый shell-сторож через 30 секунд принудительно устанавливает 0x00.
- При отказе питания регистр волатильный, прошивка сохранена.
- Локальный сокет открыт только на 127.0.0.1, а не на публичном интерфейсе Wi-Fi/LTE.
- ВАЖНО: временный тестовый токен в исходниках НЕ обеспечивает полноценной защиты для коммерческого устройства. В серийной реализации требуются защищённая идентификация клиента, SELinux-политики, безопасный запуск и управляемое состояние root-сервиса.
- Служба запускается вручную по ADB и самозавершается через 20 секунд; экспериментальный протокол не предназначен для постоянной работы.

## Существенные ограничения
- Точная модель микросхемы по одному WHO_AM_I=0x6A не доказана (возможны LSM6DSL/LSM6DSM).
- Данные получены в покое; надо подтвердить ориентацию осей, знак, масштаб, температурную зависимость и калибровку нуля на реальном вращении.
- По данным неподвижного теста есть bias примерно (0.0257,-0.05232,0.02002) rad/s — использовать без коррекции нельзя.
- Установленный в AOSP GyroBridgeClient пока изолирован: он не включён в основной конвейер подсчёта вождения и не запускает privileged service.
- Не проверены длительная работа, обновление, reboot/auto-start, suspend/resume, поведение при высокой нагрузке, влияние на штатный акселерометр в движении.

## Следующий этап
1. Физически повернуть Chipsee по трём осям во время запуска измерений, проверить корреляцию с эталонным вращением.
2. Реализовать временную калибровку bias и автоматическое повторное подключение клиента; проверить разделение IMU-модулей для AOSP.
3. Выбрать решение для штатного запуска без ADB (подписанный OEM сервис, HAL-драйвер или иной контролируемый root-процесс); не оставлять незащищённый TCP и доступ root в серийной прошивке.
4. Только после стабилизации подключать GyroBridgeClient в расчёт DriveTelemetry; продолжить переписку с Chipsee о штатном BSP.

## Итог
Прототип собственного доступа к физическому гироскопу успешно работает. Данные доступны обычному Android-приложению через локальный интерфейс. Для постоянного рабочего устройства пока не готово управление жизненным циклом и защищённый автозапуск, а алгоритмы ещё не получают эти данные автоматически.
