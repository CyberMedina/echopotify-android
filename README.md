# SpotiEcho Android (`echopotify-android`)

Wrapper nativo Android (Capacitor + motor de audio nativo **librespot** ARM64) para [CyberMedina/echopotify](https://github.com/CyberMedina/echopotify).

## Arquitectura de repositorios

- **Web / PWA:** [CyberMedina/echopotify](https://github.com/CyberMedina/echopotify) (GitHub Pages + bundle offline).
- **Motor Rust:** [CyberMedina/librespot](https://github.com/CyberMedina/librespot) (rama `spotiecho`, referenciado como submodule en `native/librespot`).
- **Cliente Android:** este repositorio (`MobileLibrespotEngine.java`, `MainActivity.java`, `PlaybackNotificationService.java`, `OtaBundleManager.java`, `NativeMediaDiskCache.java`).

## Cómo clonar y compilar en una PC nueva

```bash
git clone --recursive https://github.com/CyberMedina/echopotify-android.git
cd echopotify-android
npm ci
```

1. **Compilar `liblibrespot.so` (ARM64):**
   Requiere Rust (`rustup target add aarch64-linux-android`) y Android NDK r26+.
   ```powershell
   .\build-librespot-arm64.ps1
   ```
2. **Sincronizar bundle web offline (opcional si tienes `echopotify` clonado):**
   ```powershell
   .\sync-web-bundle.ps1 -SourceRepo "C:\ruta\a\echopotify"
   ```
3. **Compilar APK:**
   ```powershell
   cd android
   .\gradlew.bat assembleDebug
   ```

## CI/CD en GitHub Actions

El workflow [.github/workflows/build-android.yml](.github/workflows/build-android.yml) compila Rust (`liblibrespot.so`), sincroniza el bundle web de `CyberMedina/echopotify`, compila el APK y lo sube como artefacto / Release.

### Disparar una nueva Release automática
```bash
git tag v1.3.0
git push origin v1.3.0
```
También puedes lanzarlo manualmente desde **Actions → Build & Release Android APK → Run workflow**.

### Secrets opcionales para firma Release (recomendado)
Si agregas estos 4 secrets en **Settings → Secrets and variables → Actions**, los builds `release` / tags se firman automáticamente con tu keystore (si no están configurados, hace fallback limpio a firma debug):

- `KEYSTORE_BASE64` — contenido de tu `.keystore`/`.jks` codificado en base64.
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS`
- `KEY_PASSWORD`
