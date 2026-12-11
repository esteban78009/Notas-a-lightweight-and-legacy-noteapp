# Notas

APP de notas para android diseñada para ser ligera en dispositivos viejos y / o de bajos recursos
escrita en java sin dependencias de terceros

- **Android mínimo:** 6.0 (API 23) · probada en un Galaxy Tab Active 2 (SM-P350)
- **Idiomas:** español e inglés (elección manual o seguimiento del sistema)
- **Datos:** 100% locales, sin red, sin cuentas, sin analíticas

## Características

### Escritura
- Trazos con **presión del lápiz** y cuatro texturas: pluma estilográfica,
  lápiz, marcador y resaltador.
- **Rechazo de palma**: la mano apoya mientras escribes.
- Pan/zoom con dos dedos; formato de página landscape, portrait o libre
  (sin bordes), fijo al crear la nota.
- Goma con tamaño ajustable; botón del lápiz reasignable; docks configurables.
- Herramientas de **texto**, **formas** (línea, rectángulo, elipse, triángulo,
  polilínea, curva) e **inserción de imágenes**.
- **Deshacer/rehacer por página.**

### Papel y exportación
- Fondos de papel: blanco, rayado, cuadriculado, de puntos, columnas y
  rayado con margen.
- **Exportación a PDF** 
- Varias hojas por nota, con salto directo de página.

### Calculadora gráfica
- Funciones **f(x)** y superficies **f(x,y)** en vista 3D.
- **Inecuaciones** en R² (≤, ≥, <, >) con region sombreada.
- Teclado matemático propio (números, griegas, √, ∫, paréntesis): los
  diálogos de la app nunca abren el IME del sistema.
- Varias gráficas superpuestas; rango configurable o el vista actual.

### Apariencia
- Modo oscuro y modo claro.
- Orientación de pantalla: sistema, portrait o landscape forzado.

## Estructura del código

```
app/src/main/java/com/lyaomisu/notas/
├── InkNoteActivity.java   UI raíz: diálogos, exportación, cambio de nota
├── NotasApp.java          Application (inicializa L10n)
├── L10n.java              Cadenas traducibles desde código sin Context
├── calc/                  Parser de expresiones, inecuaciones, teclado
├── config/                PenConfig (color, grosor, textura, botón)
├── data/                  Note, Notebook, Storage (JSON), FuncPlot, imágenes
├── export/                PdfExporter (vectorial) y ShareProvider
├── ink/                   InkView, renderizadores, viewport, goma, historial
├── prefs/                 AppSettings y LocaleHelper (idioma)
└── ui/                    ToolbarController, MathKeyboard, UiKit
```

Los datos viven en `filesDir/notas/`: un JSON por nota (`note_<id>.json`),
las imágenes en `img/` y un índice `notes.json` (con copia `.bak`).

## Compilar

Requiere JDK 8+ y el Android SDK (compileSdk 35).

```bash
# ajusta sdk.dir en local.properties (no se sube al repo)
gradle assembleDebug          # APK en app/build/outputs/apk/debug/
gradle installDebug           # requiere un dispositivo/emulador conectado
```

Sin wrapper de Gradle a propósito: se usa el Gradle del sistema (probado con
8.11.1).

Opcional: `gradle assembleDebug -PabiSplit` genera APKs separados por
arquitectura (32 bits `armeabi-v7a` y 64 bits `arm64-v8a`). La app no trae
bibliotecas nativas (100% Java), así que un solo APK universal funciona en
cualquier dispositivo; la separación es solo de nombre.

## Privacidad

La app no declara ningún permiso. No hay conexión a red: el PDF exportado se
comparte solo mediante un `ContentProvider` propio (`ShareProvider`) con
permisos temporales.

---

# Notes (English)

Handwritten notes app for Android, designed for use with a stylus. Written
entirely in native Java with **zero third-party dependencies** and zero
permissions: everything is stored in the app's private storage.

- **Min Android:** 6.0 (API 23) · tested on a Galaxy Tab Active 2 (SM-P350)
- **Languages:** Spanish and English (manual choice or follow the system)
- **Data:** 100% local, no network, no accounts, no analytics

### Features

**Writing**
- Stylus **pressure-sensitive** strokes with four textures: fountain pen,
  pencil, marker and highlighter.
- **Palm rejection** so your hand rests on the screen while writing.
- Two-finger pan/zoom; landscape, portrait or free (borderless) page format,
  fixed at note creation.
- Adjustable eraser size; remappable pen button; configurable docks.
- **Text**, **shapes** (line, rectangle, ellipse, triangle, polyline, curve)
  and **image insertion** tools.
- **Per-page undo/redo.**

**Paper and export**
- Paper backgrounds: plain, ruled, grid, dots, columns and ruled with margin.
- **Vector PDF export** (strokes exported as curves, not images) with the
  paper texture on every page.
- Multiple sheets per note, with direct page jump.

**Grapher**
- **f(x)** functions and **f(x,y)** 3D surfaces.
- **Inequalities** in R² (≤, ≥, <, >) with shaded regions.
- Built-in math keyboard (numbers, Greek letters, √, ∫, parentheses): the
  app's dialogs never open the system IME.
- Several overlaid plots; configurable range or the current view.

**Appearance**
- Dark and light mode.
- Screen orientation: system, forced portrait or landscape.

### Build

Requires JDK 8+ and the Android SDK (compileSdk 35).

```bash
# set sdk.dir in local.properties (not committed)
gradle assembleDebug          # APK in app/build/outputs/apk/debug/
gradle installDebug           # needs a connected device/emulator
```

No Gradle wrapper on purpose: the system Gradle is used (tested with 8.11.1).

Optional: `gradle assembleDebug -PabiSplit` produces per-architecture APKs
(32-bit `armeabi-v7a` and 64-bit `arm64-v8a`). The app ships no native
libraries (100% Java), so a single universal APK works on any device; the
split is only a naming distinction.

### Privacy

The app declares no permissions. There is no network access: exported PDFs
are shared only through a custom `ContentProvider` (`ShareProvider`) with
temporary grants.

Uso de IA
se hizo uso de qwen4 35b a3b para la ayuda de tanto el readme como para la aplicacion en general
