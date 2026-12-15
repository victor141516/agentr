# Interfaz web: control remoto del móvil

Estado: fases 1-3 hechas (servidor, aprobación, chat en directo, voz y ajustes). Sin probar todavía con la voz real del móvil desde un navegador: el mock la simula.

Voz: `WebVoice` (`/ws/voice` recibe PCM y transcribe con `CloudDictation(external = …)`, `?continuous=1` parte en frases con `VoiceInput.endOfPhrase`; `/api/tts` devuelve WAV de `synthesizeToFile` con un motor TTS propio). Ajustes: `WebSettings` (ajustes como secciones de campos tipados, memoria, rutinas y herramientas; las cuentas solo se ven, se conectan en el móvil). Página: `assets/web/extras.js`.

Código: `web/` (`WebRemote` estado, sesiones y apagado; `MiniHttpServer` HTTP/WebSocket propio, sin dependencias; `WebTls` certificado en el Android Keystore; `WebApi` endpoints y eventos; `WebApprovals` aviso Permitir/Rechazar; `WebRemoteService` servicio en primer plano), la página en `assets/web/` y la tarjeta `ui/home/WebRemoteCard`. Puertos: HTTP 8080, HTTPS 8443.

Un servidor web dentro de Agentr para usar la app desde el navegador de otro equipo (ordenador, tablet, otro móvil) igual que en el propio móvil.

## Principio: solo control remoto

- Todo lo procesa el móvil: el agente, las llamadas a los modelos, las herramientas, la transcripción y la voz.
- El navegador solo habla con el móvil. Nunca llama a APIs de IA ni a otros servicios, y las claves y tokens no salen del móvil.
- Si desde la web se pide abrir una app, se abre en el móvil.

## Red y protocolos

- Escucha en todas las interfaces: wifi de casa, Tailscale o cualquier otra red. No hay nada específico de Tailscale.
- **HTTP y HTTPS a la vez**, en dos puertos.
- HTTPS usa un certificado autofirmado que genera el móvil la primera vez y guarda. El navegador avisa de que no es de confianza y se acepta a mano.
- Por HTTP los navegadores no dejan usar el micrófono, porque solo lo permiten en contextos seguros. Por HTTP funciona todo menos la voz, y la web lo explica y ofrece el enlace HTTPS.

## Encendido y apagado

- Se enciende con un botón en la pantalla principal de la app. No está encendido por defecto.
- Mientras está encendido, un servicio en primer plano lo mantiene vivo y su notificación permite apagarlo.
- **Regla de apagado único:** siempre que el servidor esté encendido sin nadie conectado durante más de 15 s, se apaga solo. Vale justo después de encenderlo, si nadie llega a conectarse, y en cualquier momento después, cuando se va el último navegador.
- Cuenta como conectado un navegador aprobado con su conexión en directo (WebSocket) abierta. Un navegador esperando aprobación también mantiene el servidor encendido mientras espera.
- En la pantalla principal se ve el estado: encendido sin nadie (con la cuenta atrás), las direcciones para conectarse (IP de cada red, puertos HTTP y HTTPS) y quién está conectado.

## Acceso y seguridad

- **Aprobación en el móvil:** cada navegador nuevo que se conecta provoca un aviso en el móvil, del tipo «Alguien quiere conectarse desde 192.168.1.23», con Permitir y Rechazar. Mientras tanto, el navegador muestra «Esperando aprobación en el móvil».
- Una vez aprobado, el navegador recibe una cookie de sesión aleatoria y larga. Recargar o reconectarse con esa cookie no vuelve a pedir aprobación mientras el servidor siga encendido.
- Al apagar el servidor, todas las sesiones caducan y la próxima vez hay que aprobar de nuevo.
- Rechazar cierra esa conexión. Varios rechazos seguidos desde la misma IP la bloquean hasta que se apague el servidor.
- **Varias conexiones a la vez**, cada una aprobada por separado. Que dos agentes se pisen en la pantalla se acepta, porque ya pasa con dos conversaciones en el propio móvil.
- En el móvil se ve la lista de conectados (IP, navegador, desde cuándo). Se puede desconectar a cada uno o apagar el servidor.

## Qué se ve en la web

Lo mismo que en la app, con un estilo cercano a Claude Code:

- Lista de conversaciones: crear, abrir, renombrar, fijar y borrar.
- Chat en directo: texto según se escribe, razonamiento, llamadas a herramientas con sus resultados e imágenes, archivos entregados, lista de tareas, sugerencia de respuesta (doble clic para escribirla), preguntas con botones (`ask_user`), aprobaciones, cola de mensajes, parar y adjuntar imágenes.
- Ajustes y resto de pantallas: modelo, cuenta, herramientas, rutinas, memoria, habilidades, instrucciones…

La web y la app comparten el mismo agente y los mismos datos: lo que se escribe en una aparece en la otra al momento.

## Voz

- **Dictado y modo conversación** desde el navegador, solo por HTTPS.
- El navegador graba con `getUserMedia` (con su cancelación de eco) y manda el audio PCM 16 kHz mono al móvil por WebSocket. El móvil lo transcribe con el mismo motor que usa para su micrófono, así que el dictado tiene que aceptar audio de una fuente externa además del micrófono local.
- La respuesta hablada la genera el móvil, frase a frase (`synthesizeToFile` o el proveedor de voz que haya), y la manda como audio al navegador, que solo la reproduce. Como el navegador reproduce y graba a la vez, su propia cancelación de eco quita la voz del agente.
- Interrumpir hablando y la cola de frases funcionan igual que en el móvil.

## Arquitectura

- Servidor HTTP/WebSocket embebido en la app, ligero; hay que vigilar el tamaño de la release (`unzip -l`).
- La web es una aplicación de una página, estática, empaquetada en los assets. No usa CDN ni nada de internet.
- API: REST para leer y cambiar datos; un WebSocket por navegador para lo que va en directo (estado de ejecuciones, eventos de respuesta, conversaciones cambiadas, preguntas y aprobaciones, audio).
- La web se apoya en lo que ya existe (`ConversationRepository`, `AgentManager.runs`, `replyEvents`, `ReplySuggestions`, ajustes), sin duplicar la lógica.

## Fases

1. Servidor HTTP y HTTPS, encendido y apagado, aprobación en el móvil, lista de conversaciones y chat completo en directo.
2. Voz: dictado y modo conversación.
3. Ajustes y el resto de pantallas.
