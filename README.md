# White Noise

A personal Android app that plays generated white, pink or brown noise. When playback
stops, it turns Bluetooth off so a Bluetooth sleep mask disconnects and powers down.

- **Start:** turns Bluetooth on if it's off, waits up to 15 s for a Bluetooth audio
  device, then fades the noise in.
- **Stop:** happens after 2 hours, when you press Stop (in the app or the notification),
  or when the audio device disconnects. The noise fades out over 8 s, playback stops,
  and Bluetooth turns off.

## Why targetSdk is 32
Apps that target Android 13 (SDK 33) or newer can't turn Bluetooth on or off. This app
targets 32 on purpose so `BluetoothAdapter.enable()/disable()` still work. Don't raise
`targetSdk`. The Play Store won't accept this app, which doesn't matter for an app you
install yourself.

## Install
1. Open this folder in Android Studio and accept any prompts to install the SDK or upgrade Gradle.
2. On the phone: Settings → About phone → tap Build number 7 times, then
   Settings → System → Developer options → turn on USB debugging (or Wireless debugging).
3. Connect the phone and press Run.

## Tuning knobs
All of these are in `NoiseService.kt` (companion object): `TIMER_MS`, `FADE_IN_MS`,
`FADE_OUT_MS`, `BT_WAIT_MS`, `BT_OFF_DELAY_MS`, `MASTER_GAIN`.
The noise colour and its level are set in `NoiseGenerator.kt`.

## Debugging
Run `adb logcat -s WhiteNoise` to see what `enable()`/`disable()` returned. The app's
status line also says whether Bluetooth was turned off or Android blocked it.
