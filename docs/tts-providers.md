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

## Recomendación inicial

1. Gemini TTS con la clave de Gemini que ya existe: mejor calidad sin cuentas nuevas y con capa gratuita.
2. Mantener el motor de Android como opción por defecto y alternativa sin conexión.
3. Dejar ElevenLabs y el modelo local para más adelante, si hace falta.
