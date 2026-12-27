# Proveedores de voz (TTS)

Estado: investigación, sin decidir. Hoy la única voz es el motor TTS de Android (`voice/ReadAloud`).

## Qué necesita Agentr de un proveedor

- **Latencia baja hasta el primer audio**: el modo conversación lee frase a frase mientras el modelo escribe, así que importa lo que tarda cada frase en empezar a sonar, no el total.
- **Español natural**, con voz de España si es posible.
- **Audio en crudo (PCM)**, para reproducirlo con `AudioTrack` como audio de llamada (`USAGE_VOICE_COMMUNICATION`); si no, la cancelación de eco no lo ve y vuelve el eco.
- **Funcionar con lo que ya hay**: idealmente con las cuentas o claves que ya tiene el usuario.
- **Sirve también a la interfaz web** (docs/web-remote.md): el navegador solo reproduce audio que le manda el móvil. Un proveedor que devuelve PCM encaja directo; con el motor de Android hay que usar `synthesizeToFile`.

## Opciones

| Opción | Calidad | Latencia | Coste | Notas |
|---|---|---|---|---|
| Motor de Android (actual) | Correcta, algo robótica | Muy baja, sin red | Gratis | Funciona sin conexión. Se pueden elegir otras voces o instalar otros motores del sistema. |
| Gemini TTS (`gemini-2.5-flash-preview-tts`) con clave de API | Muy natural, se le puede pedir tono y ritmo | Baja; pensado para asistentes | Por tokens; hay capa gratuita en la API | Ya hay clave de Gemini en la app. Devuelve PCM 24 kHz. Por confirmar si la cuenta de Google (Code Assist) lo permite; probablemente no. |
| OpenAI (`gpt-4o-mini-tts`, `tts-1`) con clave de API | Muy natural | Baja, admite streaming PCM | tts-1: 15 $ por millón de caracteres (≈1 céntimo por minuto) | Según Cartesia (un competidor), OpenAI retira estos modelos el 6 de enero de 2027 y su sustituto es la Realtime API: verificar antes de invertir aquí. La cuenta de ChatGPT (Codex) no da acceso. |
| ElevenLabs Flash v2.5 | Muy natural, muchas voces | ~100 ms (según su documentación), WebSocket con streaming | De pago por uso; el más caro | Necesita cuenta y clave propias. |
| Neural en el móvil (Kokoro-82M o Piper con sherpa-onnx) | Natural, por debajo de las de la nube | Depende del móvil; aceptable en uno potente | Gratis, sin red | Modelos de decenas a cientos de MB: descargarlos aparte, no meterlos en el APK. |

Las cuentas de suscripción (Claude, ChatGPT) no ofrecen una API de voz utilizable para texto arbitrario.

## Cómo encajaría en el código

- `ReadAloud` sigue siendo la única entrada de voz (`speak`, `beginStream`/`say`/`endStream`, `stop`, `speaking`, `voiceBusy`). Por dentro elige un `TtsProvider`:
  - `fun synthesize(text): Flow<ByteArray>` (PCM por trozos) o, para el motor de Android, su propia cola.
  - Una cola de frases: se pide el audio de la frase siguiente mientras suena la actual, para que no haya huecos.
  - Reproducción con `AudioTrack` y los mismos atributos de llamada que hoy, para no perder la cancelación de eco.
- Ajuste en Ajustes › Personalización › Lectura en voz alta: proveedor y voz, con la de Android como alternativa si falla la red.

## Prueba en el móvil (15-dic-2026): voces neurales locales

Probadas con VoxSherpa TTS v4.0 (app libre sobre sherpa-onnx, `com.CodeBySonu.VoxSherpa`, APK de GitHub con sha256 f8680c34…71112), en el OnePlus CPH2653:

| Modelo | Tamaño | Voces en español | Velocidad (≈8 s de audio) | Impresión |
|---|---|---|---|---|
| Piper Coqui-spanish | 71 MB | 1 masculina | < 1 s | Suena bien (Víctor). Muy rápido: válido para leer frase a frase. |
| Kokoro-82M (53 voces, multilingüe) | 337 MB | Dora (mujer), Alex (hombre) | ≈ 5 s | Más natural, pero lento para el modo conversación sin generar por adelantado. |
| Piper Carlfm-low | 20 MB | 1 masculina | — | No probada (calidad baja). |
| Piper es_ES-sharvard-medium | 92 MB (de sherpa-onnx) | 2 (hombre y mujer) | — | VoxSherpa lo importa pero no lo carga. Escuchadas solo las muestras oficiales. |

Otras voces Piper en español convertidas por sherpa-onnx (https://k2-fsa.github.io/sherpa/onnx/tts/all/): es_ES-davefx-medium, es_ES-miro-high, es_AR-daniela-high (mujer, alta calidad), es_MX-ald-medium… Descarga: `https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-<voz>.tar.bz2` (incluye `.onnx`, `tokens.txt` y `espeak-ng-data`). Muestras: `https://k2-fsa.github.io/sherpa/onnx/tts/all/piper/mp3/<locale>/vits-piper-<voz>/<speaker>.mp3`.

Conclusiones:
- Piper es la opción local viable para leer frase a frase: rápido y suena bien. Kokoro solo valdría generando la frase siguiente mientras suena la actual.
- Para integrarlo: la librería de sherpa-onnx para Android (`OfflineTts` con `OfflineTtsVitsModelConfig(model, tokens, dataDir)`; `generateWithConfigAndCallback` da las muestras en float). Los modelos se descargan aparte a `filesDir`, no van en el APK.
- Alternativa sin código: el APK oficial «sherpa-onnx TTS engine» con la voz incluida se registra como motor de Android y `ReadAloud` lo usaría tal cual.

## ¿Y la voz de Claude? (16-dic-2026)

Revisado el binario de Claude Code 2.1.348 (paquete `@anthropic-ai/claude-code-linux-arm64-musl`, cadenas del ejecutable):
- `/api/ws/speech_to_text/voice_stream`: solo entrada de voz (dictado). Ya lo usa `CloudDictation`.
- `/api/ws/voice/webrtc/app/organizations/…/agent_chat`: llamada de voz en tiempo real por WebRTC («voice_call», «voicebox»). La voz es la respuesta de su propio modelo, no lee un texto dado; protocolo interno sin documentar.
- Ningún endpoint de texto a voz ni proveedores (ElevenLabs, Cartesia…).

Los «Claude Code TTS» que circulan son complementos de terceros con la voz del sistema o servicios ajenos.

Decisión de Víctor: las voces locales no le convencen (y gastarían más batería que la nativa).

## Voz de Claude: el «Leer en voz alta» de la app de Claude (16-dic-2026, probado)

Sacado de la app de Android `com.anthropic.claude` (jadx de `classes3/6/7.dex`) y probado contra el servidor con el token OAuth de Claude Code que ya usa el dictado. **Lee texto arbitrario**: no pide id de mensaje ni de conversación.

- **URL**: `wss://api.anthropic.com/api/ws/text_to_speech/text_stream?voice=<voz>`. Cabeceras como el dictado (`Authorization: Bearer …`, `User-Agent: claude-cli/…`, `x-app: cli`). La app también manda `x-organization-uuid`; no hace falta.
- **Voces** (`voice=`): `airy`, `glassy`, `rounded` (mujer, ~200-250 Hz) y `buttery`, `mellow` (hombre, ~100 Hz). Sin parámetro o con un nombre desconocido: una masculina por defecto. `voice_id=` en la URL no hace nada (es el nombre del campo de analítica).
- **Idioma** (`language=es` en la URL; 26-dic-2026, probado): la app 1.261224.19 lo añade con el idioma elegido para la voz. Sin él, el servicio lo deduce de cada texto y falla en los cortos: «15, 27, 348.» dura 2,6-2,8 s sin parámetro, igual que con `en`, y 3,2-3,5 s con `es`. No valida el código (`xx` no da error). **Cambia la voz**: con `es` (y `es-ES`, `es-MX`…) `buttery` y `mellow` pasan de ~100 Hz a ~200 Hz, voz de mujer; con `en` no. Por eso `ClaudeTts` no lo usa para el español.
- **Español sin cambiar de voz** (`reply_opening`, 26-dic-2026, probado): el comienzo de una respuesta en español, dentro de cada `text_chunk`. No se lee; sirve de pista del idioma. Con una frase larga, `buttery` se queda en ~90-115 Hz (su tono en español) en vez de 115-145 Hz (en inglés) incluso en textos como «15, 27, 348.»; con una corta no funciona. Mejor en todos los trozos que solo en el primero. El primer audio tarda ~60 ms más. Medido por tono y duración, no de oído. La app también manda `output_format`, `tts_speed`, `speech_checkpoints`, `resume_token` y `speech_timing`; sin probar.
- **Cliente → servidor** (JSON de texto, discriminador `type`):
  - `{"type":"text_chunk","text":"…"}` (opcional `reply_opening`, ver arriba). Se puede mandar en trozos según llega el texto.
  - `{"type":"set_playback_speed","speed":1.5}` en cualquier momento: el servidor genera el audio más rápido o lento (1,5 → 0,68× de duración; 0,7 → 1,48×).
  - `{ "type": "close_stream" }` cuando no queda texto.
  - `{"type":"KeepAlive"}` (responde `KeepAliveAck`) para conexiones largas, como el dictado.
- **Servidor → cliente**: audio binario PCM16 mono a **16 kHz**, en trozos (~100 ms); `{"type":"SpeechCheckpoint","resume_token":…}` (reanudar); `{"type":"SpeechComplete","audio_sent_ms":N}` al final; `{"type":"SpeechError","error_code":…,"limit":…}` (límites de uso); `{"type":"error","error":{"type":…,"details":{"error_code":…}}}`.
- **Latencia**: primer audio ~0,2-0,3 s tras el primer trozo de texto, y genera más rápido que tiempo real. Con texto en trozos cada 0,7 s el audio va siguiendo al texto: encaja con la lectura frase a frase del modo conversación.
- **Retiene los textos cortos** (26-dic-2026, probado): con «Buena pregunta, lo busco.» y la conexión abierta no manda audio hasta que llega más texto o `close_stream`; tras cerrar, el audio empieza en ~0,2 s. Ni `flush`, ni `Flush`, ni `reply_opening`, ni saltos de línea lo fuerzan. Por eso `ClaudeTts.Session` usa una conexión por mensaje del agente, cerrada en cuanto el mensaje está completo, y reproduce los audios en orden.
- **Tamaño**: ~2 900 caracteres de una vez → 176 s de audio sin errores.
- Sin documentar: Anthropic puede cambiarlo o limitarlo. Una sonda de depuración (`TtsProbeReceiver`, solo build debug) sirvió para probarlo y se ha quitado.

**Siguiente paso propuesto**: proveedor «Claude» en `ReadAloud` (un WebSocket por respuesta, `text_chunk` por frase, `close_stream` al acabar; audio con `AudioTrack` como audio de llamada para no perder la cancelación de eco), con selector de voz y velocidad; el motor de Android como respaldo sin cuenta o sin red. La web lo reutiliza: el móvil manda el PCM al navegador.

## Recomendación inicial

1. Gemini TTS con la clave de Gemini que ya existe: mejor calidad sin cuentas nuevas y con capa gratuita.
2. Mantener el motor de Android como opción por defecto y alternativa sin conexión.
3. Dejar ElevenLabs y el modelo local para más adelante, si hace falta.
