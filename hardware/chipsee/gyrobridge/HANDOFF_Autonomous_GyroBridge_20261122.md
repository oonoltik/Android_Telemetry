# DriveTelemetry / Chipsee — автономный GyroBridge, калибровка, стендовые испытания
Дата: 22.11.2026. Данные подтверждены на Chipsee CS-RK3576-BOX, Android 14 (userdebug), EC25-EUX.
Итог: автономный автозапуск GyroBridge после cold boot доказан на живом устройстве; стендовая калибровка и контроль аварий завершены. Полноценные реальные автомобильные поездки НЕ испытаны. LTE после второй тестовой перезагрузки НЕ восстановлен по причине INFLIGHT модемной службы.

## Реализация
- Native: C:\DriveTelemetry\Chipsee\GyroBridge\src\gyrobridge_prod.c; бинарный файл bin\gyrobridge_prod (NDK arm64).
- На устройстве: /data/local/tmp/dt_gyrobridge_prod, права root 0700; калибровка /data/local/tmp/dt_gyro_bias_prod.txt root 0600.
- Android клиент: sensors/platform/GyroBridgeClient.kt — android.net.LocalSocket в файловой Unix namespace вместо TCP:17776 и лабораторного токена.
- Socket /data/local/tmp/dt_gyrobridge_prod.sock имеет владельца u0_a104 (UID 10104), права 0600; native server дополнительно проверяет SO_PEERCRED UID.
- Один daemon (flock), IMU отключён в простое; во время подключения CTRL2_G=0x4C (104 Hz, ±2000 dps), при отключении возвращается 0x00.
- Native daemon включает отдельный watchdog-процесс, восстанавливающий 0x00 после падения основного процесса; авария была испытана SIGKILL.
- Root bootstrap GyroDaemonStarter.kt запускает root daemon через штатный su 0, исключительно в Chipsee AOSP/userdebug; Android BOOT_COMPLETED получает ChipseeBootReceiver.
- При начале поездки GyroBridgeGyroscopeSource подключается к тому же GyroscopeSource/ImuSample, что стандартный Android; серверный формат не меняется.
- GMS-ветка по условию BuildConfig.USES_GMS_ACTIVITY_RECOGNITION использует прежний AndroidGyroscopeSource.
- Только раздел /data. Ничего не записывалось в system/vendor/boot/modem NAND/EFS/NV.

## Новая калибровка, датчик неподвижен на столе
- 12 секунд, 1248 сэмплов, 104 Гц; IO errors=0, late_resync=0.
- Отклонение для стабильно неподвижного участка: X mean +0.02519967, SD 0.00107297 rad/s; Y mean -0.05173680, SD 0.00073215; Z mean +0.01996216, SD 0.00066184.
- Данные приняты автоматической проверкой на вариацию и выбросы.
- После компенсации в реальном интерфейсе: X=-0.0008, Y=+0.0004, Z=-0.0016 rad/s.
- Raw: Logs\gyro_calibration_stationary_20261122.csv; JSON: Logs\gyro_calibration_stationary_20261122_stats.json.
- НЕ проводилась калибровка знаков осей, масштаба, температурного дрейфа и предельных динамических угловых скоростей. Заводская точность НЕ доказана.

## Испытания
1. Unix socket idle: READY_GYROBRIDGE_PROD, 10104 owner, CTRL2_G=0x00.
2. Live client: PEER_AUTHENTICATED uid=10104, CALIBRATION_OK, CTRL2_G=0x4C, показания от реального I²C на экране.
3. Закрытие экрана: SESSION_END samples=3102, io_errors=0; RESTORE_CTRL2_G status=OK; CTRL2_G=0x00.
4. Первый cold boot в BENCH: ChipseeBoot пишет BENCH mode; daemon READY с новым watchdog; датчик OFF; chipsee-test-01 сохранён.
5. Второй cold boot в PRODUCTION: ChipseeBoot пишет Production monitoring start requested; GyroDaemonStarter writes native bootstrap; Android service isForeground=true type=location (BOOT_COMPLETED allowlist); DayMonitoring enabled, AOSP classifier started accel=true gyro=false GNSS providers=1. На столе поездка НЕ возникла.
6. Авария SIGKILL parent PID 2194 при CTRL2_G=0x4C, отдельный watchdog восстановил регистр: WATCHDOG_CRASH_RESTORE status=OK; фактический регистр 0x00.
7. Следующий ручной старт поездки в BENCH без ADB запуска daemon: root bootstrap повторно запрошен приложением; новый READY_GYROBRIDGE_PROD watchdog=2599, PEER_AUTHENTICATED, gyro samples forwarded 1/500. После остановки: SESSION_END samples=2706, RESTORE status OK, telemetry_mode=IDLE.
8. AOSP build + 109/109 unit-тестов успешно. GMS compile после изменений запущен отдельно, итог смотреть по журналу.

## Пороги движения
- ActivityRecognitionTripGate.kt: 10 секунд автомобильной активности с confidence !=low; 80 секунд неавтомобильной активности для auto-started trip. Уже есть JVM unit tests, прошли.
- AndroidActivityRecognitionSource.kt AOSP классифицирует каждые 5000мс, automotiveWindowsToEnter=2, stationaryWindowsToEnter=3, automotiveHoldAfterEvidenceMs=30000. Следовательно, 10/80 секунд действуют ПОСЛЕ соответствующей классификации, а фактическая задержка относительно физического старта/остановки может быть больше. Без автомобиля точные задержки не измерены.
- В BENCH по-прежнему ручной Старт/Стоп, 150s manualAutoFinish отключён.
- При обнаружении движения в production сейчас используются GNSS + accel, так как TYPE_GYROSCOPE Rockchip HAL по-прежнему отсутствует. GyroBridge даёт gyro в записи поездки, но НЕ в AOSP standby classifier.

## Критический блокер LTE / почему реальная автомобильная поездка пока невозможна
- После первого cold boot штатная модемная служба EC25 начала SSR: 19:18:09 MSK INFLIGHT_SET_BEFORE_FIRST_AND_ONLY_SSR, затем DT_SSR_REQUEST_ACCEPTED.
- Ошибкой порядка испытаний была вторая перезагрузка в 19:18:15 MSK — до завершения SSR. Преждевременный reboot прервал операцию.
- После второго boot BOOT_SUPERVISOR EXIT 24: EXECUTE_REFUSED_STALE_INFLIGHT. Автоповтор заблокирован.
- В момент диагностики AT+CPIN READY, AT+CEREG 0,2 (поиск сети), AT+CGATT 0; RIL OUT_OF_SERVICE; Ethernet VALIDATED, CELLULAR не подключён.
- Read-only: modem fw EC25EUXGAR08A13M1G, USB 2c7c:0125, QDSP ONLINE, crash_count 0.
- --dry-run root supervisor: PREFLIGHT_PASS original_firmware_intact; DRY_RUN_PREFLIGHT_PASS, exit0. Не записывал в модем; INFLIGHT сохранён.
- Без нового отдельно согласованного RAM/SSR восстановления LTE не будет подтверждён. НЕ удалять /data/local/tmp/dt_ec25_autorecovery_20261122/INFLIGHT и не делать очередной reboot, пока не согласована безопасная процедура с защитой от повторного прерывания.
- В PC скрипт verify_gyrosocket_boot_20261122.ps1 добавлена защита REBOOT_REFUSED_EC25_INFLIGHT или FAULT_LATCH.
- Успешный пример ранее: boot_4492fbe7-6f52-4fa2-817c-9b6b697daf9e.log — LTE_REGISTERED_AND_ATTACHED_AFTER_SSR 13:07:35Z.

## Артефакты
- APK: C:\DriveTelemetry\Chipsee\Builds\Chipsee_AOSP_GyroBridge_Autostart_Bias_20261122.apk
- APK SHA256: D6C3AF3B57DA4DF81ADEAE3107FC6733BF1B58BD26401EAC113DAA123388AB70
- Предыдущий APK: C:\DriveTelemetry\Chipsee\Backups\GYRO_AUTOSTART_20261122\before_gyrosocket_autostart.apk
- Native: C:\DriveTelemetry\Chipsee\GyroBridge\bin\gyrobridge_prod
- Boot logs: Logs\gyro_autoboot_bench_verified_20261122.log, Logs\gyro_autoboot_20261122.log (production).
- Native log /data/local/tmp/dt_gyrobridge_prod.log.
- Последнее состояние на устройстве: BENCH=true, DayMonitoring=false, telemetry_mode=IDLE, CTRL2_G=0x00, native daemon жив и ждёт клиента. SIM видна, LTE не зарегистрирован.

## Оставшиеся работы
- Решить modem STALE_INFLIGHT после отдельного согласования риска повторного SSR, восстановить МТС и проверить LTE/VALIDATED без Ethernet.
- Реальные дорожные испытания порогов 10/80 с временными метками фактического движения и источника automotive/stationary, проверка длительных остановок в пробке, измерение задержек классификатора.
- Калибровка направления осей/масштаба на контролируемом вращении и температурный дрейф.
- OEM production security: userdebug su доступен приложению, это не серийная защищённая модель. Для серии необходим vendor-signed сервис/HAL с SELinux и packaging без ручного ADB staging.
- Долговременный stress 24ч+, suspend/resume, одновременная работа с UVC камерами и LTE; детектор движения GNSS/accel и возможное использование gyro в standby.
