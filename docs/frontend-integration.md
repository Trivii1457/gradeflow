# GradeFlow: guía de integración para el frontend

Esta guía y [`api-contract/openapi.yaml`](../api-contract/openapi.yaml) bastan para construir el frontend completo sin leer el código del backend. Léela una vez de arriba abajo; después úsala como referencia con el índice.

## Qué hace el producto

GradeFlow califica código Python automáticamente. Un **docente** crea un curso y una asignación con casos de prueba (entrada y salida esperada) y una rúbrica. Un **estudiante** se une al curso con un código, escribe o sube uno o varios archivos `.py` y los entrega. Un worker ejecuta el código en un sandbox contra los casos, una IA evalúa la rúbrica y la API devuelve una **nota de 0 a 5** con un reporte: casos pasados, puntaje por criterio y anotaciones sobre líneas concretas del código.

| Rol | Qué hace | Pantallas |
|---|---|---|
| `TEACHER` | Crea cursos y asignaciones, define casos y rúbrica, ve todas las entregas y reportes completos, reencola entregas atascadas. | Sí |
| `STUDENT` | Se une a cursos, ve asignaciones, entrega archivos, sigue el estado y lee su reporte. | Sí |
| `ADMIN` | Existe en la API (ve y hace todo lo anterior) pero no se puede registrar por la API ni tiene pantallas propias en el MVP. | No |

**Flujo principal:** el docente se registra con el código de docente, crea un curso, comparte su `inviteCode`, crea la asignación y le añade casos y rúbrica. El estudiante se registra, se une con el código, entrega y consulta cada 2 s el estado (`QUEUED` → `RUNNING` → `GRADED`). Cuando está `GRADED` lee el reporte. El docente ve la lista de entregas con su `finalScore` y abre cualquiera. La evaluación es asíncrona: entregar responde enseguida y el resultado llega unos segundos o minutos después.

> Los ejemplos de respuesta de esta guía se capturaron contra una API local; los tokens, contraseñas y códigos son marcadores. Los textos del reporte (comentarios y sugerencias) son de muestra: los reales los escribe la IA.

## Índice

1. [URLs, CORS y cliente TypeScript](#1-urls-cors-y-cliente-typescript)
2. [Sesión](#2-sesión)
3. [Pantallas por rol](#3-pantallas-por-rol)
4. [Estados de una entrega](#4-estados-de-una-entrega)
5. [Polling](#5-polling)
6. [Archivos: reglas, límites y lectura](#6-archivos-reglas-límites-y-lectura)
7. [El reporte](#7-el-reporte)
8. [Errores](#8-errores)
9. [Ejemplo completo](#9-ejemplo-completo)
10. [Lo que el backend no hace](#10-lo-que-el-backend-no-hace)

---

## 1. URLs, CORS y cliente TypeScript

| Entorno | URL base |
|---|---|
| Producción | `https://PENDIENTE-URL-DE-PRODUCCION` (aún sin dominio: sustitúyela aquí y en `servers` de `openapi.yaml`) |
| Local | `http://localhost:8080` |

Guarda la URL base en una variable de entorno del frontend; todos los paths empiezan por `/api/v1`. El cuerpo y las respuestas son JSON UTF-8 (`Content-Type: application/json`). `GET /actuator/health` no pide token y responde `{"status":"UP"}`; úsalo para comprobar que el servidor está arriba.

**CORS.** El servidor solo acepta peticiones de los orígenes listados en su variable `CORS_ALLOWED_ORIGINS` (por defecto `http://localhost:3000`; varios, separados por comas; comparación exacta de esquema, host y puerto, sin barra final y sin comodines). Permite los métodos `GET`, `POST` y `PUT`, y las cabeceras `Authorization` y `Content-Type`. Un origen no permitido recibe un `403` de texto plano sin cabeceras CORS, que el navegador oculta y muestra como *blocked by CORS policy*: no es un error de tu código, el operador debe añadir tu origen (por ejemplo `http://localhost:5173` con Vite, o el dominio del frontend desplegado). No hay cookies: no uses `credentials: 'include'`.

**Cliente TypeScript.** Genera los tipos desde el contrato:

```bash
npx openapi-typescript api-contract/openapi.yaml -o api.d.ts
```

```ts
import type { components } from "./api";
type Report = components["schemas"]["ReportView"];
type Submission = components["schemas"]["SubmissionView"];
type Status = components["schemas"]["SubmissionStatus"]; // "QUEUED" | "RUNNING" | ...
type Problem = components["schemas"]["ErrorResponse"];   // cuerpo de los errores
```

Convenciones de los datos: los ids son UUID; las fechas son instantes ISO 8601 en UTC (`2026-12-08T10:51:57.935326Z`, se leen con `new Date(...)`); los campos opcionales ausentes vienen como `null` salvo que se diga lo contrario (los casos ocultos del reporte de un estudiante omiten los campos, ver sección 7); los campos desconocidos que envíes se ignoran.

---

## 2. Sesión

No hay cookies ni sesión en el servidor: cada petición a `/api/v1/**` lleva `Authorization: Bearer <accessToken>`, salvo las de `/api/v1/auth/**`.

**Registro** — `POST /api/v1/auth/register` → `201`

| Campo | Regla |
|---|---|
| `email` | Correo válido, hasta 320 caracteres, sin espacios al inicio ni al final. Se guarda en minúsculas. |
| `password` | De 8 a 72 caracteres **y como máximo 72 bytes en UTF-8** (ver la nota). |
| `fullName` | Obligatorio, no solo espacios, hasta 255 caracteres. |
| `role` | `STUDENT` o `TEACHER`. `ADMIN` se rechaza con 400. |
| `teacherCode` | Obligatorio solo si `role` es `TEACHER`: el código que el operador entrega a los docentes. Con `STUDENT` se ignora. |

> Nota: con contraseñas de 72 caracteres o menos pero más de 72 bytes (por ejemplo, 40 letras `ñ`) el servidor responde 400 (`Password exceeds 72 bytes`). Limita en el formulario `new TextEncoder().encode(password).length <= 72`.

**Login** — `POST /api/v1/auth/login` con `{ email, password }` → `200`. Mismo cuerpo que el registro. Con correo inexistente o contraseña incorrecta responde 401 `Invalid credentials` (no se distingue cuál falló).

```json
{
  "accessToken": "<TOKEN>",
  "tokenType": "Bearer",
  "expiresIn": 86400000,
  "user": { "id": "dfa89c86-d6cb-46ab-a0ff-c12a86db7755", "email": "docente@example.com", "fullName": "Ana Docente", "role": "TEACHER" }
}
```

**Identidad** — `GET /api/v1/me` → `{ "id", "email", "role" }`. Lee el token, no trae `fullName`. Úsalo al arrancar la app con un token guardado: si responde 401, la sesión terminó.

**Duración.** `expiresIn` está en **milisegundos**: por defecto `86400000`, 24 horas (el operador puede cambiarlo con `JWT_EXPIRATION_MS`). Calcula `expiraEn = Date.now() + expiresIn` al iniciar sesión. **No hay refresh token ni endpoint de logout:** cuando el token vence hay que volver a iniciar sesión, y cerrar sesión es borrar el token del cliente.

**Dónde guardar el token** (decisión del frontend; esta es la recomendación): en `sessionStorage`, con un único módulo que lo lee y arma la cabecera. La API no usa cookies, así que una cookie `httpOnly` no es posible; `sessionStorage` sobrevive a recargar la página y se borra al cerrar la pestaña, lo que limita el daño de un XSS frente a `localStorage`, a cambio de iniciar sesión otra vez en una pestaña nueva.

**Qué hacer ante un 401.** Fuera de `/auth/login`, un 401 significa token ausente, vencido o inválido: borra el token, guarda la ruta actual, lleva al login con el mensaje «Tu sesión terminó» y vuelve a esa ruta al entrar. En `/auth/login` un 401 es «Correo o contraseña incorrectos»: se queda en el formulario. No reintentes automáticamente una petición con 401. Un 403 con el token vigente no es sesión: es falta de permiso (sección 8).

**ADMIN.** Si el login devuelve `role: "ADMIN"`, muestra «Esta cuenta no tiene pantallas en esta versión» y un botón para cerrar sesión.

---

## 3. Pantallas por rol

### 3.0 Mapa de endpoints

| Método y ruta | Quién | Éxito |
|---|---|---|
| `POST /auth/register`, `POST /auth/login` | público | 201, 200 |
| `GET /me` | cualquiera | 200 |
| `POST /courses` | `TEACHER` | 200 |
| `GET /courses` | cualquiera (sus cursos) | 200 |
| `POST /courses/join` | `STUDENT` | 200 |
| `POST /courses/{courseId}/assignments` | docente del curso | 200 |
| `GET /courses/{courseId}/assignments` | docente del curso, estudiante matriculado | 200 |
| `GET /assignments/{assignmentId}` | docente del curso, estudiante matriculado | 200 |
| `PUT /assignments/{assignmentId}/test-cases` | docente del curso | 200 |
| `PUT /assignments/{assignmentId}/rubric` | docente del curso | 200 |
| `POST /assignments/{assignmentId}/submissions` | `STUDENT` matriculado | 202 |
| `GET /assignments/{assignmentId}/submissions?page=&size=` | docente del curso (todas), estudiante (las suyas) | 200 |
| `GET /submissions/{submissionId}` | dueño, docente del curso | 200 |
| `GET /submissions/{submissionId}/report` | dueño, docente del curso | 200 |
| `POST /submissions/{submissionId}/retry` | docente del curso | 202 |

Todos los paths llevan el prefijo `/api/v1`. `ADMIN` puede lo mismo que el docente sobre cualquier curso y además entregar, pero sin pantallas. Un docente de otro curso recibe 403 en todo lo ajeno.

Cada pantalla tiene tres estados que debes pintar: **cargando** (esqueleto o indicador mientras llega la respuesta), **vacío** (lista `[]`, no es un error) y **error** (mensaje de la sección 8 con un botón «Reintentar»; un 401 lleva al login). Las rutas son sugerencias.

### 3.1 Pantallas comunes

**Registro** (`/registro`)
- Campos: correo, contraseña, nombre completo, rol (`STUDENT`/`TEACHER`) y, solo si elige `TEACHER`, «código de docente» (se lo da quien administra el servicio).
- Llamada: `POST /auth/register`. Al éxito guarda el token y entra a la pantalla de inicio de su rol.
- Errores: 400 (`campo: mensaje`; el `campo` es el nombre de la propiedad, úsalo para marcar el input), 403 `Invalid teacher signup code` («El código de docente no es correcto»), 409 `Email already registered`.

**Login** (`/login`): `POST /auth/login`; luego redirige según `user.role`: docente a `/docente/cursos`, estudiante a `/estudiante/cursos`.

### 3.2 Docente

**D1. Mis cursos** (`/docente/cursos`)
- Llamadas: `GET /courses` al cargar. «Crear curso»: `POST /courses` con `{ name, description }`; al éxito añade el curso a la lista.
- Campos: `name`, `description`, `inviteCode` (con botón «Copiar»: es lo que los estudiantes necesitan), `createdAt`.
- Vacío: «Aún no tienes cursos» y el botón de crear. Errores: 400 si el nombre está vacío; el nombre admite hasta 255 caracteres.

**D2. Curso y sus asignaciones** (`/docente/cursos/:courseId`)
- Llamadas: `GET /courses/{courseId}/assignments`. El curso (nombre, código) ya está en la lista de D1: no hay `GET /courses/{id}`, así que pásalo por estado de la ruta o vuelve a leer `GET /courses`. «Crear asignación»: `POST /courses/{courseId}/assignments`; al éxito lleva a D3.
- Formulario: `title` (obligatorio, hasta 255 caracteres), `description` (el enunciado, texto plano), `dueDate` (opcional; envía un instante ISO 8601 con zona, por ejemplo `new Date(valor).toISOString()`), `testsWeight` (0 a 100, por defecto 70: el porcentaje de la nota que aportan las pruebas; el resto lo aporta la rúbrica). **Después de crearla no se puede cambiar ninguno de estos campos**: avísalo en el formulario.
- Lista: `title`, `dueDate`, `testsWeight`, `ready`. Si `ready` es `false`, etiqueta «Falta configurar» (no acepta entregas).
- Vacío: «Este curso no tiene asignaciones». Errores: 403/404 si el curso no es tuyo o no existe.

**D3. Configurar una asignación** (`/docente/asignaciones/:assignmentId`)
- Llamadas: `GET /assignments/{id}` al cargar (trae `testCases` y `rubric` completos para el docente). «Guardar casos»: `PUT /assignments/{id}/test-cases` con el arreglo **completo**. «Guardar rúbrica»: `PUT /assignments/{id}/rubric` con el arreglo **completo**. Ambos devuelven el detalle actualizado: reemplaza el estado local con él.
- Casos: `name` (único, hasta 255 bytes), `stdin`, `expectedOutput` (hasta 16384 bytes cada uno), `hidden` (el estudiante solo verá nombre y si pasó). Máximo 20. La comparación ignora espacios al final de cada línea, el `\r` y las líneas vacías finales; los espacios y líneas internas o iniciales sí cuentan.
- Rúbrica: `name` (único sin distinguir mayúsculas), `description` (hasta 16384 bytes) y `maxScore` (**entero** ≥ 1; un decimal da 400). Máximo 10. La IA puntúa cada criterio de 0 a su `maxScore`.
- Indica `ready`: la asignación acepta entregas cuando tiene al menos un caso **y** un criterio. Cambiar casos o rúbrica no recalcula entregas ya evaluadas.
- Vacío: dos listas vacías con «Añade al menos un caso y un criterio». Errores: 400 con el mensaje de la sección 8 (nombre repetido, demasiados elementos, texto demasiado largo).
- Enlace a D4.

**D4. Entregas de la asignación** (`/docente/asignaciones/:assignmentId/entregas`)
- Llamada: `GET /assignments/{id}/submissions?page=0&size=20` (más recientes primero; `size` de 1 a 100). Respuesta: `{ items, page, size, total }`; `total` cuenta todas las entregas, no solo la página. Pagina con `page` desde 0 y `total`; una página fuera de rango devuelve `items: []`.
- Cada fila: `studentName`, `status`, `finalScore` (**`null` hasta que está `GRADED`**; muéstralo con dos decimales, «—» si es `null`), `createdAt`, `updatedAt`. Un estudiante puede tener varias filas.
- **Botón «Reencolar»** (`POST /submissions/{id}/retry` → 202 con `{ submissionId, status: "QUEUED" }`; vuelve a hacer polling de esa fila):
  - `FAILED`: siempre.
  - `RUNNING` o `RETRYING`: solo si `updatedAt` tiene más de 15 minutos (entrega atascada, por ejemplo un worker caído). Antes de eso el servidor responde 409.
  - `QUEUED`: el servidor la acepta de inmediato (recupera un mensaje perdido); muéstralo igual que los anteriores, tras 15 minutos sin cambios, para no duplicar trabajo en una cola normal.
  - `GRADED`: nunca (409).
- Errores del reencolado: 409 `The student already has a newer submission in progress…` («El estudiante ya envió otra entrega; espera a que termine»), 409 `Only failed, queued or stalled…` (la entrega cambió: recarga la fila), 503 (cola caída: «inténtalo en un momento»; la entrega queda `FAILED` y se puede reencolar).
- Si hay filas en curso, refresca la página cada 5–10 s o con un botón. Vacío: «Todavía no hay entregas».

**D5. Detalle de una entrega** (`/docente/entregas/:submissionId`)
- Llamadas en orden: `GET /submissions/{id}` (estado y `files`); si `status` es `GRADED`, `GET /submissions/{id}/report`. Si está en curso, haz polling (sección 5). Si es `FAILED`, muestra el botón de reencolar.
- Muestra el reporte completo (sección 7): el docente ve los casos ocultos con su entrada, salida esperada y salida real.

### 3.3 Estudiante

**E1. Mis cursos** (`/estudiante/cursos`)
- Llamadas: `GET /courses` (solo aquellos en los que está matriculado). «Unirme a un curso»: `POST /courses/join` con `{ inviteCode }`; al éxito recarga `GET /courses`.
- El código se acepta en minúsculas y con espacios alrededor; el servidor lo normaliza.
- Vacío: «Aún no estás en ningún curso. Pide el código a tu docente.» Errores: 404 `Course not found` («No existe un curso con ese código»), 409 `Student is already enrolled` («Ya estás en este curso»; trátalo como éxito suave y recarga la lista), 400 si va vacío.

**E2. Asignaciones de un curso** (`/estudiante/cursos/:courseId`)
- Llamada: `GET /courses/{courseId}/assignments`. Campos: `title`, `dueDate`, `ready`.
- Si `ready` es `false`: «Aún no disponible» y sin enlace a entregar. Si `dueDate` ya pasó: «Plazo vencido» (el servidor decide: responde 422 al entregar fuera de plazo; tu reloj solo sirve para avisar antes).
- Vacío: «Este curso no tiene asignaciones todavía».

**E3. Asignación y editor** (`/estudiante/asignaciones/:assignmentId`)
- Llamadas en orden: (1) `GET /assignments/{id}` (enunciado, casos visibles, rúbrica, `testsWeight`, `dueDate`). (2) `GET /assignments/{id}/submissions?size=20` para saber si hay una entrega en curso y listar «Mis entregas». (3) Al pulsar «Enviar»: `POST /assignments/{id}/submissions` con `{ files: [{ path, content }] }` → 202 `{ submissionId, status: "QUEUED" }`; guarda el `submissionId` y navega a E4.
- El estudiante recibe solo los casos con `hidden: false`; **no se le dice cuántos ocultos hay**. Avisa «Tu código también se prueba con casos que no se muestran».
- Editor: varios archivos con nombre editable, botón «Añadir archivo», «Eliminar» y carga de archivos desde el disco (sección 6). `main.py` es obligatorio y es el punto de entrada: el programa lee `stdin` y escribe a `stdout`. Valida con `validateFiles` (sección 6) y deshabilita «Enviar» mientras haya errores, mostrándolos junto al archivo.
- **Una entrega en curso por asignación** (sección 4): si la lista tiene una entrega `QUEUED`, `RUNNING` o `RETRYING`, deshabilita «Enviar», muestra «Tienes una entrega en evaluación» con enlace a E4. Tras `GRADED` o `FAILED` puede enviar otra vez; deja el contenido del editor intacto. Para precargar el editor con la última entrega: `GET /submissions/{id}` y usa `files`.
- Errores al enviar: 400 (mensajes de la sección 8, normalmente ya evitados por `validateFiles`), 409 (ver sección 4), 422 `Assignment submission deadline has passed`, 503 (la cola no responde: la entrega queda `FAILED` y puede enviar de nuevo).
- Vacío de «Mis entregas»: «Aún no has entregado».

**E4. Estado de la entrega** (`/estudiante/entregas/:submissionId`)
- Llamadas: `GET /submissions/{id}` con polling (sección 5) hasta un estado final; si es `GRADED`, `GET /submissions/{id}/report` y muestra E5. Texto por estado en la sección 4.
- `FAILED`: muestra «No pudimos evaluar esta entrega. No es un error de tu código.» y un botón «Enviar de nuevo» que lleva al editor (ya se puede, `FAILED` no bloquea). El docente también puede reencolarla.
- Un 404 o 403 aquí es un enlace ajeno o vencido: «No encontramos esa entrega» y vuelve a E3.

**E5. Reporte** (misma pantalla que E4 al terminar, o `/estudiante/entregas/:submissionId/reporte`): `GET /submissions/{id}/report` (200 solo si `GRADED`). Contenido y reglas en la sección 7. Un 409 aquí significa que la entrega no está `GRADED`: vuelve a leer `GET /submissions/{id}` y actúa según su `status`.

---

## 4. Estados de una entrega

```text
QUEUED ──> RUNNING ──> GRADED
              │  ^
              v  │  nuevo intento (hasta 3)
           RETRYING ──> FAILED ──(el docente reencola)──> QUEUED
```

El worker reintenta una evaluación que falla hasta 3 veces (esperas de 5 s y 20 s) antes de dejarla `FAILED`.

| Estado | ¿Final? | Texto sugerido al estudiante | Qué puede hacer |
|---|---|---|---|
| `QUEUED` | no | «En cola. Tu entrega espera su turno.» | Esperar. |
| `RUNNING` | no | «Evaluando. Estamos ejecutando tu código y revisándolo.» | Esperar. |
| `RETRYING` | no | «Tuvimos un problema y lo estamos intentando de nuevo. No necesitas hacer nada.» | Esperar. |
| `GRADED` | sí | «Evaluada. Tu nota es 3.53 / 5.» | Ver el reporte; entregar otra vez. |
| `FAILED` | sí | «No pudimos evaluar esta entrega. No es un error de tu código.» | Enviar de nuevo; el docente puede reencolar. |

Para el docente: `FAILED` es «La evaluación falló» con el botón «Reencolar»; las demás igual que arriba.

**Una entrega en curso por asignación.** Un estudiante solo puede tener una entrega `QUEUED`, `RUNNING` o `RETRYING` por asignación. Mientras exista, `POST …/submissions` responde `409 You already have a submission in progress for this assignment`. Cuando la anterior llega a `GRADED` o `FAILED` puede enviar otra. Qué hace la interfaz:

- **Prevenir:** deshabilita «Enviar» si la lista de entregas del estudiante tiene una en curso, y al enviar con éxito navega a E4 en lugar de dejar el botón activo.
- **Si llega un 409 igualmente** (dos pestañas, doble clic, otro dispositivo): no es un error de datos. No borres lo que escribió. Vuelve a leer `GET /assignments/{id}/submissions?size=20` y la asignación: si hay una entrega en curso, muestra «Ya tienes una entrega en evaluación» y enlaza a su estado; si no la hay, el 409 es que `ready` es `false` («Esta tarea todavía no está lista para recibir entregas»). Así decides por el estado de los datos y no por el texto en inglés.
- El docente que reencola una entrega vieja mientras el estudiante tiene otra en curso recibe 409 (sección 3.2, D4).

**`FAILED` nunca es culpa del estudiante.** Un error de sintaxis, una excepción, un bucle infinito o una salida incorrecta terminan en `GRADED` con casos que no pasan (`timedOut: true` en un bucle infinito). `FAILED` significa que falló la infraestructura: el sandbox, la IA tras 3 intentos, la cola (503 al entregar) o una asignación que perdió sus casos. No uses lenguaje que culpe al estudiante y no le pidas «corregir su código» por un `FAILED`.

---

## 5. Polling

No hay WebSockets ni SSE. Para una entrega recién enviada, o cualquier entrega en curso, consulta `GET /api/v1/submissions/{id}`:

- cada **2 s durante los primeros 30 s**, después cada **5 s**;
- hasta un estado final (`GRADED` o `FAILED`) o hasta **5 minutos**;
- al agotar los 5 minutos, deja de consultar y muestra «La evaluación tarda más de lo normal. Vuelve en unos minutos.» con un botón «Consultar de nuevo»; la entrega puede seguir en curso.

Detalles: detén el polling al salir de la pantalla; guarda el `submissionId` (por ejemplo en la URL) para retomar tras recargar; si el estado no cambió, no vuelvas a pintar; un 401 durante el polling es sesión vencida (sección 2); un error de red o 5xx aislado no cancela el polling: reintenta en el siguiente ciclo y avisa tras 3 fallos seguidos. En una pestaña oculta puedes espaciar a 10 s. Al llegar `GRADED`, pide el reporte una sola vez: no cambia.

La función `waitForFinal` del [ejemplo completo](#9-ejemplo-completo) implementa esta política.

---

## 6. Archivos: reglas, límites y lectura

Una entrega es `{ "files": [ { "path": "main.py", "content": "…" }, … ] }`: texto plano, sin ZIP ni multipart.

| Límite | Valor |
|---|---|
| Archivos por entrega | 1 a **20** |
| Tamaño total de los contenidos | **262144 bytes** (256 KB), contados en UTF-8 (una `é` ocupa 2) |
| Longitud de la ruta | hasta **200** caracteres |
| Ruta válida | `^[A-Za-z_]\w*(/[A-Za-z_]\w*)*\.py$` (solo ASCII: letras, dígitos y `_`; cada carpeta y el archivo empiezan por letra o `_`; extensión `.py` en minúscula; sin `..`, sin `/` inicial, sin `\`, sin espacios) |
| Archivo obligatorio | `main.py` en la raíz, con algo más que espacios |
| Rutas repetidas | no se permiten |
| Contenido | sin carácter NUL (`\u0000`) ni caracteres UTF-16 sin pareja; los emojis válidos sí |
| Casos de prueba por asignación | máximo **20**; `stdin` y `expectedOutput` hasta **16384 bytes** cada uno; nombre hasta 255 bytes |
| Criterios de rúbrica | máximo **10**; `description` hasta 16384 bytes; nombre hasta 255 bytes; `maxScore` entero ≥ 1 |
| Tiempo de ejecución | 5 s por caso, 50 s por entrega (un caso que se pasa tiene `timedOut: true`) |
| Salida capturada por caso | 16 KB de `stdout` y 4 KB de `stderr`; lo que exceda se recorta |
| Textos de cursos y asignaciones | nombre del curso, título y nombre completo hasta **255 caracteres** (más de eso da 400) |
| Paginación de entregas | `size` de 1 a 100, por defecto 20 |

Los paquetes funcionan: `modelos/cuenta.py` se importa como `from modelos.cuenta import Cuenta`. Python 3 moderno no exige `__init__.py`, pero se puede entregar (`modelos/__init__.py`, vacío es válido).

### Validar antes de enviar

Esta función aplica las mismas reglas que el backend y devuelve una lista de textos (vacía = se puede enviar). Se probó con los casos de las pruebas del backend y contra la API real: mismo veredicto en los 34 casos.

```js
// Mismas reglas que el backend (SubmissionService). Devuelve una lista de textos; vacía significa "se puede enviar".
const LIMITS = { maxFiles: 20, maxTotalBytes: 262144, maxPathLength: 200 };
const PATH_RE = /^[A-Za-z_]\w*(\/[A-Za-z_]\w*)*\.py$/; // la misma expresión que usa el backend

function validateFiles(files) {
  const errors = [];
  if (!Array.isArray(files) || files.length < 1 || files.length > LIMITS.maxFiles) {
    return [`Entrega entre 1 y ${LIMITS.maxFiles} archivos.`];
  }
  const seen = new Set();
  let totalBytes = 0;
  for (const { path, content } of files) {
    if (typeof path !== 'string' || path.length > LIMITS.maxPathLength || !PATH_RE.test(path)) {
      errors.push(`Ruta no válida: "${path}". Usa letras, números y _, sin empezar por número, con carpetas separadas por / y extensión .py.`);
      continue;
    }
    if (seen.has(path)) errors.push(`Ruta repetida: ${path}.`);
    seen.add(path);
    if (typeof content !== 'string') { errors.push(`${path} no tiene contenido.`); continue; }
    if (content.includes('\u0000') || /[\uD800-\uDFFF]/u.test(content)) { // con /u, solo casa un sustituto sin pareja
      errors.push(`${path} contiene un carácter NUL o un carácter UTF-16 inválido.`);
    }
    totalBytes += new TextEncoder().encode(content).length;
  }
  if (totalBytes > LIMITS.maxTotalBytes) {
    errors.push(`Los archivos pesan ${totalBytes} bytes; el máximo es ${LIMITS.maxTotalBytes} (256 KB) en total.`);
  }
  const main = files.find((f) => f.path === 'main.py');
  if (!main || typeof main.content !== 'string' || main.content.trim() === '') {
    errors.push('Falta main.py, o está vacío.');
  }
  return errors;
}
```

### Leer varios `.py` del disco

```html
<input type="file" id="py" accept=".py" multiple>
<!-- Para subir una carpeta con subcarpetas (paquetes), usa webkitdirectory en lugar de multiple -->
```

```js
// Devuelve los archivos listos para validateFiles y los que se omitieron.
async function readPyFiles(fileList) {
  const files = [];
  const skipped = [];
  for (const f of fileList) {
    // Con webkitdirectory la ruta trae la carpeta elegida delante ("proyecto/utils/db.py"): se quita.
    const path = f.webkitRelativePath ? f.webkitRelativePath.split('/').slice(1).join('/') : f.name;
    if (!path.endsWith('.py') || path.split('/').includes('__pycache__')) { skipped.push(path); continue; }
    files.push({ path, content: await f.text() }); // text() decodifica como UTF-8
  }
  return { files, skipped };
}

document.querySelector('#py').addEventListener('change', async (e) => {
  const { files, skipped } = await readPyFiles(e.target.files);
  const errors = validateFiles(files);
  // muestra `errors` y `skipped` ("Se omitieron: …"), y carga `files` en el editor
});
```

Con `multiple` solo llegan nombres sueltos (sin carpetas): un archivo que el código importa desde un paquete debe renombrarse en el editor a `paquete/archivo.py`. Los archivos que no son UTF-8 se decodifican con el carácter de reemplazo U+FFFD: avisa si `content.includes('\uFFFD')`.

---

## 7. El reporte

`GET /api/v1/submissions/{id}/report` responde 200 solo si la entrega está `GRADED`. Un reporte no cambia una vez generado: guárdalo en el cliente. En `tests.cases` van primero los casos visibles y después los ocultos.

```json
{
  "submissionId": "58f3ac04-5e9d-45fc-9bf8-5106229b17f8",
  "status": "GRADED",
  "finalScore": 3.53,
  "tests": {
    "passed": 2, "total": 3,
    "cases": [
      { "name": "suma basica", "hidden": false, "passed": true, "timedOut": false, "exitCode": 0,
        "stdin": "2\n3\n", "expectedOutput": "5\n", "stdout": "5\n", "stderr": "", "durationMs": 41 },
      { "name": "numeros grandes", "hidden": true, "passed": false }
    ]
  },
  "rubric": [
    { "criterion": "Legibilidad", "score": 2.5, "max": 3, "comment": "El codigo es corto y claro; separar la suma en utils.py ayuda." }
  ],
  "annotations": [
    { "file": "utils.py", "line": 2, "category": "LOGIC_ERROR", "snippet": "return (a + b) & 0x7FFFFFFF",
      "suggestion": "La mascara de 31 bits recorta resultados grandes; Python no desborda enteros, asi que no la necesitas." }
  ],
  "model": "deepseek-flash"
}
```

(Arriba, el reporte de un **estudiante**: el segundo caso es oculto. Un docente recibe el mismo caso con todos sus campos.)

**Nota.** `finalScore` va de 0 a 5 con dos decimales: `5 × (testsWeight/100 × pasados/total + (1 − testsWeight/100) × Σ puntajes / Σ máximos)`. Muéstralo como `finalScore.toFixed(2)` sobre 5, y `tests.passed`/`tests.total` y cada `score`/`max` de la rúbrica como apoyo (`score` puede tener decimales).

**Dos formas de caso.**
- Caso **visible** (o cualquiera, si lo lee un docente): `name`, `hidden`, `passed`, `timedOut`, `exitCode`, `stdin`, `expectedOutput`, `stdout`, `stderr`, `durationMs`. Un caso pasa si el programa terminó con `exitCode` 0 sin pasarse del tiempo y su salida coincide con la esperada (ignorando espacios al final de cada línea y líneas vacías finales).
- Caso **oculto visto por un estudiante**: solo `name`, `hidden: true` y `passed`. Los demás campos **no vienen**, no son `null`: comprueba `c.stdin === undefined` o `c.hidden` antes de leerlos. Muéstralo como «Caso oculto: pasó / falló», sin detalles. El estudiante tampoco ve en la asignación cuántos ocultos hay, así que `tests.total` puede ser mayor que los casos listados.

**Anotaciones sobre el código.** Cada anotación apunta a una línea de un archivo **entregado**: `file` es una de las claves de `files` en `GET /submissions/{id}` (esa llamada devuelve el contenido exacto que se evaluó; el reporte no lo repite) y `line` cuenta **desde 1**: la línea `n` es `contenido.split('\n')[n - 1]`. `snippet` es el texto de esa línea y `suggestion` la sugerencia, en español. Dibuja los archivos con números de línea desde 1, agrupa las anotaciones por `file` y marca cada `line`. El backend descarta antes de guardar las anotaciones cuyo archivo, línea o texto no coincidan, así que no deberías encontrar ninguna sin línea; si ocurre, muéstrala en una lista general. Hay hasta 10 por entrega.

**Categorías** (lista cerrada): `PERFORMANCE` «Rendimiento», `STYLE` «Estilo», `LOGIC_ERROR` «Error de lógica», `SECURITY` «Seguridad». Si llegara otra, muestra el valor tal cual con un estilo neutro. La rúbrica trae un registro por criterio con su `criterion`, `score`, `max` y `comment` (en español).

**Nada del reporte se inserta como HTML.** `stdout`, `stderr`, `stdin`, `expectedOutput`, `snippet`, `comment`, `suggestion` y el contenido de los archivos son texto de estudiantes o de una IA, y pueden contener `<script>` u otro marcado. Asígnalos como texto: `elemento.textContent = valor` o la interpolación por defecto de tu framework (`{valor}` en React, `{{ valor }}` en Vue y Angular); nunca `innerHTML`, `dangerouslySetInnerHTML`, `v-html` ni `[innerHTML]`, y no los pases por un renderizador de Markdown. Para conservar saltos de línea y espacios usa `<pre>` o `white-space: pre-wrap`. Un `stdout` puede ser largo (hasta 16 KB): ponlo en un contenedor con scroll.

---

## 8. Errores

Todo error trae `Content-Type: application/problem+json`:

```json
{ "type": "about:blank", "title": "Conflict", "status": 409,
  "detail": "You already have a submission in progress for this assignment",
  "instance": "/api/v1/assignments/bec9e5bb-df2b-4167-b7a8-96e0543df100/submissions" }
```

Los 401 y 403 que genera la capa de seguridad solo traen `status` y `detail`: `{"status":401,"detail":"Authentication required"}`. Un error de un proxy o de la plataforma (502, 503 o 504 delante de la API) puede llegar como HTML o texto: no hagas `res.json()` a ciegas. Una petición que ni llega (sin red, servidor caído, CORS) lanza `TypeError` en `fetch`.

**Los `detail` están en inglés y son una pista para ti, no un texto de interfaz.** Decide el comportamiento por el código de estado y por el estado de los datos; muestra al usuario un texto propio en español. Los `detail` son estables y puedes usarlos como clave de un diccionario de traducción (como hace `TEXTOS` en el [ejemplo](#9-ejemplo-completo)), con un mensaje por código de estado para los no conocidos. Los de validación de campos tienen la forma `campo: mensaje` (varios, separados por `; `): úsalos para marcar el input por su `campo`, no los muestres tal cual.

### Por código de estado

| Código | Significado | Qué hace la interfaz |
|---|---|---|
| 400 | Dato inválido, cuerpo ilegible o UUID mal formado | Marca el campo o muestra «Revisa los datos». Un 400 por UUID o JSON indica un bug del frontend. |
| 401 | Sin token, vencido o inválido (en `/auth/login`: credenciales incorrectas) | Sección 2. |
| 403 | Sin permiso, o código de docente incorrecto | «No tienes permiso para hacer esto». No es sesión vencida. |
| 404 | No existe ese curso, asignación, entrega o reporte | «No encontramos lo que buscas» y volver a la lista. |
| 405 / 415 | Método o `Content-Type` no admitido | Bug del frontend: envía `application/json`. |
| 409 | Conflicto de estado | Según el endpoint (tabla siguiente). |
| 422 | Entrega fuera de plazo | «El plazo de esta tarea terminó». |
| 500 | Error del servidor (`Internal server error`) | «Algo salió mal. Inténtalo de nuevo.» |
| 503 | La cola de evaluación no responde | «El servicio está ocupado. Inténtalo en un momento.» |
| (0) | Sin respuesta | «Sin conexión con el servidor.» |

### Por endpoint

| Endpoint | Estados posibles |
|---|---|
| `POST /auth/register` | 201; 400 (campos, rol desconocido, `ADMIN registration is not allowed`); 403 código de docente; 409 correo repetido |
| `POST /auth/login` | 200; 400; 401 |
| `GET /me` | 200; 401 |
| `POST /courses` | 200; 400; 401; 403 (no es docente) |
| `GET /courses` | 200 (puede ser `[]`); 401 |
| `POST /courses/join` | 200; 400; 401; 403 (no es estudiante); 404 código desconocido; 409 ya matriculado |
| `POST /courses/{id}/assignments` | 200; 400; 401; 403 (no es docente de ese curso); 404 |
| `GET /courses/{id}/assignments` | 200; 401; 403 (no pertenece al curso); 404 |
| `GET /assignments/{id}` | 200; 401; 403; 404 |
| `PUT /assignments/{id}/test-cases`, `…/rubric` | 200; 400; 401; 403; 404 |
| `POST /assignments/{id}/submissions` | 202; 400; 401; 403 (docente, o estudiante no matriculado); 404; 409 (en curso, o asignación sin configurar); 422 plazo; 503 cola |
| `GET /assignments/{id}/submissions` | 200 (puede traer `items: []`); 400 (`page`/`size`); 401; 403; 404 |
| `GET /submissions/{id}` | 200; 401; 403 (no es tuya, o de otro curso); 404 |
| `GET /submissions/{id}/report` | 200; 401; 403; 404; 409 (aún no calificada, o `FAILED`: lee `GET /submissions/{id}` para distinguir) |
| `POST /submissions/{id}/retry` | 202; 401; 403 (estudiante, o docente de otro curso); 404; 409; 503 |

### Textos `detail` reales y su texto propio

Todos están en inglés. Los de la columna «Texto sugerido» reemplazan al `detail`; los que no tienen una fila usan el mensaje por código de la tabla anterior.

| `detail` (inglés) | Cuándo | Texto sugerido |
|---|---|---|
| `Invalid credentials` | login | «Correo o contraseña incorrectos.» |
| `Email already registered` | registro | «Ese correo ya tiene una cuenta.» |
| `Invalid teacher signup code` | registro de docente | «El código de docente no es correcto.» |
| `ADMIN registration is not allowed` | registro | No debería ocurrir: no ofrezcas ese rol. |
| `password: size must be between 8 and 72` | registro | «La contraseña debe tener entre 8 y 72 caracteres.» |
| `Password exceeds 72 bytes` | registro | «La contraseña es demasiado larga.» |
| `fullName: size must be between 0 and 255`, `name: …`, `title: …` | formularios | «Máximo 255 caracteres.» |
| `email: must be a well-formed email address` | registro, login | «Escribe un correo válido.» |
| `fullName: must not be blank`, `name: …`, `title: …` | formularios | «Este campo es obligatorio.» |
| `Authentication required` | 401 | «Tu sesión terminó. Inicia sesión otra vez.» |
| `Insufficient permissions` | rol incorrecto | «Tu rol no permite esta acción.» |
| `You do not have access to this course` / `…assignment` / `…submission` | 403 | «No tienes acceso a esto.» |
| `Only the course teacher or an admin may manage assignments` | 403 | «Solo el docente del curso puede hacer esto.» |
| `Only students or admins may submit code` | 403 | «Solo los estudiantes entregan código.» |
| `Course not found` | 404 | «No existe ese curso» (al unirse: «No existe un curso con ese código»). |
| `Assignment not found`, `Submission not found`, `Report not found` | 404 | «No encontramos esa asignación / entrega / ese reporte.» |
| `Student is already enrolled` | unirse | «Ya estás matriculado en este curso.» |
| `testsWeight must be between 0 and 100` | crear asignación | «El peso de las pruebas va de 0 a 100.» |
| `Unsupported language: X` | crear asignación | No debería ocurrir: solo existe `PYTHON`. |
| `Test case names must be non-blank and unique` | guardar casos | «Cada caso necesita un nombre distinto.» |
| `At most 20 test cases are allowed` | guardar casos | «Máximo 20 casos de prueba.» |
| `At most 10 criteria are allowed` | guardar rúbrica | «Máximo 10 criterios.» |
| `Criterion names must be non-blank and unique` | guardar rúbrica | «Cada criterio necesita un nombre distinto.» |
| `Criterion maxScore must be positive` | guardar rúbrica | «El puntaje máximo debe ser un entero mayor que 0.» |
| `stdin exceeds 16384 bytes`, `expectedOutput exceeds 16384 bytes`, `Criterion description exceeds 16384 bytes` | guardar | «Ese texto es demasiado largo (máximo 16 KB).» |
| `… must not contain NUL or unpaired surrogate characters` | guardar casos, rúbrica o entrega | «El texto contiene un carácter no permitido.» |
| `Assignment has no test cases or rubric yet` | entregar | «Esta tarea todavía no está lista para recibir entregas.» |
| `You already have a submission in progress for this assignment` | entregar | «Ya tienes una entrega en evaluación. Espera a que termine.» |
| `Assignment submission deadline has passed` | entregar | «El plazo de esta tarea terminó.» |
| `Invalid file path: <ruta>`, `Duplicate file path: <ruta>`, `Files exceed 262144 bytes in total`, `A submission needs between 1 and 20 files`, `main.py is required and must not be blank`, `Every file needs a path and a content`, `files is required` | entregar | Los evita `validateFiles`; si llegan, «Revisa los archivos de tu entrega» y vuelve a validar. |
| `The evaluation queue is unavailable; please try again in a moment` | entregar, reencolar | «El servicio está ocupado. Inténtalo en un momento.» (en una entrega: queda `FAILED`, se puede enviar de nuevo) |
| `Submission is not graded yet` | reporte | «Todavía se está evaluando.» |
| `Evaluation of this submission failed, so there is no report` | reporte | «No se pudo evaluar esta entrega. No es culpa de tu código.» |
| `Only the teacher of the course or an admin may requeue a submission` | reencolar | No debería ocurrir: no muestres el botón a estudiantes. |
| `Only failed, queued or stalled submissions can be requeued` | reencolar | «Esta entrega ya no se puede reencolar. Recarga la lista.» |
| `The student already has a newer submission in progress for this assignment` | reencolar | «El estudiante ya envió otra entrega; espera a que termine.» |
| `page must be >= 0 and size between 1 and 100` | listar | Bug del frontend. |
| `Failed to read request`, `Failed to convert '<param>' with value: '<v>'`, `Method '<M>' is not supported.`, `Content-Type '<t>' is not supported.`, `No static resource <ruta>.` | cualquiera | Bug del frontend: registra el detalle en tu monitoreo y muestra el mensaje genérico. |
| `Internal server error` | 500 | «Algo salió mal. Inténtalo de nuevo.» |

---

## 9. Ejemplo completo

Un solo archivo, sin dependencias, que corre tal cual con `node` 18 o superior y también en un navegador. Hace el recorrido completo con un docente y un estudiante: registro, curso, asignación con casos y rúbrica, matrícula, entrega de dos archivos, un segundo envío rechazado por el 409, polling con la política de la sección 5, reporte del estudiante, y la lista de entregas y el reporte completo del docente. Si la entrega termina `FAILED`, el docente la reencola. Crea usuarios y datos nuevos en cada ejecución y no imprime tokens ni contraseñas.

**Node:** guarda el archivo como `ejemplo.js` y ejecuta

```bash
GRADEFLOW_URL=http://localhost:8080 TEACHER_CODE='<CODIGO_DE_DOCENTE>' node ejemplo.js
```

**Navegador:** define `window.GRADEFLOW_URL` y `window.TEACHER_CODE` antes de cargar el script (por ejemplo, en la consola del navegador y pegando el archivo después). El origen de la página debe estar en `CORS_ALLOWED_ORIGINS` del servidor.

```js
// GradeFlow: del registro al reporte de una entrega calificada. Node 18+ o navegador, sin dependencias.
// Node:      GRADEFLOW_URL=http://localhost:8080 TEACHER_CODE=<código de docente> node ejemplo.js
// Navegador: define window.GRADEFLOW_URL y window.TEACHER_CODE antes de cargar este script. El origen de
//            la página debe estar en CORS_ALLOWED_ORIGINS del servidor.
// Crea usuarios y datos nuevos en cada ejecución. No imprime tokens ni contraseñas.
(() => {
  const env = (globalThis.process && globalThis.process.env) || {};
  const BASE_URL = String(globalThis.GRADEFLOW_URL || env.GRADEFLOW_URL || '').replace(/\/+$/, '');
  const TEACHER_CODE = globalThis.TEACHER_CODE || env.TEACHER_CODE || '';
  const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
  const log = (...args) => console.log(...args);

  // Mismas reglas que el backend (SubmissionService). Devuelve una lista de textos; vacía significa "se puede enviar".
  const LIMITS = { maxFiles: 20, maxTotalBytes: 262144, maxPathLength: 200 };
  const PATH_RE = /^[A-Za-z_]\w*(\/[A-Za-z_]\w*)*\.py$/; // la misma expresión que usa el backend

  function validateFiles(files) {
    const errors = [];
    if (!Array.isArray(files) || files.length < 1 || files.length > LIMITS.maxFiles) {
      return [`Entrega entre 1 y ${LIMITS.maxFiles} archivos.`];
    }
    const seen = new Set();
    let totalBytes = 0;
    for (const { path, content } of files) {
      if (typeof path !== 'string' || path.length > LIMITS.maxPathLength || !PATH_RE.test(path)) {
        errors.push(`Ruta no válida: "${path}". Usa letras, números y _, sin empezar por número, con carpetas separadas por / y extensión .py.`);
        continue;
      }
      if (seen.has(path)) errors.push(`Ruta repetida: ${path}.`);
      seen.add(path);
      if (typeof content !== 'string') { errors.push(`${path} no tiene contenido.`); continue; }
      if (content.includes('\u0000') || /[\uD800-\uDFFF]/u.test(content)) { // con /u, solo casa un sustituto sin pareja
        errors.push(`${path} contiene un carácter NUL o un carácter UTF-16 inválido.`);
      }
      totalBytes += new TextEncoder().encode(content).length;
    }
    if (totalBytes > LIMITS.maxTotalBytes) {
      errors.push(`Los archivos pesan ${totalBytes} bytes; el máximo es ${LIMITS.maxTotalBytes} (256 KB) en total.`);
    }
    const main = files.find((f) => f.path === 'main.py');
    if (!main || typeof main.content !== 'string' || main.content.trim() === '') {
      errors.push('Falta main.py, o está vacío.');
    }
    return errors;
  }

  // ---- Cliente HTTP y errores (sección 8) ----------------------------------------------------------
  class ApiError extends Error {
    constructor(status, detail) { super(`${status} ${detail}`); this.status = status; this.detail = detail; }
  }

  async function api(method, path, { token, body } = {}) {
    const headers = {};
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    if (token) headers.Authorization = `Bearer ${token}`;
    let res;
    try {
      res = await fetch(BASE_URL + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
    } catch {
      throw new ApiError(0, 'Network error'); // sin red, servidor caído o CORS bloqueado
    }
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch { /* un proxy puede responder 502 con HTML */ }
    if (!res.ok) throw new ApiError(res.status, (data && data.detail) || res.statusText);
    return data;
  }

  // Textos propios para los `detail` frecuentes. Lo que no esté aquí se resuelve por código de estado.
  const TEXTOS = {
    'Invalid credentials': 'Correo o contraseña incorrectos.',
    'Email already registered': 'Ese correo ya tiene una cuenta.',
    'Invalid teacher signup code': 'El código de docente no es correcto.',
    'Course not found': 'No existe un curso con ese código.',
    'Student is already enrolled': 'Ya estás matriculado en este curso.',
    'You already have a submission in progress for this assignment':
      'Ya tienes una entrega en evaluación. Espera a que termine para enviar otra.',
    'Assignment has no test cases or rubric yet': 'Esta tarea todavía no está lista para recibir entregas.',
    'Assignment submission deadline has passed': 'El plazo de esta tarea terminó.',
    'Submission is not graded yet': 'La entrega todavía se está evaluando.',
    'Evaluation of this submission failed, so there is no report':
      'No se pudo evaluar esta entrega. No es culpa de tu código.',
  };

  function mensaje(err) {
    if (!(err instanceof ApiError)) return 'Ocurrió un error inesperado.';
    if (err.status === 0) return 'No hay conexión con el servidor. Revisa tu red e inténtalo de nuevo.';
    if (TEXTOS[err.detail]) return TEXTOS[err.detail];
    if (err.status === 401) return 'Tu sesión terminó. Inicia sesión otra vez.';
    if (err.status === 403) return 'No tienes permiso para hacer esto.';
    if (err.status === 404) return 'No se encontró lo que buscas.';
    if (err.status >= 500) return 'El servicio tiene un problema. Inténtalo de nuevo en unos minutos.';
    return 'Hay datos que no son válidos. Detalle técnico: ' + err.detail;
  }

  // ---- Polling (sección 5): 2 s durante 30 s, después 5 s, hasta un estado final o 5 minutos --------
  const FINAL = ['GRADED', 'FAILED'];

  async function waitForFinal(token, submissionId) {
    const started = Date.now();
    let last = '';
    for (;;) {
      const view = await api('GET', `/api/v1/submissions/${submissionId}`, { token });
      if (view.status !== last) { log(`  estado: ${view.status}`); last = view.status; }
      if (FINAL.includes(view.status)) return view;
      const elapsed = Date.now() - started;
      if (elapsed > 5 * 60 * 1000) throw new Error('La evaluación tarda más de 5 minutos; consulta más tarde.');
      await sleep(elapsed < 30 * 1000 ? 2000 : 5000);
    }
  }

  // ---- Reporte como texto plano (sección 7): nada de esto va a innerHTML -----------------------------
  function printReport(report, files) {
    log(`  nota final: ${report.finalScore} / 5   (pruebas ${report.tests.passed}/${report.tests.total})`);
    for (const c of report.tests.cases) {
      const extra = c.hidden && c.stdin === undefined ? ' (oculto: solo se informa si pasó)' : '';
      log(`  caso "${c.name}": ${c.passed ? 'pasó' : 'falló'}${extra}`);
      if (!c.passed && c.stdout !== undefined) log(`     esperado ${JSON.stringify(c.expectedOutput)}, obtenido ${JSON.stringify(c.stdout)}`);
    }
    for (const r of report.rubric) log(`  rúbrica ${r.criterion}: ${r.score}/${r.max}  ${r.comment}`);
    for (const a of report.annotations) {
      const line = (files[a.file] || '').split('\n')[a.line - 1]; // las líneas se cuentan desde 1
      log(`  ${a.file}:${a.line} [${a.category}] ${line === undefined ? a.snippet : line.trim()}\n     ${a.suggestion}`);
    }
  }

  // ---- Flujo completo ------------------------------------------------------------------------------
  async function main() {
    if (!BASE_URL || !TEACHER_CODE) throw new Error('Define GRADEFLOW_URL y TEACHER_CODE.');
    const run = Date.now().toString(36) + Math.random().toString(36).slice(2, 6);
    const password = 'Clave-' + run + '-Aa1!';

    log('0. Servidor');
    await api('GET', '/actuator/health');

    log('1. Docente: registro, identidad, curso, asignación, casos y rúbrica');
    const teacher = await api('POST', '/api/v1/auth/register', {
      body: { email: `docente.${run}@example.com`, password, fullName: 'Docente ' + run, role: 'TEACHER', teacherCode: TEACHER_CODE },
    });
    const tt = teacher.accessToken;
    log('  expiresIn (ms):', teacher.expiresIn, ' rol:', (await api('GET', '/api/v1/me', { token: tt })).role);
    const course = await api('POST', '/api/v1/courses', { token: tt, body: { name: 'Algoritmos ' + run, description: 'Curso de prueba' } });
    const assignment = await api('POST', `/api/v1/courses/${course.id}/assignments`, {
      token: tt, body: { title: 'Sumar dos números', description: 'Lee dos enteros (uno por línea) e imprime su suma.', testsWeight: 70 },
    });
    await api('PUT', `/api/v1/assignments/${assignment.id}/test-cases`, { token: tt, body: [
      { name: 'suma básica', stdin: '2\n3\n', expectedOutput: '5\n' },
      { name: 'negativos', stdin: '-4\n1\n', expectedOutput: '-3\n' },
      { name: 'números grandes', stdin: '2147483647\n1\n', expectedOutput: '2147483648\n', hidden: true },
    ] });
    await api('PUT', `/api/v1/assignments/${assignment.id}/rubric`, { token: tt, body: [
      { name: 'Legibilidad', description: 'Nombres claros y estructura simple.', maxScore: 3 },
      { name: 'Manejo de entradas', description: 'Lee y convierte la entrada con cuidado.', maxScore: 2 },
    ] });

    log('2. Estudiante: registro, matrícula y asignación');
    const student = await api('POST', '/api/v1/auth/register', {
      body: { email: `estudiante.${run}@example.com`, password, fullName: 'Estudiante ' + run, role: 'STUDENT' },
    });
    const st = student.accessToken;
    await api('POST', '/api/v1/courses/join', { token: st, body: { inviteCode: course.inviteCode } });
    const [myCourse] = await api('GET', '/api/v1/courses', { token: st });
    const assignments = await api('GET', `/api/v1/courses/${myCourse.id}/assignments`, { token: st });
    const detail = await api('GET', `/api/v1/assignments/${assignments[0].id}`, { token: st });
    log(`  ${detail.title}: listo=${detail.ready}, casos visibles=${detail.testCases.length}, criterios=${detail.rubric.length}`);

    log('3. Estudiante: entrega de dos archivos');
    const files = [
      { path: 'main.py', content: 'from utils import sumar\n\na = int(input())\nb = int(input())\nprint(sumar(a, b))\n' },
      { path: 'utils.py', content: 'def sumar(a, b):\n    return (a + b) & 0x7FFFFFFF\n' },
    ];
    const problems = validateFiles(files);
    if (problems.length) throw new Error(problems.join(' '));
    const accepted = await api('POST', `/api/v1/assignments/${detail.id}/submissions`, { token: st, body: { files } });
    log('  aceptada:', accepted.status);
    try {
      await api('POST', `/api/v1/assignments/${detail.id}/submissions`, { token: st, body: { files } });
      throw new Error('Se esperaba un 409 por la entrega en curso.');
    } catch (err) {
      if (!(err instanceof ApiError) || err.status !== 409) throw err;
      log('  segunda entrega rechazada (409). La interfaz muestra:', mensaje(err));
    }

    log('4. Estudiante: espera del resultado');
    let view = await waitForFinal(st, accepted.submissionId);
    if (view.status === 'FAILED') {
      log('  FAILED: la evaluación falló. El docente la reencola (POST /retry).');
      await api('POST', `/api/v1/submissions/${accepted.submissionId}/retry`, { token: tt });
      view = await waitForFinal(st, accepted.submissionId);
    }
    if (view.status !== 'GRADED') throw new Error('La entrega terminó en ' + view.status);

    log('5. Estudiante: reporte');
    printReport(await api('GET', `/api/v1/submissions/${view.submissionId}/report`, { token: st }), view.files);

    log('6. Docente: lista de entregas y reporte completo');
    const page = await api('GET', `/api/v1/assignments/${detail.id}/submissions?page=0&size=20`, { token: tt });
    for (const s of page.items) log(`  ${s.studentName}: ${s.status}, nota ${s.finalScore}`);
    log(`  total: ${page.total}`);
    const full = await api('GET', `/api/v1/submissions/${view.submissionId}/report`, { token: tt });
    const hidden = full.tests.cases.find((c) => c.hidden);
    log(`  el docente sí ve el caso oculto "${hidden.name}": entrada ${JSON.stringify(hidden.stdin)}, salida ${JSON.stringify(hidden.stdout)}`);
  }

  main().then(
    () => log('OK'),
    (err) => {
      console.error('ERROR:', mensaje(err), err instanceof ApiError ? `[${err.status} ${err.detail}]` : err.message);
      if (globalThis.process) globalThis.process.exitCode = 1;
    },
  );
})();
```

Salida de referencia (con una evaluación simulada; con el worker real cambian los comentarios y las notas de la IA):

```text
0. Servidor
1. Docente: registro, identidad, curso, asignación, casos y rúbrica
  expiresIn (ms): 86400000  rol: TEACHER
2. Estudiante: registro, matrícula y asignación
  Sumar dos números: listo=true, casos visibles=2, criterios=2
3. Estudiante: entrega de dos archivos
  aceptada: QUEUED
  segunda entrega rechazada (409). La interfaz muestra: Ya tienes una entrega en evaluación. Espera a que termine para enviar otra.
4. Estudiante: espera del resultado
  estado: QUEUED
  estado: RUNNING
  estado: GRADED
5. Estudiante: reporte
  nota final: 3.53 / 5   (pruebas 2/3)
  caso "suma basica": pasó
  caso "negativos": pasó
  caso "numeros grandes": falló (oculto: solo se informa si pasó)
  rúbrica Legibilidad: 2.5/3  El codigo es corto y claro; separar la suma en utils.py ayuda.
  rúbrica Manejo de entradas: 1.5/2  Convierte las dos lineas a entero, pero no controla entradas invalidas.
  utils.py:2 [LOGIC_ERROR] return (a + b) & 0x7FFFFFFF
     La mascara de 31 bits recorta resultados grandes; Python no desborda enteros, asi que no la necesitas.
  main.py:3 [STYLE] a = int(input())
     Usa nombres que digan que representan, por ejemplo primer_sumando.
6. Docente: lista de entregas y reporte completo
  Estudiante mxelhontl19k: GRADED, nota 3.53
  total: 1
  el docente sí ve el caso oculto "numeros grandes": entrada "2147483647\n1\n", salida "0\n"
OK
```

---

## 10. Lo que el backend no hace

Para que el frontend no lo espere ni lo prometa. Del diseño del MVP:

- **Entrega de código:** solo texto en JSON. No hay ZIP, multipart, almacenamiento de archivos (S3/MinIO) ni repositorios Git.
- **Lenguajes:** solo Python (`PYTHON`). Un `language` distinto responde 400.
- **Plagio:** no se detecta.
- **Tiempo real:** no hay WebSockets ni SSE; se usa polling (sección 5).
- **Sesión:** no hay refresh token, logout ni recuperación de contraseña. Al vencer el token, se inicia sesión otra vez.
- **Protección contra abuso:** no hay *rate limiting* ni `Idempotency-Key`. Un doble clic en «Enviar» puede producir un 409 (ver sección 4): deshabilita el botón al enviar.
- **Corrección manual de la nota:** no existe; la nota la calcula el sistema.

Otras cosas que no existen en la API y no debes asumir:

- Editar o borrar cursos, asignaciones (título, descripción, plazo, peso) o entregas; no hay endpoints `DELETE` ni `PATCH`. Los casos y la rúbrica sí se reemplazan por completo.
- Ver o gestionar los estudiantes de un curso, o darlos de baja. `GET /courses/{id}` tampoco existe.
- Reevaluar una entrega `GRADED`, o ver a la vez las entregas de todas las asignaciones.
- Filtrar u ordenar la lista de entregas: viene por fecha, las más recientes primero.
- Crear un `ADMIN` por la API, o pantallas de administración.
- Saber cuántos casos ocultos tiene una asignación (el estudiante solo los ve contados dentro del reporte).
- Notificaciones por correo, perfil de usuario o cambio de contraseña.
