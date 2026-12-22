# Arquitectura y Flujo de Trabajo — SpotiEcho / Echopotify

Este proyecto se compone de **3 repositorios conectados**:

1. **Web / PWA (UI, Spotify Web API, Lyrics, Motion Artwork/Canvas):**
   - Repo: `https://github.com/CyberMedina/echopotify` (rama `main`)
   - Despliega automático a GitHub Pages (`https://cybermedina.github.io/echopotify/`) en cada `git push` a `main`.
   - Siempre subir el query `?v=` en `index.html` al editar archivos `.js` o `.css` para invalidar caché de WebView/PWA.

2. **Motor de audio nativo Rust (`librespot` ARM64):**
   - Repo: `https://github.com/CyberMedina/librespot` (rama `spotiecho`, fork sobre `librespot v0.8.0`).
   - Recibe comandos IPC por `stdin` (`PLAY`, `PAUSE`, `SEEK`, `LOAD_CONTEXT`, `LOAD_TRACKS`, `LOAD_RADIO`, `GET_CANVAS`, etc.) y emite eventos por `stderr` con prefijo `__EVT__:<evento>|<trackId>|...`.
   - Nunca subir binarios compilados `.so` al repositorio.

3. **App Android Nativa (Capacitor + puente Java + CI/CD):**
   - Repo: `https://github.com/CyberMedina/echopotify-android` (rama `main`)
   - Clonar siempre con `git clone --recursive https://github.com/CyberMedina/echopotify-android.git` (referencia `CyberMedina/librespot` como submodule en `native/librespot`).
   - Puente JS ↔ Android en `MainActivity.java` (`window.SpotiEchoNative`) y `MobileLibrespotEngine.java` (`window.onNativeLibrespotEvent`).
   - CI/CD en `.github/workflows/build-android.yml`: al subir un tag `v*` (ej. `v1.4.0`), compila `liblibrespot.so` (ARM64), sincroniza el bundle offline desde `CyberMedina/echopotify`, corre `npx cap sync android`, genera el APK y publica el GitHub Release automáticamente.
   - La app detecta nuevos Releases desde `Ajustes → Sistema → App nativa (APK)` para descargar el APK actualizado.

## Flujo obligatorio al implementar features

- **Solo Web / UI / CSS / JS:**
  1. Editar en `CyberMedina/echopotify`.
  2. Hacer bump de `?v=` en `index.html`.
  3. `git push origin main` (GitHub Pages + OTA actualizan los clientes sin recompilar APK).

- **Cambios en Android (Java / Capacitor):**
  1. Editar en `CyberMedina/echopotify-android` y validar con `./gradlew :app:compileDebugJavaWithJavac`.
  2. `git push origin main`.
  3. Crear y subir tag semver (`git tag vX.Y.Z && git push origin vX.Y.Z`) para disparar la Release en GitHub Actions.

- **Cambios en Rust (`librespot`):**
  1. Editar dentro de `native/librespot` en la rama `spotiecho` y hacer `git push origin spotiecho`.
  2. En `echopotify-android`, commitear el nuevo puntero del submodule (`git add native/librespot && git commit ... && git push origin main`).
  3. Crear y subir tag `vX.Y.Z` para que GitHub Actions recompile `liblibrespot.so` + APK y publique la Release.

- **Diagnóstico de errores:**
  - Los fallos de `librespot` y Android se guardan en un ring buffer persistente (`native_diag.log`) y se exportan junto con los logs web desde `Ajustes → Sistema → Compartir reporte de fallos`.
