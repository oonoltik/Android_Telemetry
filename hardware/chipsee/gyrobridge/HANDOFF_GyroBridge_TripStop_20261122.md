# Chipsee / DriveTelemetry — GyroBridge и автоостановка ручной поездки
Дата: 22.11.2026. Фактическая проверка на WIN-8ADG2A3J9OP по ADB 192.168.1.70:5555.

## Первая тестовая поездка
- session_id: d15d767b-58c2-43a6-b7c3-5b1a319fc393
- Запуск вручную: 18:15:55 MSK; остановка: 18:18:30 MSK.
- Автоостановка доказана логом: manualAutoFinish(): nonAutomotive=150s speedKmh=0,0 -> stopTrip.
- Фактическая длительность локального клиента: 155.07 s; пользователь видел 2:20 в интерфейсе. Разница пока не объяснена.
- В TelemetryRuntime.kt имелся отдельный алгоритм для SINGLE_TRIP: 150 секунд без automotive и скорость <5 км/ч.
- Завершение подтверждено сервером; 11/11 пакетов доставлены.

## Исправление
- В TelemetryOrchestrator добавлен внедряемый флаг shouldAutoFinishManualTrip; для Chipsee в BENCH=false, в PRODUCTION=true, для GMS неизменно true.
- На Chipsee BENCH не действует автоматическая остановка SINGLE_TRIP через 150 секунд.
- Режим BENCH хранится в chipsee_operation_mode.xml; зарегистрированный driver_id сохраняется.
- 109/109 AOSP unit tests passed; :app:assembleAospDebug BUILD SUCCESSFUL.
- :app:compileGmsDebugKotlin BUILD SUCCESSFUL (только компиляция).

## Прямая подача GyroBridge в обычный GyroscopeSource
- Сохранён исходный AndroidGyroscopeSource для обычной GMS-ветки.
- Добавлен GyroBridgeGyroscopeSource: fallback OEM AOSP при отсутствии TYPE_GYROSCOPE, выдаёт стандартные ImuSample gyroX/Y/Z.
- GyroBridgeClient перенесён из aosp source set в общий; работающие бизнес-алгоритмы и формат батчей не менялись.
- Учитывается CLOCK_MONOTONIC native bridge при переводе timestamp к wall-clock.
- Стандартный пакет сохраняет поле rotation.x/y/z в rad/s.
- Нативный root GyroBridge пока лабораторный, с фиксированным токеном и ограничением до 60 секунд; не предназначен для постоянного автозапуска без доработки безопасности.

## Вторая стендовая поездка (реальные испытания)
- session_id: c5545894-b803-4778-9fc9-39e498a3b778
- Старт: 18:40:27 MSK, Стоп: 18:43:59 вручную.
- После 161 секунды без движения поездка оставалась COLLECTING — исправление 150s bench доказано.
- 18:44:00 FINISHED_WITH_REPORT; 15/15 батчей дошли до сервера, локальная pending-очередь 0, серверный расчет 100%.
- GyroBridge запущен на 20s с watchdog 30s, preflight WHOAMI 0x6A, CTRL2_G 0x00; активное значение CTRL2_G 0x4C.
- Native: FINISHED samples=2080 errors=0 dropped_socket_frames=0.
- Android adapter log: gyro samples forwarded >=2000.
- Фактический payload_json в telemetry.db содержал rotation:{x:0.024435,y:-0.051313,z:0.019548}.
- После теста CTRL2_G=0x00, RESTORE status OK, watchdog FORCE_RESTORE/END подтвердил.
- После ручной остановки telemetry_mode=IDLE.

## Различие device_id (открытый вопрос)
- adb shell settings get secure android_id: e2aa92412de9e4fa.
- В фактических пакетах Android-приложение передало device_id: 4c985a83598e4ed7.
- Не менять ID без проверки механизмов подписки/регистрации: Android ID может быть scoped по UID/сертификату. Каноническим для текущего серверного потока является передаваемый приложением ID.

## Файлы
- Исходники: C:\Users\user\AndroidStudioProjects\Android_Telemetry\android
- APK: C:\DriveTelemetry\Chipsee\Builds\Chipsee_AOSP_GyroBridge_BenchFix_20261122.apk
- Предыдущий APK: C:\DriveTelemetry\Chipsee\Backups\GYRO_INTEGRATION_20261122\before_gyro_integration_installed.apk
- Скрипт внесенных изменений: C:\DriveTelemetry\Chipsee\patch_gyrobridge_tripstop_20261122.py
- Native binary: /data/local/tmp/dt_gyrobridge

## Остается
1. Производственный защищенный сервис автозапуска/контроля GyroBridge без ADB и статического лабораторного токена.
2. Калибровка нулевого смещения гироскопа, проверка ориентации осей и одновременной работы с акселерометром и камерами.
3. Холодный boot, Android 14 ACCESS_BACKGROUND_LOCATION, автозапуск мониторинга.
4. Разобраться с различием ID (shell vs app), с метрикой 2:20 UI vs 155.07s клиент, с GNSS drift на столе.
5. Реальный автомобильный тест порогов 10/80 секунд не проведен.
