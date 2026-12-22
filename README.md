# TBK TempSpike Bridge — Android test project (0.1.0)

A separate Android companion test project for the ThermoPro TP960 family. It does not modify the live Smoking Studio or either recipe-book repository.

## Current milestone
- Requests Android Bluetooth permissions and scans for nearby TP960-family devices.
- Attempts to decode the documented 7-byte TP96x passive advertisement format when the unit broadcasts it.
- Checks for a known active-GATT service but deliberately sends no unverified commands.
- Displays Celsius and Fahrenheit readings.

## Important limitations
This is an experimental test build. It has not yet been built or tested against the user's physical TP960. The passive decoder is based on the published Bluetooth-Devices/thermopro-ble parser. Active-GATT variants require their exact handshake and notification exchange to be confirmed before live values can be decoded. No Smoking Studio integration is included.

Do not use displayed readings as a substitute for a calibrated food thermometer until validated.

## Build
The GitHub Actions workflow builds a debug APK when code is pushed to main or when manually started from the Actions tab. The APK is uploaded as a downloadable workflow artifact.

## Test
1. Charge and power on the booster; remove the probe from its charging slot.
2. Install the debug APK and grant Nearby devices permission.
3. Tap Scan for TP960.
4. Record whether the app finds a TP960 device and whether it displays readings. Keep the official ThermoPro app closed during this test.
