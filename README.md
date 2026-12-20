# Luces-Cuy (Android BLE)

Aplicación nativa Android en **Kotlin** con diseño minimalista en tema claro (100 % íconos vectoriales, sin imágenes ni fotografías) para controlar **3 canales de iluminación** en un **ESP32-S3** por **Bluetooth Low Energy (BLE)**.

## Especificación BLE

| Parámetro | Valor |
| :--- | :--- |
| **Nombre BLE** | `Luces-Cuy` |
| **Service UUID** | `4fafc201-1fb5-459e-8fcc-c5c9c331914b` |
| **Characteristic UUID** | `beb5483e-36e1-4688-b7f5-ea07361b26a8` |
| **CCCD Descriptor UUID** | `00002902-0000-1000-8000-00805f9b34fb` |
| **Comandos UTF-8** | Cocina: `1:1`, `1:0`, `1:T` · Sala: `2:1`, `2:0`, `2:T` · Luz 3: `3:1`, `3:0`, `3:T` · General: `ALL:1`, `ALL:0`, `?` |
| **Estado recibido** | `S:x,y,z` (ej. `S:1,0,1`) por Notify / Read |

## Características principales

- **Compatibilidad:** `minSdk 26` (Android 8.0) a `targetSdk 34` (Android 14).
- **Permisos dinámicos:** `BLUETOOTH_SCAN` y `BLUETOOTH_CONNECT` en Android 12+ (API 31+), y `ACCESS_FINE_LOCATION` en Android 11 o inferior.
- **Sincronización en tiempo real:** Suscripción automática a notificaciones CCCD + consulta `?` al conectar; refleja cambios hechos desde otros celulares o desde la pantalla táctil del ESP32-S3.
- **Multi-usuario (liberación automática de cupo BLE):** Cierra limpiamente la sesión GATT (`disconnect()` + `close()`) al pasar a segundo plano (`onStop`) o tras **60 segundos de inactividad**, y reconecta automáticamente al volver a primer plano (`onStart`) o al tocar la píldora superior de estado BLE.

## Compilación automática en GitHub Actions (sin instalar Android Studio ni JDK)

El workflow `.github/workflows/build-apk.yml` compila el proyecto automáticamente con `./gradlew assembleDebug` en cada `push` o mediante ejecución manual (`workflow_dispatch`) y publica el artefacto descargable **`Luces-Cuy-APK`**.
