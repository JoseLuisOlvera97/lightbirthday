# 🎄 Luces Navideñas (Android)

Una aplicación ligera y minimalista para Android que dibuja una guirnalda animada de foquitos navideños alrededor de toda tu pantalla **y** de cualquier ventana flotante o dividida.

Todo el proyecto está diseñado con un enfoque de **máxima simplicidad**: sin librerías externas, sin imágenes pesadas, sin archivos XML de interfaz y con un único archivo Kotlin (`MainActivity.kt`) que contiene la interfaz, el motor gráfico y el servicio de accesibilidad.

---

## ✨ Características principales

- **Dos modos de uso:**
  - **Pantalla completa:** foquitos animados alrededor de todo el borde de la pantalla (incluyendo barras de sistema y área del notch/cámara).
  - **Pantalla completa + ventanas flotantes:** además del marco general, detecta y enmarca automáticamente cada ventana flotante o en pantalla dividida.
- **Animación fluida y eficiente:**
  - Los foquitos se prerenderizan en memoria como *sprites* (`Bitmap`), evitando recalcular sombras y curvas en cada cuadro.
  - La geometría del cable (curva tipo guirnalda) y la posición/ángulo de cada foquito se cachean por tamaño de ventana.
  - Limitada a ~30 fps y pausada automáticamente cuando la ventana no es visible para ahorrar batería.
- **Interfaz dibujada por código:** tarjetas seleccionables, iconos de vista previa y círculos de verificación renderizados directamente con `Canvas`, `Paint` y `GradientDrawable`.
- **Soporte para multitarea / pantalla de inicio:** lógica pensada para evitar que las miniaturas animadas de Recientes se enmarquen por error.

---

## 📸 Capturas de pantalla


| Pantalla principal | Pantalla completa | Con ventana flotante |
| :---: | :---: | :---: |
| ![Pantalla principal](<img width="588" height="1280" alt="imagen" src="https://github.com/user-attachments/assets/5ab3ccf0-5b11-4afb-8bbb-fcb7590ff9d1" />
) | ![Modo pantalla completa](<img width="588" height="1280" alt="imagen" src="https://github.com/user-attachments/assets/edb093bc-49ae-4b28-9b73-dc07233a60a6" />
) | ![Modo ventanas flotantes](<img width="588" height="1280" alt="imagen" src="https://github.com/user-attachments/assets/6ebdc4e6-7ad3-484a-bf39-c9306e22d1ae" />
) |

### Vista esquemática de cómo funcionan los modos

```text
  ┌─────────────────────┐        ┌─────────────────────┐
  │ 🔴 🟡 🟢 🔵 🟠 🔴 │        │ 🔴 🟡 🟢 🔵 🟠 🔴 │
  │ 🟠             🟡 │        │ 🟠             🟡 │
  │ 🔵             🟢 │        │ 🔵  ┌─────────┐ 🟢 │
  │ 🟢             🔵 │        │ 🟢  │🔴🟡🟢🔵│ 🔵 │
  │ 🟡             🟠 │        │ 🟡  │🟠     🟡│ 🟠 │
  │ 🔴 🟠 🔵 🟢 🟡 🔴 │        │ 🔴  └─────────┘ 🔴 │
  └─────────────────────┘        └─────────────────────┘
     Pantalla completa              Pantalla completa +
                                     Ventanas flotantes
```

---

## 🧩 La simplicidad de su arquitectura

En lugar de dividir el proyecto en decenas de clases, fragmentos, ViewModels y archivos XML, todo vive en **4 componentes claros** dentro de `MainActivity.kt`:

1. **`LightsView` (Motor gráfico)**
   - Precalcula los 5 colores de foquitos con halo luminoso, casquillo y reflejo en `Bitmap`.
   - Construye el cable en forma de guirnalda con `Path` y `PathMeasure`.
   - Recorta (`clipOutRect`) las áreas donde una ventana flotante se superpone a la pantalla o a otra ventana, para que las luces nunca queden mal encimadas.
2. **`LightsAccessibilityService` (Overlay en segundo plano)**
   - Crea una ventana `TYPE_ACCESSIBILITY_OVERLAY` encima de todo el sistema (`FLAG_NOT_TOUCHABLE` y `FLAG_NOT_FOCUSABLE` para no bloquear tus toques).
   - Consulta las ventanas activas en un hilo de fondo (`HandlerThread`) para no trabar la animación.
   - Usa `SharedPreferences` para recordar si las luces están encendidas y en qué modo.
3. **Componentes de UI por código (`ModeIconView`, `CheckDot`, `ModeCard`)**
   - Dibujan los iconos de teléfono, el borde dorado de selección y la palomita sin necesitar recursos PNG o SVG.
4. **`LauncherActivity` (Pantalla principal)**
   - Solo permite elegir el modo, encender/apagar las luces y abrir los ajustes de accesibilidad si el servicio aún no está activo.

```text
  LauncherActivity (UI)
          │
          ▼ guarda estado en SharedPreferences
  LightsAccessibilityService (en segundo plano)
          │
          ├── Hilo secundario (xmas-worker): lee ventanas flotantes
          ▼
     LightsView (Overlay GPU con sprites en caché)
```

---

## 🚀 Cómo usar la aplicación

1. **Instala y abre** la aplicación *Luces navideñas*.
2. Toca **“Abrir ajustes de accesibilidad”** y activa el servicio **Luces navideñas**.
3. Regresa a la app y elige uno de los dos modos:
   - Toca una tarjeta para **encender** ese modo.
   - Vuelve a tocar la tarjeta activa para **apagar** las luces.

### Recomendación para mantenerla activa en segundo plano (MIUI / HyperOS / Android)

Como Android puede cerrar procesos al deslizar la app en la multitarea:

1. Activa **Inicio automático** en los ajustes de la app.
2. En **Batería / Ahorro de batería**, elige **Sin restricciones**.
3. *(Opcional)* Bloquea la app con el candado en la vista de **Recientes**.

---

## 🛠️ Personalización rápida

Dentro de `LightsView` en `MainActivity.kt` puedes ajustar fácilmente la apariencia de las luces:

| Variable | Función | Valor por defecto |
| :--- | :--- | :--- |
| `bulbRadius` | Tamaño de cada foquito | `4f * d` |
| `spacing` | Distancia entre foquitos | `34f * d` |
| `inset` | Separación respecto al borde | `2f * d` |
| `swagLength` | Distancia entre ganchos del cable | `96f * d` |
| `sag` | Profundidad de la curva del cable | `7f * d` |

También puedes modificar los colores editando el arreglo `LIGHT_COLORS`.

---

## 📋 Requisitos

- **Android** (con soporte de `AccessibilityService` y overlay de accesibilidad).
- Sin dependencias externas ni permisos de internet.
