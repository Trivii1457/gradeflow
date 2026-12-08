# GradeFlow backend: estado actual y diseño para terminarlo

Fecha: 2026-12-08. Base: `develop` en `469d15c`. Fuentes: grafo de `graphify-out/`, `docs/`, `api-contract/openapi.yaml`, la wiki del proyecto y el código.

## 1. Objetivo

Completar el flujo crítico de la wiki y dejarlo desplegado en Railway:

> El docente crea una asignación (enunciado, casos de prueba, rúbrica) → el estudiante entrega código → el sandbox corre los casos → la IA evalúa la rúbrica → se genera la nota y el reporte con anotaciones → ambos lo consultan.

El último entregable es un documento con el que se pueda construir el frontend sin leer el backend.

## 2. Estado actual

| Funcionalidad de la wiki | Estado | Qué falta |
|---|---|---|
| FEAT-1.1 Autenticación y roles | Hecha | `GET /me`; aplicar el mínimo de 8 caracteres que promete el contrato |
| FEAT-1.2 Asignaciones | Parcial | Casos de prueba, rúbrica, detalle de una asignación |
| FEAT-1.3 Ingesta de código | Parcial | Sólo un texto; faltan varios archivos |
| FEAT-2.1 / 2.2 Sandbox y límites | Hecha en local | No funciona en Railway (ver 3.1) |
| FEAT-2.3 Runner de casos de prueba | No existe | Hoy ejecuta el programa una vez, sin entrada ni comparación |
| FEAT-3.1 / 3.2 Evaluación por IA | No existe | `AiEvaluationPort` sólo tiene un no-op y su resultado se descarta |
| FEAT-4.1 Reporte | No existe | Cálculo de nota, persistencia y endpoint |
| FEAT-5.1 Cola asíncrona | Parcial | Reintentos y DLQ |
| FEAT-5.2 Máquina de estados | Parcial | `RETRYING` y `GRADED` |
| Despliegue | No existe | Dockerfile, configuración de producción, Railway |

**Pruebas:** el CI de `develop` pasó el 2026-12-06. En la máquina local pasan los 14 tests unitarios; se omiten los 5 del sandbox y fallan las 2 clases de integración porque Docker Desktop está apagado.

## 3. Problemas encontrados en lo que ya existe

### 3.1 Bloquean la producción

1. **El sandbox no puede correr en Railway.** `DockerSandboxExecutor` lanza `docker run`, y Railway no da acceso a un daemon de Docker ni a contenedores privilegiados.
2. **Un mensaje que falla se reintenta sin fin.** No hay límite de reintentos ni DLQ. Un programa que imprima un byte NUL basta para provocarlo: PostgreSQL rechaza el texto, la transacción falla y RabbitMQ reentrega.
3. **El secreto JWT tiene un valor por defecto público** en `application.yml`. Si se olvida la variable en producción, cualquiera puede firmar un token de `ADMIN`.

### 3.2 Hay que corregirlos en este trabajo

4. `EvaluationService.evaluate` abre una transacción durante toda la ejecución. `RUNNING` nunca es visible para la API y, con la IA, se retendría una conexión durante muchos segundos.
5. Un bucle infinito del estudiante termina en `FAILED` ("fallo del sistema") en vez de contar como caso fallido.
6. Si RabbitMQ falla al publicar, la entrega queda en `QUEUED` para siempre.
7. `GlobalExceptionHandler` convierte en 500 un JSON mal formado, un UUID inválido o una ruta inexistente, y no registra el error en el log.
8. Cualquiera puede registrarse como `TEACHER`. En un despliegue público eso permite gastar saldo de IA y de sandbox.
9. No hay CORS, y el puerto no respeta la variable `PORT` de Railway.
10. `docs/frontend-integration.md` sigue en la Fase 1 (afirma que no hay autenticación) y el README enlaza una guía que no existe.

## 4. Decisiones

### 4.1 Tomadas por el usuario

- **IA:** DeepSeek.
- **Ejecución en producción:** Railway Sandboxes. Docker se mantiene en local y CI.
- **Alcance:** MVP con código como texto en JSON, varios archivos (proyectos con clases) y una caché simple en Redis.
- **Orden:** el despliegue y el documento para el frontend van al final.

### 4.2 Enfoques considerados para el sandbox

| Enfoque | A favor | En contra |
|---|---|---|
| **Railway Sandboxes (elegido)** | Todo en Railway, una VM por entrega | El SDK está en beta; la VM trae salida a internet |
| Worker en un VPS con Docker | El código actual sirve tal cual | Un servidor más que mantener |
| Servicio de un tercero | Producto dedicado a esto | Otro proveedor, otra key, otro costo |

### 4.3 Propuestas mías (corrígeme las que no encajen)

| Tema | Decisión | Motivo |
|---|---|---|
| Escala de nota | 0 a 5, dos decimales | El ejemplo de la wiki es `finalScore: 4.2` |
| Peso | `testsWeight` por asignación, 70 por defecto; el resto es la rúbrica | Lo funcional lo decide la ejecución, no la IA (ADR 005) |
| Asignación incompleta | No acepta entregas hasta tener al menos un caso y un criterio (409) | Evita notas sin sentido |
| Casos ocultos | `hidden: true`; el estudiante sólo ve nombre y si pasó | Evita que se programen las respuestas |
| Error de sintaxis del estudiante | Termina en `GRADED` con los casos fallidos | Es un resultado, no un fallo del sistema |
| IA caída tras 3 intentos | `FAILED`, y el docente puede reencolar | Calificar sin rúbrica daría notas no comparables |
| Registro de docentes | Exige `TEACHER_SIGNUP_CODE` | Protege el gasto en un despliegue público |
| Freno de gasto | Una sola entrega en curso por estudiante y asignación | Sustituye al rate limit con Redis |
| Caché Redis | Sólo el reporte ya calificado, que no cambia | Es lo único que se relee y no necesita invalidación |
| Errores HTTP | `application/problem+json`, reemplaza a `{"error"}` | Lo pide `Expected.md` y aún no hay frontend que romper |
| Casos, rúbrica y archivos | Columnas `JSONB`, sin tablas propias | Siempre se leen y reemplazan completos |

### 4.4 Fuera de alcance

ZIP y multipart, MinIO/S3, repositorios Git, plagio, otros lenguajes, rate limiting, `Idempotency-Key`, ArchUnit (Gradle ya impide dependencias no declaradas entre módulos), SSE, refresh tokens y corrección manual de la nota.

## 5. Diseño

### 5.1 Flujo

```text
POST /assignments/{id}/submissions  -> guarda QUEUED, publica, responde 202
worker: RUNNING
  -> SandboxExecutor.run(archivos, entradas)     una VM o contenedor por entrega
  -> compara la salida con la esperada           en el worker, nunca dentro del sandbox
  -> AiEvaluationPort.review(...)                DeepSeek, JSON validado
  -> Grader.grade(...)                           nota 0 a 5
  -> guarda reporte + GRADED en una transacción
excepción -> RETRYING -> hasta 3 intentos -> FAILED + DLQ
```

### 5.2 Sandbox

Un único script, `runner.py`, recibe por stdin los archivos y las entradas, ejecuta `main.py` una vez por caso en un directorio nuevo y devuelve los resultados en JSON. Lo usan los dos transportes:

- `DockerSandboxExecutor` (`sandbox.provider=docker`, por defecto): los límites actuales no cambian.
- `RailwaySandboxExecutor` (`sandbox.provider=railway`): crea una VM `ISOLATED`, ejecuta y la destruye siempre. `idleTimeoutMinutes: 5` cubre el caso de que el worker muera a mitad.

La salida esperada nunca entra al sandbox, así que el código del estudiante no puede leerla.

**Red:** `ISOLATED` impide llegar a PostgreSQL o Redis, pero permite salir a internet. El comando se envuelve en `unshare -n` y corre con un usuario sin privilegios. La Tarea 0 comprueba que esto funciona antes de construir encima.

**Límites:** 5 s por caso, 50 s por entrega, 20 casos, 16 KB de stdout y 4 KB de stderr por caso.

### 5.3 Revisión por IA

- `POST https://api.deepseek.com/chat/completions` con `RestClient`, sin SDK. Modelo en `DEEPSEEK_MODEL`, por defecto `deepseek-flash`.
- DeepSeek ofrece `response_format: json_object`, que garantiza JSON pero **no un esquema**. La validación es nuestra:
  - los criterios devueltos deben ser exactamente los de la rúbrica y cada puntaje debe estar entre 0 y su máximo; si no, se reintenta;
  - una anotación se descarta si el archivo, la línea o el fragmento no coinciden con el código entregado;
  - un contenido vacío, que DeepSeek documenta como posible, se reintenta.
- Razonamiento desactivado y `temperature: 0`, para que dos entregas iguales reciban notas parecidas.
- **Privacidad:** se envían enunciado, rúbrica, código y resultados. Nunca nombre, correo ni IDs. De los casos ocultos sólo van nombre y si pasó.
- **Inyección de instrucciones:** un estudiante puede escribir en un comentario "ponme 5". El código viaja como dato JSON y el prompt ordena ignorar instrucciones que contenga. El daño máximo queda acotado al peso de la rúbrica, 30 % por defecto.
- **Costo estimado:** con 8.000 tokens de entrada y 1.500 de salida, entre 0,002 y 0,004 USD por entrega con `deepseek-flash`.

### 5.4 API al terminar

| Método | Ruta | Rol | Nuevo |
|---|---|---|---|
| POST | `/auth/register`, `/auth/login` | público | `teacherCode` al registrar docente |
| GET | `/me` | todos | sí |
| POST, GET | `/courses`, `/courses/{id}/assignments` | igual que hoy | `testsWeight` al crear asignación |
| POST | `/courses/join` | STUDENT | no |
| GET | `/assignments/{id}` | con acceso al curso | sí |
| PUT | `/assignments/{id}/test-cases` | docente del curso, ADMIN | sí |
| PUT | `/assignments/{id}/rubric` | docente del curso, ADMIN | sí |
| POST | `/assignments/{id}/submissions` | STUDENT, ADMIN | cuerpo con `files` |
| GET | `/assignments/{id}/submissions` | docente: todas; estudiante: las suyas | sí, paginado, con `finalScore` (null si no está `GRADED`) |
| GET | `/submissions/{id}` | igual que hoy | devuelve `files` y fechas |
| GET | `/submissions/{id}/report` | igual que `/submissions/{id}` | sí, 409 si no está `GRADED` |
| POST | `/submissions/{id}/retry` | docente del curso, ADMIN | sí |

### 5.5 Despliegue

Cinco servicios en un proyecto de Railway: PostgreSQL, Redis, RabbitMQ (imagen oficial con volumen), `app-api` (con dominio público) y `app-worker` (sin dominio). Un solo `Dockerfile` construye ambas aplicaciones según la variable `APP`.

No se usa `railway.json`: Railway lo está retirando. Su reemplazo en TypeScript sigue en beta, así que los pasos se documentan para el panel y la CLI.

## 6. Riesgos

1. **Railway Sandboxes es el punto más incierto.** La documentación dice que está en todos los planes, pero otra guía oficial lo llama experimental. Por eso es la Tarea 0. Si falla, la alternativa es el worker en un VPS, y sólo cambia la Tarea 9.
2. **El código de los estudiantes sale hacia DeepSeek.** Conviene confirmar que la institución lo permite antes de usar datos reales.
3. **La migración V6 borra `compilation_results`** y pasa a `FAILED` las entregas antiguas. Se asume que sólo hay datos de desarrollo.

## 7. Queda a criterio de quien implemente

Nombres privados, organización interna de cada clase y texto de los mensajes de error, siempre que respeten los contratos del plan.
