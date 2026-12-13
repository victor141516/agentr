# Agentr

Agente de IA para Android (estilo OpenClaw) que conversa contigo y maneja el teléfono por ti. Material You, Jetpack Compose, minSdk 31.

## Qué hace

- **Varias conversaciones** en paralelo: cada una puede responder texto y ejecutar acciones; el agente sigue trabajando en segundo plano (servicio en primer plano) mientras opera otras apps.
- **81 herramientas** agrupadas por categoría (se activan/desactivan en Ajustes › Herramientas):
  - **Control de pantalla**: `read_screen` (árbol de accesibilidad con ids), `take_screenshot` (con cajas numeradas *set-of-marks*), `ocr_screen` (ML Kit), `tap`/`long_press`/`double_tap`, `type_text`, `swipe`, `scroll`, `press_key`, `wait`, `find_elements`. Funciona con el servicio de accesibilidad o con Shizuku/root (`uiautomator`, `input`, `screencap`).
  - **Apps e intents**: listar/abrir apps, `start_intent`, `open_url`, páginas de ajustes, compartir, desinstalar.
  - **Comunicación**: llamadas, SMS (enviar/leer), contactos, registro de llamadas, correo, WhatsApp.
  - **Archivos**: listar, leer (también imágenes), escribir, mover, copiar, borrar, buscar.
  - **Sistema**: información del dispositivo, volumen, modo de sonido, No molestar, linterna, brillo, portapapeles, ubicación, vibración.
  - **Productividad**: alarmas, temporizadores, calendario, **rutinas programadas** (el agente puede crearlas).
  - **Notificaciones**: leer, descartar, abrir, **responder** (RemoteInput) y pulsar acciones.
  - **Multimedia**: controlar reproducción, qué suena, texto a voz, fotos recientes, ver imágenes.
  - **Web**: `fetch_url`, `web_search`, `download_file`. **Shell** (Shizuku/root). **Memoria** persistente.
  - **Interacción**: `ask_user` pregunta con 2–8 opciones que se muestran como botones en el chat, en la burbuja flotante y (hasta 3) en la notificación; opcionalmente admite otra respuesta escrita o dictada. El agente espera sin límite de tiempo hasta que respondes.
  - **Conversaciones**: `list_conversations`, `search_conversations` (sin distinguir mayúsculas ni tildes, con fragmentos), `read_conversation` (transcripción paginada, con o sin herramientas), `rename_conversation` y `delete_conversation` (pide confirmación).
- **Compactación automática de contexto**: con el `inputTokens` de cada respuesta y la ventana del modelo (catálogo, o 200k Claude / 400k GPT-5 / 128k por defecto), al superar el umbral (75 % por defecto) primero acorta los resultados de herramientas antiguos (todos menos los de los últimos 3 pasos) y, si no basta, resume la parte anterior al último mensaje del usuario (compactación nativa de Codex cuando está disponible; si no, un resumen estructurado del mismo modelo). Si la API responde «contexto excedido», compacta de emergencia y reintenta una vez. El chat muestra un separador «Contexto resumido» expandible y el historial completo; menú «Compactar ahora» y ajustes en Ajustes › Modelo.
- **Estrategia eficiente**: el prompt del sistema prioriza herramientas directas → intents/deep links → árbol de accesibilidad → capturas/OCR solo cuando hacen falta.
- **Confirmaciones** para acciones sensibles (llamar, SMS, borrar, shell…), también desde la notificación; «Permitir siempre» por herramienta. **Modo YOLO** (Ajustes › Herramientas): el agente nunca pide permiso, ni en la app ni en sus respuestas, y acepta los diálogos de confirmación del sistema para lo que le pides.
- **Burbuja flotante** sobre otras apps: mientras el agente trabaja, un globo muestra cada paso (se oculta solo a los pocos segundos), con botón de parar y aprobaciones en línea. Sigue visible al terminar: tócala para dictar por voz y enviar el mensaje a la misma conversación (si el agente sigue trabajando, se pone en cola). Arrástrala para moverla o suéltala en ✕ para ocultarla. Usa el servicio de accesibilidad o, si no está activo, el permiso «Mostrar sobre otras apps». Notificación al terminar si estás en otra app.
- **Asistente digital**: Agentr aparece en Ajustes de Android › Apps predeterminadas › «App de asistente digital» (acceso directo en Ajustes › Control del teléfono). Al invocarlo (mantener pulsado el botón de encendido si el móvil lo asigna al asistente, deslizar desde una esquina inferior o el botón de asistente) se abre un panel sobre la app en la que estés que empieza a escuchar; con el icono de teclado puedes escribir o corregir el texto. Cada petición crea una conversación nueva y la burbuja muestra el progreso.
- **Entrada**: imágenes adjuntas, dictado por voz, compartir texto/imágenes a Agentr, ficha de Ajustes rápidos, `agentr://new`.
- **Motor de dictado** (Ajustes › Personalización › Dictado por voz), para el micrófono del chat y la burbuja: reconocimiento de Android; **Claude** (WebSocket `voice_stream` de Claude Code con el motor conversacional Nova 3 y la cuenta de Claude: el texto aparece palabra a palabra mientras hablas; si el servidor no lo acepta, usa el flujo clásico); o **ChatGPT (Codex)** (`/backend-api/transcribe` con la cuenta de ChatGPT: la grabación se corta en cada pausa y cada frase se transcribe mientras sigues hablando); o **Gemini** (cada frase se envía como audio a `gemini-2.5-flash`, con la cuenta de Google o una clave de API; igual que Codex, frase a frase en cada pausa). En el chat, con Claude o ChatGPT el texto se escribe directamente en el cuadro de mensaje y la grabación sigue aunque hagas pausas: ⏹ la detiene y deja el texto para revisarlo, Enviar la detiene y envía el mensaje, ✕ la cancela. En la burbuja se ve en el panel de voz y se envía con «Enviar».

## Autenticación

| Método | Cómo |
|---|---|
| Cuenta de ChatGPT (Codex) | OAuth PKCE con servidor local `localhost:1455` (vuelve sola a la app), código de dispositivo o importar `~/.codex/auth.json`. Usa `chatgpt.com/backend-api/codex/responses`. |
| Cuenta de Claude (Claude Code) | OAuth PKCE pegando el `código#estado`, o un token de `claude setup-token`. Peticiones con la identidad de Claude Code. |
| Cuenta de Google (Gemini · Google One) | Login del Gemini CLI: OAuth PKCE con servidor local `127.0.0.1:<puerto>/oauth2callback`, alta en Gemini Code Assist (`cloudcode-pa.googleapis.com/v1internal`, plan Google AI Pro/Ultra) y modelos Gemini 2.5/3.x. **Google lo prohíbe para software de terceros y puede suspender la cuenta**: la app muestra el aviso y exige aceptarlo antes de empezar. |
| Clave de API de Gemini | Gemini Developer API (`generativelanguage.googleapis.com`), la vía permitida; la lista de modelos se descarga de la API. |
| Clave de API de OpenAI / Anthropic | Responses API / Messages API oficiales (con URL base configurable para proxies compatibles). |

Los tokens se cifran con una clave AES-GCM del Android Keystore y se renuevan solos. Los inicios de sesión con suscripción reutilizan los clientes OAuth oficiales de Codex CLI y Claude Code; el proveedor puede limitar ese uso.

En Ajustes se elige modelo (lista descargada del proveedor o id personalizado), nivel de razonamiento, pasos máximos, tokens de salida, herramientas, modo de control, visión, memoria, instrucciones personalizadas, rutinas, tema (color dinámico, negro puro) y endpoints.

## Compilar

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Probar sin cuentas reales: servidor simulado

`tools/mock_server.py` emula la Responses API (OpenAI y Codex), la Messages API de Anthropic, las listas de modelos, los flujos OAuth (Codex PKCE + loopback, código de dispositivo, Claude con código pegado) y el dictado (WebSocket `voice_stream` de Claude, que devuelve una palabra por cada medio segundo de audio, y `/backend-api/transcribe` de Codex, que responde con la duración del WAV recibido). Valida el formato del historial (cada llamada a herramienta con su resultado, identidad de Claude Code en OAuth, `instructions` y `store:false` en Codex) y guarda la última petición en `tools/mock_logs/`.

```bash
python tools/mock_server.py --port 8787
```

En la app: Ajustes › Avanzado › Servidor simulado = `http://10.0.2.2:8787` (emulador). Después inicia sesión con cualquier método y escribe en el chat:

- `/tool NOMBRE {json}` — ejecuta una herramienta y resume el resultado (p. ej. `/tool device_info {}`).
- `/tools [{"name":"launch_app","args":{"app":"Settings"}},{"name":"tap","args":{"text":"Network"}}]` — varias herramientas en secuencia.
- `/parallel [...]` — varias en un mismo turno. `/think tema` — razonamiento en streaming. `/long` — Markdown largo. `/error 429|500|401` — errores para probar reintentos y renovación de tokens.
- `/fill N` — el mock informa N tokens de entrada, así que el siguiente mensaje dispara la compactación (`/fill 250000` con Codex, `/fill 190000` con Claude). `/overflow` — responde «contexto excedido» hasta que el historial empiece por un resumen (prueba la compactación de emergencia). Un mensaje con `sin-nativa` hace fallar la compactación nativa de Codex para probar el resumen genérico. Tras generar un resumen, el mock rechaza la siguiente petición si no empieza por él.

Permisos rápidos en el emulador:

```bash
adb shell settings put secure enabled_accessibility_services com.agentr/com.agentr.device.AgentAccessibilityService
adb shell settings put secure accessibility_enabled 1
adb shell cmd notification allow_listener com.agentr/com.agentr.device.AgentNotificationListener
adb shell appops set com.agentr MANAGE_EXTERNAL_STORAGE allow
```

## Estructura

```
app/src/main/java/com/agentr/
  agent/    bucle del agente, servicio en primer plano, notificaciones, rutinas (WorkManager), prompt del sistema
  auth/     OAuth Codex/Claude, claves de API, almacén cifrado
  llm/      proveedores OpenAI Responses y Anthropic Messages (SSE), catálogo de modelos, endpoints
  tools/    herramientas por categoría + registro
  device/   servicio de accesibilidad, controladores de pantalla, Shizuku/root, OCR, escucha de notificaciones
  core/     modelos, ajustes, repositorios (conversaciones, memoria, rutinas)
  ui/       Compose: inicio, chat, ajustes, onboarding, tema
tools/mock_server.py  servidor simulado para pruebas
```
