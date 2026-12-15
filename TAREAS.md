# Tareas pendientes – Agentr

## 1. Herramientas de archivos (tools/files/FileTools.kt)

- [x] **edit_file** (nueva): sustituir `old_string` -> `new_string` exacto.
  - Falla si no aparece o si aparece más de una vez (salvo `replace_all=true`).
  - Admite varias ediciones en una llamada (`edits: [{old, new, replace_all}]`), atómicas: o todas o ninguna.
  - Devuelve un fragmento con números de línea alrededor de cada cambio.
- [x] **search_files -> modo grep**:
  - Devolver `ruta:línea: texto` (+ `context_lines` opcional).
  - `regex=true`, filtro `glob` (p. ej. `*.kt`) también al buscar contenido.
  - Ignorar por defecto `.git`, `build`, `node_modules`, `.gradle`.
  - Límite por archivo y total; modo `files_only` para el comportamiento actual.
- [x] **read_file**: mostrar números de línea (estilo `cat -n`), opcional `line_numbers=false`.
- [x] **Fallback a Shizuku**: si la app no tiene permiso sobre la ruta (p. ej. /data/local/tmp), hacer la operación vía PrivilegedShell automáticamente (leer/escribir/editar/listar/buscar).
- [x] **Escritura atómica** (edit_file y write_file): escribir a temporal + rename; nunca dejar el original a medias.
- [ ] (Opcional) **apply_patch**: aplicar diffs unificados / formato Codex.

## 2. Ejecución de comandos (tools/shell/ShellTools.kt, device/ShizukuShell.kt)

Problema actual: `run_shell` es síncrono (máx. 300 s y en la práctica la llamada se corta antes ~180 s).
Para tareas largas hay que usar `setsid nohup ... > log &` y luego otro comando con `sleep N; tail log`.

- [x] **run_shell** con `background=true` (o herramienta `shell_start`): lanza el proceso y devuelve un `job_id` al momento.
  - El `Process` de `Shizuku.newProcess` se guarda en un registro en memoria (JobManager) dentro del servicio del agente.
  - stdout/stderr se vuelcan a un buffer circular + archivo de log en la caché de la app.
  - Opcionales: `cwd`, `env`, `name`.
- [x] **shell_output(job_id, wait_seconds?, until_text?, since?, tail_lines?)**:
  - Devuelve solo la salida nueva desde la última lectura (cursor), estado (running / exited N / killed) y duración.
  - `wait_seconds`: esperar hasta que termine o hasta ese tiempo (sustituye a `sleep N; tail`).
  - `until_text`/`until_regex`: volver en cuanto aparezca un texto (p. ej. "BUILD SUCCESSFUL").
  - `filter` (regex) para devolver solo líneas que coincidan.
- [x] **shell_kill(job_id, signal?)**: SIGTERM y, si no muere, SIGKILL al grupo de procesos completo.
- [x] **shell_jobs**: listar trabajos con estado, comando, inicio y tamaño de salida.
- [ ] **shell_input(job_id, text)** (opcional): escribir en stdin para procesos interactivos.
- [x] Mejoras a `run_shell` síncrono:
  - Si se agota el tiempo, NO matar: convertirlo en job de fondo y devolver el `job_id`.
  - Truncado inteligente: cabeza + cola de la salida (los errores suelen estar al final), indicando dónde está el log completo.
  - Incluir duración en el resultado.
- [ ] Limpieza: matar jobs al parar el servicio (o mantenerlos con notificación persistente), borrar logs antiguos.
- [ ] Notificar al agente/usuario cuando termina un job largo (opcional).

## 3. Entorno Alpine (/data/local/tmp/agentr)

- [ ] Compilaciones de prueba con `assembleDebug` para iterar más rápido.
- [ ] Mantener el daemon de Gradle vivo usando los jobs de fondo.

## Notas y prioridades (acordado con Víctor)

Orden de trabajo:
1. Herramientas de archivos (sección 1): edit_file, grep, números de línea, fallback a Shizuku, escritura atómica.
2. Ejecución de comandos (sección 2).

Prioridades dentro de comandos:
- Lo más útil: que `run_shell` síncrono, al agotar el tiempo, pase el proceso a segundo plano y devuelva `job_id` en vez de matarlo.
- Después: `background=true`, `shell_output` (salida nueva desde la última lectura + `wait_seconds` + `until_text` + `filter`), `shell_kill` (al grupo de procesos completo: proot/Gradle crean muchos hijos), `shell_jobs`.
- Truncado cabeza + cola, duración en el resultado.
- Para más adelante: `shell_input` (stdin) y aviso al terminar un job largo.

Limitación a tener en cuenta:
- Los jobs viven dentro del proceso de la app (el `Process` de Shizuku). Si Android mata la app, se pierden.
  Para jobs largos, mantener el servicio en primer plano con notificación persistente (como ya hace AgentService).
- Problema observado: en la práctica la llamada a herramienta se corta a ~180 s aunque `timeout_seconds` admita 300.

## 4. Adjuntar archivos en las respuestas del agente (nueva funcionalidad)

Objetivo: que el agente pueda "entregar" un archivo al usuario y que este lo abra con un toque desde el chat.

- [x] **Herramienta `share_file` / `attach_file`** (ToolCategory.FILES o INTERACTION):
  - Parámetros: `path` (obligatorio), `title` opcional, `mime_type` opcional (si no, se deduce por extensión).
  - Valida que exista y sea legible; si está en una ruta sin permiso de la app (p. ej. /data/local/tmp), copiarlo vía Shizuku a la caché de la app.
  - Devuelve al modelo confirmación (nombre, tamaño, tipo).
- [x] **Modelo de datos**: guardar el adjunto en el mensaje/tool call de la conversación (ruta, nombre, tamaño, MIME) para que persista al reabrir la conversación.
- [x] **UI del chat**: tarjeta de archivo (icono según tipo, nombre, tamaño) bajo la llamada a la herramienta o en la respuesta.
  - Toque: abrir con `Intent.ACTION_VIEW` + URI del FileProvider existente (`${applicationId}.files`) y `FLAG_GRANT_READ_URI_PERMISSION`; si no hay app, ofrecer "Abrir con…" (chooser).
  - Pulsación larga / menú: Compartir (ACTION_SEND), Guardar en Descargas, Copiar ruta.
  - Imágenes: miniatura; Markdown/texto: opción de vista previa dentro de la app (opcional).
- [x] FileProvider: no hizo falta ampliarlo; las copias se guardan en filesDir/shared (ya cubierto).
- [x] Si el archivo original desaparece, la tarjeta lo indica en lugar de fallar.

## 5. Bifurcar conversaciones

- [x] Botón «Bifurcar» junto a «Copiar» en cada respuesta: clona la conversación hasta ese turno (incluidos resultados de herramientas; imágenes y archivos copiados) y abre la copia.

## 6. Lectura en voz alta

- [x] Botón «Leer en voz alta» en cada respuesta (pulsar de nuevo para parar), con el motor de voz del sistema.
- [x] Limpieza de Markdown para la voz (código, tablas, enlaces, listas, énfasis) y troceado por frases (<4000 caracteres).
- [x] Ajustes › Personalización › Lectura en voz alta: voz (las españolas primero), velocidad, lectura automática al terminar.
- [x] Se para al dictar, al enviar o al salir del chat.
- [ ] (Opcional) Motor de OpenAI TTS con clave de API.

## 7. Modo conversación

- [x] Botón de auriculares en el chat: escucha → envía al hacer una pausa → el agente trabaja → lee la respuesta → vuelve a escuchar.
- [x] Transcripción con Claude o Codex si hay sesión (el elegido en Ajustes primero); si no, reconocedor de Android.
- [x] Funciona en segundo plano: servicio en primer plano de tipo micrófono con notificación (Interrumpir / Terminar).
- [x] Se termina con el botón, la notificación, diciendo «terminar/para/basta» o tras 2 rondas sin hablar.
- [x] Mientras está activo, el agente responde breve y sin Markdown (instrucción en el system prompt).
- [ ] Escuchar mientras habla (barge-in por voz) con cancelación de eco.
- [x] En modo conversación, las tareas largas van a segundo plano (instrucción) y, al terminar un trabajo, la app lanza un turno automático para que el agente cuente el resultado (también interrumpe la escucha si aún no has hablado).

## 8. Directorio de trabajo y skills

- [x] set_working_directory: pregunta al usuario; si acepta, AGENTS.md (o CLAUDE.md) y las skills del proyecto (.agents/skills, .claude/skills) entran en el prompt en cada paso.
- [x] Skills globales (filesDir/skills/<nombre>/SKILL.md) en Ajustes › Skills: lista, editar, borrar, crear desde cero.
- [x] skills.sh: búsqueda (/api/search) e instalación (/api/download) desde Ajustes y con las tools search_skills / install_skill.
- [x] Formato Agent Skills (agentskills.io): en el prompt solo nombre + descripción + ruta; el agente lee SKILL.md cuando aplica.
- [ ] AGENTS.md anidados en subcarpetas (ahora solo se avisa al agente de que pueden existir).

## 9. Google (Gemini)

- [x] `GOOGLE_OAUTH`: login del Gemini CLI (PKCE + loopback + `loadCodeAssist`/`onboardUser`), renovación del token y aviso de riesgo obligatorio (Google prohíbe el uso desde terceros).
- [x] `GEMINI_API_KEY`: Gemini Developer API con lista de modelos.
- [x] `GeminiProvider`: streaming, herramientas, imágenes, razonamiento (`thinkingLevel`/`thinkingBudget`) y firmas de pensamiento de Gemini 3.
- [x] Dictado `VoiceEngine.GEMINI` (audio a gemini-2.5-flash por frases) y modo conversación.
- [ ] Probar de extremo a extremo con una cuenta real (login, herramientas con Gemini 3, dictado).
- [ ] Ampliar `tools/mock_server.py` con Gemini.

## Próximas (pendientes de hablar)

- [x] **Lista de tareas del agente (to-do)**: tools para crear la lista, añadir, marcar/desmarcar como completado, borrar elementos y cerrarla. Si existe, se manda siempre al modelo (hechos y pendientes); el prompt le dice que la use cuando le parezca útil; se muestra en el chat como parte de la conversación.
- [ ] **Interfaz web (control remoto del móvil)**: servidor web dentro de la app; desde un navegador de otro equipo se usa Agentr igual que en el móvil.
  - **Solo control remoto**: todo lo procesa el móvil (agente, modelos, herramientas, transcripción, voz). El navegador solo habla con el móvil; nunca llama a APIs de IA ni a otros servicios. Las claves no salen del móvil.
  - **Redes**: escucha en todas las interfaces (wifi de casa, Tailscale, cualquier otra); nada específico de Tailscale.
  - **HTTP y HTTPS** a la vez. HTTPS con certificado autofirmado generado en el móvil (el navegador avisa la primera vez y se acepta a mano). Por HTTP el navegador no deja usar el micrófono: funciona todo menos la voz.
  - **Encendido**: botón en la pantalla principal de la app. Si nadie se conecta en 15 s, se apaga solo. Servicio en primer plano mientras está encendido.
  - **Aprobación en el móvil**: cada navegador nuevo que se conecta provoca un aviso en el móvil («Alguien quiere conectarse desde IP») con Permitir / Rechazar; hasta entonces el navegador ve «Esperando aprobación en el móvil». Sesión por cookie: recargar o reconectar no vuelve a pedir aprobación.
  - **Varias conexiones a la vez**, cada una aprobada por separado. Que dos agentes se pisen en la pantalla se acepta (ya pasa con dos conversaciones en el móvil).
  - **En el móvil**: se ve quién está conectado (IP, desde cuándo) y se puede desconectar a cada uno o apagar el servidor.
  - **Qué se ve en la web**: lo mismo que en la app (lista de conversaciones, chat en directo con herramientas, lista de tareas, sugerencias, preguntas con botones, aprobaciones, ajustes…), con un estilo tipo Claude Code. Web estática servida por la app, sin internet. Web y app comparten el mismo agente: lo que se escribe en una aparece en la otra al momento.
  - **Voz**: dictado y modo conversación desde el navegador. El navegador graba (con su cancelación de eco) y manda el audio PCM al móvil por WebSocket; el móvil transcribe con el mismo motor. La respuesta hablada la genera el móvil frase a frase y el navegador solo la reproduce.
  - **Fases**: 1) servidor, HTTPS, aprobación, conversaciones y chat completo en directo; 2) voz; 3) ajustes y resto de pantallas.
  - Por decidir: cuándo se apaga si se desconecta el último navegador (¿a los pocos minutos?).
- [ ] **Otros proveedores de voz (TTS)**: investigar alternativas al motor de Android, conectándolas en `voice/ReadAloud`. Solo investigación por ahora.
