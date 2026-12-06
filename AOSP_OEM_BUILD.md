# DriveTelemetry: GMS and AOSP build variants

The Android app now has one source tree with two product flavors:

- `gms` — Google Play / phones with Google Mobile Services. Keeps the existing Fused Location Provider and Google Activity Recognition behavior.
- `aosp` — OEM Android / AOSP. Contains no `com.google.android.gms` source imports and does not package `play-services-location` as a direct dependency.

## Build commands

From `Android_Telemetry\\android`:

```powershell
.\\gradlew.bat clean assembleGmsDebug
.\\gradlew.bat clean assembleAospDebug
```

Release artifacts:

```powershell
.\\gradlew.bat bundleGmsRelease
.\\gradlew.bat assembleAospRelease
```

Google Play should continue to use `gmsRelease`. OEM manufacturers should receive `aospRelease`.

## AOSP implementation

Location is obtained with the platform `android.location.LocationManager`.

Vehicle activity is produced locally from `LocationManager` + accelerometer + gyroscope with hysteresis. It emits only the states the existing DriveTelemetry runtime actually needs: `automotive`, `stationary`, and `unknown`. Missing IMU or network location providers degrade gracefully; GNSS-only operation is supported.

The existing manual-trip auto-stop remains connected to `ActivityRecognitionSource` and therefore continues receiving non-automotive samples in the AOSP flavor. The day-monitoring gate also remains connected, so the architecture can support a future AOSP auto-start after its service/source lifecycle is re-enabled and validated.

## ML Kit

The project uses `com.google.mlkit:face-detection:16.1.7`, the bundled face detector model. This is intentionally retained in both flavors. It is not the Play-Services-delivered artifact `com.google.android.gms:play-services-mlkit-face-detection`.
