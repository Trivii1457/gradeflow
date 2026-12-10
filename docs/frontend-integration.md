# GradeFlow: guía de integración para el frontend

Esta guía y [`api-contract/openapi.yaml`](../api-contract/openapi.yaml) (versión 1.1.0) bastan para construir el frontend completo sin leer el código del backend. Léela una vez de arriba abajo; después úsala como referencia con el índice.

> **Cambios de la versión 1.1.0 (organizaciones).** GradeFlow pasa a dar servicio a varias instituciones. Cada **organización** tiene sus propios usuarios, cursos, entregas y reportes, y nadie ve los de otra. Lo que cambia para el frontend: el login y el registro llevan el `slug` de la organización (sección 2), hay alta de organizaciones, pantallas del `ADMIN` de la organización y un panel del propietario (sección 3), un límite de cursos por plan (402) y una página pública de venta (sección 11). **Todos los tokens emitidos antes de esta versión reciben 401**: los usuarios deben iniciar sesión otra vez. Los datos y usuarios que ya existían están en la organización con slug `demo`.

## Qué hace el producto

GradeFlow califica código Python automáticamente. Un **docente** crea un curso y una asignación con casos de prueba (entrada y salida esperada) y una rúbrica. Un **estudiante** se une al curso con un código, escribe o sube uno o varios archivos `.py` y los entrega. Un worker ejecuta el código en un sandbox contra los casos, una IA evalúa la rúbrica y la API devuelve una **nota de 0 a 5** con un reporte: casos pasados, puntaje por criterio y anotaciones sobre líneas concretas del código.

Todo eso ocurre dentro de una **organización** (un colegio, una universidad, una academia). Una organización se da de alta sola desde la página de venta, elige un plan y su primer usuario queda como `ADMIN`.

**Dos aplicaciones.** El frontend son dos piezas separadas:

- **Página pública de venta** (sección 11): explica el producto, muestra los planes y lleva al alta. No pide sesión.
- **App de trabajo** (la "parte operativa", secciones 2 a 9): alta de la organización, login, pantallas de cada rol y panel del propietario.

Pueden vivir en el mismo proyecto o en dos sitios distintos. Si la página de venta llama a la API desde el navegador, su origen también debe estar en `CORS_ALLOWED_ORIGINS` (sección 1).

| Rol | Qué hace | Pantallas |
|---|---|---|
| `TEACHER` | Crea cursos y asignaciones, define casos y rúbrica, ve todas las entregas y reportes completos, reencola entregas atascadas. | Sí |
| `STUDENT` | Se une a cursos, ve asignaciones, entrega archivos, sigue el estado y lee su reporte. | Sí |
| `ADMIN` | Administra **su** organización: datos y plan, código de docentes, miembros y solicitud de cambio de plan. En la API también puede hacer lo del docente sobre cualquier curso de su organización. Se crea al dar de alta la organización; no se puede registrar por `/auth/register`. | Sí (sección 3.4) |
| `PLATFORM_ADMIN` | El propietario del servicio. No pertenece a ninguna organización: ve todas, aplica planes y suspende o reactiva. No ve cursos ni entregas. Su cuenta la crea el operador desde la configuración. | Sí (sección 3.5) |

**Flujo principal:** una persona da de alta su organización y queda como `ADMIN`; comparte con sus docentes el enlace de acceso (`/o/{slug}/login`) y el código de docentes. El docente se registra con ese código, crea un curso, comparte su `inviteCode`, crea la asignación y le añade casos y rúbrica. El estudiante se registra en la misma organización, se une con el código, entrega y consulta cada 2 s el estado (`QUEUED` → `RUNNING` → `GRADED`). Cuando está `GRADED` lee el reporte. El docente ve la lista de entregas con su `finalScore` y abre cualquiera. La evaluación es asíncrona: entregar responde enseguida y el resultado llega unos segundos o minutos después.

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
11. [Página pública de venta](#11-página-pública-de-venta)

---

## 1. URLs, CORS y cliente TypeScript

| Entorno | URL base |
|---|---|
| Producción | `https://app-api-production-7496eef8.up.railway.app` |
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

No hay cookies ni sesión en el servidor: cada petición a `/api/v1/**` lleva `Authorization: Bearer <accessToken>`, salvo las públicas: `/api/v1/auth/**`, `POST /api/v1/organizations` y `/api/v1/public/**`.

**Una cuenta pertenece a una organización.** El token solo vale para la organización con la que se inició sesión. El mismo correo puede tener cuentas distintas (y contraseñas distintas) en dos organizaciones, por eso el login y el registro llevan el `slug` de la organización. El `slug` es el identificador corto de la organización en minúsculas (`colegio-andino`); el usuario lo ve en su enlace de acceso.

**Alta de una organización** — `POST /api/v1/organizations` → `201`. Pública. Crea la organización y su primer usuario, con rol `ADMIN`, y devuelve su sesión (mismo cuerpo que el login).

| Campo | Regla |
|---|---|
| `organizationName` | Obligatorio, hasta 255 caracteres. Es el nombre visible. |
| `slug` | De 3 a 40 caracteres `a-z`, `0-9` y `-`, sin guion al principio ni al final: `^[a-z0-9][a-z0-9-]{1,38}[a-z0-9]$`. El servidor quita espacios laterales y pasa a minúsculas antes de validar. Reservados: `admin`, `api`, `app`, `platform`, `www`. Único: si ya existe responde 409. |
| `plan` | `BASIC` o `PRO` (sección 3.4). |
| `email`, `password`, `fullName` | Los del primer `ADMIN`, con las reglas del registro. |

Sugiere el slug a partir del nombre mientras escribe y deja editarlo. Reglas, en este orden: minúsculas; quita las tildes (`á` → `a`, `ñ` → `n`); espacios a `-`; elimina cualquier otro carácter fuera de `a-z`, `0-9` y `-`; une los `-` repetidos en uno; quita los `-` del principio y del final; corta a 40 caracteres (si el corte deja un `-` final, quítalo también). **Elegir `PRO` no da Pro**: no hay cobro en línea, así que la organización empieza en `BASIC` con `requestedPlan: "PRO"` y el propietario activa Pro cuando confirma el pago por fuera. Díselo al usuario al terminar el alta: «Tu organización empieza en el plan Básico. Activaremos Pro cuando confirmemos el pago.»

```json
{
  "accessToken": "<TOKEN>",
  "tokenType": "Bearer",
  "expiresIn": 86400000,
  "user": { "id": "587b8614-c1a6-4b58-8f5a-5e9ce2f3bc4c", "email": "admin@andino.edu", "fullName": "Laura Admin", "role": "ADMIN" },
  "organization": { "id": "866ad2f6-fb7f-4719-b08b-d9967fe77184", "name": "Colegio Andino", "slug": "colegio-andino", "plan": "BASIC", "requestedPlan": "PRO" }
}
```

**Registro** — `POST /api/v1/auth/register` → `201`

| Campo | Regla |
|---|---|
| `organization` | Slug de la organización. Obligatorio. Sale de la ruta (`/o/{slug}/registro`), no se le pide al usuario si ya lo tienes. |
| `email` | Correo válido, hasta 320 caracteres, sin espacios al inicio ni al final. Se guarda en minúsculas. Único dentro de la organización. |
| `password` | De 8 a 72 caracteres **y como máximo 72 bytes en UTF-8** (ver la nota). |
| `fullName` | Obligatorio, no solo espacios, hasta 255 caracteres. |
| `role` | `STUDENT` o `TEACHER`. `ADMIN` y `PLATFORM_ADMIN` se rechazan con 400. |
| `teacherCode` | Obligatorio solo si `role` es `TEACHER`: el código de docentes **de esa organización**, que su `ADMIN` ve en su pantalla (A1). Con `STUDENT` se ignora. |

> Nota: con contraseñas de 72 caracteres o menos pero más de 72 bytes (por ejemplo, 40 letras `ñ`) el servidor responde 400 (`Password exceeds 72 bytes`). Limita en el formulario `new TextEncoder().encode(password).length <= 72`.

**Login** — `POST /api/v1/auth/login` con `{ email, password }` → `200`, mismo cuerpo que el alta. El formulario pide solo correo y contraseña: la API encuentra la organización por el correo. `organization` (slug) es opcional; envíalo solo si la API responde 409 `This account exists in several organizations; sign in with the organization` (la misma persona con el mismo correo y contraseña en dos organizaciones): entonces muestra el campo «Organización» y reintenta. Si la organización no existe, el correo no tiene cuenta en ella o la contraseña es incorrecta responde 401 `Invalid credentials` (no se distingue cuál falló). Si las credenciales son correctas pero la organización está suspendida, 403 `Organization is suspended`.

**Login del propietario** — `POST /api/v1/auth/platform/login` con `{ email, password }` → `200`, con `user.role: "PLATFORM_ADMIN"` y `organization: null`. Las cuentas de organización no entran por aquí ni el propietario por `/auth/login` (los dos responden 401 `Invalid credentials`).

**Identidad** — `GET /api/v1/me` → `{ "id", "email", "role", "organizationId", "organizationSlug" }` (los dos últimos son `null` para el propietario). Lee el token, no trae `fullName`. Úsalo al arrancar la app con un token guardado: si responde 401, la sesión terminó.

**Rutas de login y el último slug.** Ruta sugerida: `/o/{slug}/login` (y `/o/{slug}/registro`). Es el enlace que el `ADMIN` reparte; el formulario solo pide correo y contraseña y envía el `slug` de la ruta. Al iniciar sesión con éxito guarda el slug en `localStorage` (por ejemplo `gradeflow.lastOrg`; no es secreto). `/login` pide solo correo y contraseña, sin campo «Organización» (solo aparece tras un 409, ver arriba). El propietario entra por una ruta propia, por ejemplo `/plataforma/login`, que no se enlaza desde la página de venta.

**A dónde va cada rol tras el login:** `ADMIN` a `/admin/organizacion`, `TEACHER` a `/docente/cursos`, `STUDENT` a `/estudiante/cursos`, `PLATFORM_ADMIN` a `/plataforma`.

**Organización suspendida.** El propietario puede suspender una organización (por ejemplo, por falta de pago). Mientras lo esté, el login y el registro responden 403 `Organization is suspended` y **cualquier token vigente de esa organización recibe 401** en todo. Ese 401 es igual a una sesión vencida: el usuario vuelve al login y allí verá el 403. Texto: «Tu organización está suspendida. Contacta con su administrador.»; si quien lo ve es el `ADMIN` (lo sabes por el `user.role` de su última sesión), «Tu organización está suspendida. Contacta con GradeFlow.» Mientras dure, sus entregas pendientes no se evalúan: terminan `FAILED`, y tras la reactivación el docente del curso o el `ADMIN` las reencola (`POST /submissions/{id}/retry`). No se borra nada; al reactivarla todo vuelve a funcionar.

**Después de esta versión hay que iniciar sesión otra vez.** Los tokens emitidos antes de las organizaciones no llevan organización y reciben 401. El manejo normal del 401 (abajo) lo resuelve, pero el login necesita ahora el slug y esos usuarios no tienen uno guardado: todos los que ya existían están en la organización `demo`, así que su enlace es `/o/demo/login`. Comunícalo al publicar esta versión.

**Duración.** `expiresIn` está en **milisegundos**: por defecto `86400000`, 24 horas (el operador puede cambiarlo con `JWT_EXPIRATION_MS`). Calcula `expiraEn = Date.now() + expiresIn` al iniciar sesión. **No hay refresh token ni endpoint de logout:** cuando el token vence hay que volver a iniciar sesión, y cerrar sesión es borrar el token del cliente.

**Dónde guardar el token** (decisión del frontend; esta es la recomendación): en `sessionStorage`, con un único módulo que lo lee y arma la cabecera. La API no usa cookies, así que una cookie `httpOnly` no es posible; `sessionStorage` sobrevive a recargar la página y se borra al cerrar la pestaña, lo que limita el daño de un XSS frente a `localStorage`, a cambio de iniciar sesión otra vez en una pestaña nueva. Guarda junto al token el objeto `organization` (y `user`) de la respuesta del login o del alta: docentes y estudiantes no pueden volver a pedirlo (`GET /organization` es solo de `ADMIN`, y `GET /me` trae solo `organizationId` y `organizationSlug`).

**Qué hacer ante un 401.** Fuera de `/auth/login` y `/auth/platform/login`, un 401 significa token ausente, vencido, inválido, anterior a esta versión o de una organización suspendida: borra el token, guarda la ruta actual, lleva al login de su organización (`/o/{último slug}/login`; el propietario, a `/plataforma/login`) con el mensaje «Tu sesión terminó» y vuelve a esa ruta al entrar. En el login un 401 es «Correo o contraseña incorrectos»; en el formulario donde el usuario escribe el slug (`/login` con el campo «Organización»), «Organización, correo o contraseña incorrectos», porque la API no distingue un slug inexistente. Se queda en el formulario. No reintentes automáticamente una petición con 401. Un 403 con el token vigente no es sesión: es falta de permiso (sección 8).

---

## 3. Pantallas por rol

### 3.0 Mapa de endpoints

| Método y ruta | Quién | Éxito |
|---|---|---|
| `GET /public/plans` | público | 200 |
| `POST /organizations` | público (alta de organización) | 201 |
| `POST /auth/register`, `POST /auth/login` | público | 201, 200 |
| `POST /auth/platform/login` | público (propietario) | 200 |
| `GET /me` | cualquiera | 200 |
| `GET /organization` | `ADMIN` | 200 |
| `POST /organization/teacher-code` | `ADMIN` | 200 |
| `GET /organization/members?role=` | `ADMIN` | 200 |
| `PUT /organization/plan-request` | `ADMIN` | 200 |
| `GET /platform/summary` | `PLATFORM_ADMIN` | 200 |
| `GET /platform/organizations` | `PLATFORM_ADMIN` | 200 |
| `PUT /platform/organizations/{organizationId}/plan` | `PLATFORM_ADMIN` | 200 |
| `PUT /platform/organizations/{organizationId}/active` | `PLATFORM_ADMIN` | 200 |
| `POST /courses` | `TEACHER`, `ADMIN` | 200 |
| `GET /courses` | cualquiera de una organización (sus cursos; `ADMIN`, todos los de la organización) | 200 |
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

Todos los paths llevan el prefijo `/api/v1`. `ADMIN` puede lo mismo que el docente sobre cualquier curso de su organización y además entregar. Un docente de otro curso recibe 403 en todo lo ajeno. Un curso, asignación o entrega **de otra organización** responde 404, como si no existiera. `PLATFORM_ADMIN` recibe 403 en cursos, asignaciones y entregas, y el `ADMIN` recibe 403 en `/platform/**`.

Cada pantalla tiene tres estados que debes pintar: **cargando** (esqueleto o indicador mientras llega la respuesta), **vacío** (lista `[]`, no es un error) y **error** (mensaje de la sección 8 con un botón «Reintentar»; un 401 lleva al login). Las rutas son sugerencias.

### 3.1 Pantallas comunes

**Alta de organización** (`/registro-organizacion?plan=BASIC|PRO`; la página de venta enlaza aquí)
- Campos: nombre de la organización, slug (sugerido desde el nombre, editable, con la vista previa del enlace `…/o/{slug}/login`), plan (preseleccionado desde `?plan=`), y correo, contraseña y nombre completo del administrador.
- Llamada: `POST /organizations`. Al éxito guarda el token y el slug (sección 2) y lleva a A1 con un aviso de bienvenida: el enlace de acceso para compartir y, si `organization.requestedPlan` es `"PRO"`, «Tu organización empieza en el plan Básico. Activaremos Pro cuando confirmemos el pago.»
- Errores: 400 `Invalid organization slug` («El identificador solo admite minúsculas, números y guiones, de 3 a 40 caracteres»; valida antes con la expresión de la sección 2), 409 `Organization slug already taken` («Ese identificador ya está en uso; prueba otro»), 400 de campos como en el registro.

**Registro** (`/o/{slug}/registro`)
- Campos: correo, contraseña, nombre completo, rol (`STUDENT`/`TEACHER`) y, solo si elige `TEACHER`, «código de docente» (se lo da el administrador de su organización). La organización sale de la ruta.
- Llamada: `POST /auth/register` con `organization` = slug. Al éxito guarda el token y el slug y entra a la pantalla de inicio de su rol.
- Errores: 400 (`campo: mensaje`; el `campo` es el nombre de la propiedad, úsalo para marcar el input), 403 `Invalid teacher signup code` («El código de docente no es correcto»), 403 `Organization is suspended`, 404 `Organization not found` («No existe esa organización. Revisa el enlace.»), 409 `Email already registered`.

**Login** (`/o/{slug}/login`, `/login` y `/plataforma/login`): `POST /auth/login` con el slug de la ruta (el propietario, `POST /auth/platform/login`); luego redirige según `user.role` (sección 2). Errores: 401 `Invalid credentials`, 403 `Organization is suspended`.

### 3.2 Docente

**D1. Mis cursos** (`/docente/cursos`)
- Llamadas: `GET /courses` al cargar. «Crear curso»: `POST /courses` con `{ name, description }`; al éxito añade el curso a la lista.
- Campos: `name`, `description`, `inviteCode` (con botón «Copiar»: es lo que los estudiantes necesitan), `createdAt`.
- Vacío: «Aún no tienes cursos» y el botón de crear. Errores: 400 si el nombre está vacío; el nombre admite hasta 255 caracteres. **402** `Plan BASIC allows at most 4 courses` (o `Plan PRO allows at most 15 courses`): la organización llegó al límite de su plan, que cuenta los cursos de todos sus docentes. Texto: «Tu organización llegó al límite de cursos de su plan. Pide a su administrador que solicite un plan mayor.»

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

### 3.4 Administrador de la organización (`ADMIN`)

**Planes.** `BASIC` permite hasta **4 cursos** por organización y `PRO` hasta **15** (valores en `GET /public/plans`, no los escribas a mano). El límite cuenta todos los cursos de la organización. Crear uno de más responde 402 (D1). Bajar de plan no borra nada: los cursos existentes siguen funcionando y solo se impide crear más. No hay cobro en línea: el `ADMIN` **solicita** un cambio y el propietario lo aplica tras cobrar por fuera.

**A1. Organización** (`/admin/organizacion`)
- Llamada: `GET /organization` →

  ```json
  { "id": "866ad2f6-fb7f-4719-b08b-d9967fe77184", "name": "Colegio Andino", "slug": "colegio-andino",
    "plan": "BASIC", "requestedPlan": "PRO", "maxCourses": 4, "courses": 0, "teacherCode": "032FF38AC1EE", "active": true }
  ```
- Muestra: nombre; **enlace de acceso** `https://<frontend>/o/{slug}/login` con «Copiar» (es lo que reciben docentes y estudiantes); plan y uso de cursos (`courses` de `maxCourses`, con una barra; al llegar al límite, «Llegaste al límite de cursos de tu plan»); si `requestedPlan` no es `null`, «Solicitaste el plan Pro; lo activaremos al confirmar el pago».
- **Código de docentes**: `teacherCode` con «Copiar» y un botón «Generar otro» (`POST /organization/teacher-code` → `{ "teacherCode": "7E1BD81EBFE9" }`). Pide confirmación: «El código actual dejará de funcionar. Los docentes ya registrados no se ven afectados.» Explica que solo lo necesitan los docentes; los estudiantes se registran sin código.
- El `ADMIN` de la organización `demo` debe generar un código nuevo la primera vez: el actual lo creó la migración y nadie lo ha repartido.

**A2. Miembros** (`/admin/miembros`)
- Llamada: `GET /organization/members` (todos) o `GET /organization/members?role=TEACHER` (o `STUDENT`, `ADMIN`) para las pestañas «Docentes», «Estudiantes», «Administradores». Sin paginación, de los más antiguos a los más recientes.
- Cada fila: `fullName`, `email`, `role`, `createdAt`. Solo lectura: no hay alta, baja ni cambio de rol desde la API.
- Vacío: «Todavía no hay docentes. Comparte el enlace de acceso y el código de docentes.»

**A3. Plan** (`/admin/plan`)
- Llamadas: `GET /public/plans` para las dos opciones y `GET /organization` para el plan actual. «Solicitar Pro» (o «Solicitar Básico»): `PUT /organization/plan-request` con `{ "plan": "PRO" }` → devuelve la organización como en A1.
- Pedir el plan que ya tiene retira la solicitud (`requestedPlan` vuelve a `null`): úsalo para un botón «Cancelar solicitud».
- Texto: «El cambio se aplica cuando confirmemos el pago.» Indica cómo pagar o contactar (dato del propietario, no de la API). El backend no envía correos.

El `ADMIN` también puede usar las pantallas del docente (D1 a D5) sobre cualquier curso de su organización: `GET /courses` le devuelve todos. Es opcional; si no las ofreces, el menú del `ADMIN` son A1, A2 y A3.

### 3.5 Panel del propietario (`PLATFORM_ADMIN`)

Una sección aparte de la app (`/plataforma`), solo para la cuenta del propietario. No muestra cursos ni entregas: el propietario no tiene acceso a ellos.

**P1. Resumen** (`/plataforma`): `GET /platform/summary` →

```json
{ "organizations": 2, "users": 1, "courses": 4, "submissions": 0, "pendingPlanRequests": 0 }
```

Cuatro cifras y, si `pendingPlanRequests` es mayor que 0, un aviso «N solicitudes de cambio de plan» que lleva a P2 filtrado.

**P2. Organizaciones** (`/plataforma/organizaciones`)
- Llamada: `GET /platform/organizations` (todas, de la más antigua a la más reciente, sin paginación). Cada fila:

  ```json
  { "id": "866ad2f6-fb7f-4719-b08b-d9967fe77184", "name": "Colegio Andino", "slug": "colegio-andino",
    "plan": "BASIC", "requestedPlan": "PRO", "active": true, "createdAt": "2026-12-10T11:31:24.411812Z",
    "admins": 1, "teachers": 0, "students": 0, "courses": 4, "submissions": 0 }
  ```
- Columnas: nombre y slug, plan (con «pide Pro» si `requestedPlan` no es `null`), estado (Activa / Suspendida), miembros por rol, cursos, entregas, fecha de alta. Filtros en el cliente: «Con solicitud pendiente», «Suspendidas».
- **Aplicar plan**: `PUT /platform/organizations/{id}/plan` con `{ "plan": "PRO" }`. Aplica el plan y borra la solicitud. Devuelve la fila actualizada: reemplázala.
- **Suspender / Reactivar**: `PUT /platform/organizations/{id}/active` con `{ "active": false }` o `true`. Pide confirmación al suspender: «Sus usuarios no podrán entrar hasta que la reactives y sus entregas pendientes no se evaluarán (quedarán como fallidas y se pueden reencolar después). No se borra nada.» Devuelve la fila actualizada.
- Errores: 404 `Organization not found` (recarga la lista), 403 si la cuenta no es el propietario.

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

**Una entrega en curso por asignación.** Un estudiante (y también un `ADMIN`) solo puede tener una entrega `QUEUED`, `RUNNING` o `RETRYING` por asignación. Mientras exista, `POST …/submissions` responde `409 You already have a submission in progress for this assignment`. Cuando la anterior llega a `GRADED` o `FAILED` puede enviar otra. Qué hace la interfaz:

- **Prevenir:** deshabilita «Enviar» si la lista de entregas del estudiante tiene una en curso, y al enviar con éxito navega a E4 en lugar de dejar el botón activo.
- **Si llega un 409 igualmente** (dos pestañas, doble clic, otro dispositivo): no es un error de datos. No borres lo que escribió. Vuelve a leer `GET /assignments/{id}/submissions?size=20` y la asignación: si hay una entrega en curso, muestra «Ya tienes una entrega en evaluación» y enlaza a su estado; si no la hay, el 409 es que `ready` es `false` («Esta tarea todavía no está lista para recibir entregas»). Así decides por el estado de los datos y no por el texto en inglés.
- El docente que reencola una entrega vieja mientras el estudiante tiene otra en curso recibe 409 (sección 3.2, D4).

**Límite por organización.** Además, toda la organización admite un número máximo de entregas en curso a la vez (30 por defecto, lo fija el operador). Por encima, `POST …/submissions` responde `429 Your organization has too many submissions being evaluated; try again in a few minutes` y no guarda nada. Muestra «Tu organización tiene muchas entregas en evaluación. Inténtalo en unos minutos.», conserva los archivos y no reintentes solo.

**`FAILED` nunca es culpa del estudiante.** Un error de sintaxis, una excepción, un bucle infinito o una salida incorrecta terminan en `GRADED` con casos que no pasan (`timedOut: true` en un bucle infinito). `FAILED` significa que falló la infraestructura: el sandbox, la IA tras 3 intentos, la cola (503 al entregar), una asignación que perdió sus casos o una organización suspendida. No uses lenguaje que culpe al estudiante y no le pidas «corregir su código» por un `FAILED`.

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
| 401 | Sin token, vencido, inválido, anterior a la versión 1.1.0 o de una organización suspendida (en el login: credenciales incorrectas) | Sección 2. |
| 402 | La organización llegó al límite de cursos de su plan | «Tu organización llegó al límite de cursos de su plan.» (D1) |
| 403 | Sin permiso, código de docente incorrecto u organización suspendida (en login y registro) | «No tienes permiso para hacer esto». No es sesión vencida. |
| 404 | No existe ese curso, asignación, entrega, reporte u organización, o es de otra organización | «No encontramos lo que buscas» y volver a la lista. |
| 405 / 415 | Método o `Content-Type` no admitido | Bug del frontend: envía `application/json`. |
| 409 | Conflicto de estado | Según el endpoint (tabla siguiente). |
| 422 | Entrega fuera de plazo | «El plazo de esta tarea terminó». |
| 429 | La organización tiene demasiadas entregas en evaluación a la vez | «Tu organización tiene muchas entregas en evaluación. Inténtalo en unos minutos.» |
| 500 | Error del servidor (`Internal server error`) | «Algo salió mal. Inténtalo de nuevo.» |
| 503 | La cola de evaluación no responde | «El servicio está ocupado. Inténtalo en un momento.» |
| (0) | Sin respuesta | «Sin conexión con el servidor.» |

### Por endpoint

| Endpoint | Estados posibles |
|---|---|
| `GET /public/plans` | 200 |
| `POST /organizations` | 201; 400 (campos, plan desconocido, slug inválido); 409 slug ocupado |
| `POST /auth/register` | 201; 400 (campos, rol desconocido, `ADMIN registration is not allowed`); 403 código de docente u organización suspendida; 404 organización; 409 correo repetido |
| `POST /auth/login` | 200; 400; 401; 403 organización suspendida |
| `POST /auth/platform/login` | 200; 400; 401 |
| `GET /me` | 200; 401 |
| `GET /organization`, `POST /organization/teacher-code` | 200; 401; 403 (no es `ADMIN`) |
| `GET /organization/members` | 200 (puede ser `[]` con un filtro); 400 (`role` desconocido); 401; 403 |
| `PUT /organization/plan-request` | 200; 400; 401; 403 |
| `GET /platform/summary`, `GET /platform/organizations` | 200; 401; 403 (no es `PLATFORM_ADMIN`) |
| `PUT /platform/organizations/{id}/plan`, `…/active` | 200; 400; 401; 403; 404 organización |
| `POST /courses` | 200; 400; 401; 402 límite del plan; 403 (no es docente ni `ADMIN`) |
| `GET /courses` | 200 (puede ser `[]`); 401; 403 (`PLATFORM_ADMIN`) |
| `POST /courses/join` | 200; 400; 401; 403 (no es estudiante); 404 código desconocido; 409 ya matriculado |
| `POST /courses/{id}/assignments` | 200; 400; 401; 403 (no es docente de ese curso); 404 |
| `GET /courses/{id}/assignments` | 200; 401; 403 (no pertenece al curso); 404 |
| `GET /assignments/{id}` | 200; 401; 403; 404 |
| `PUT /assignments/{id}/test-cases`, `…/rubric` | 200; 400; 401; 403; 404 |
| `POST /assignments/{id}/submissions` | 202; 400; 401; 403 (docente, o estudiante no matriculado); 404; 409 (en curso, o asignación sin configurar); 422 plazo; 429 demasiadas entregas en curso en la organización; 503 cola |
| `GET /assignments/{id}/submissions` | 200 (puede traer `items: []`); 400 (`page`/`size`); 401; 403; 404 |
| `GET /submissions/{id}` | 200; 401; 403 (no es tuya, o de otro curso); 404 |
| `GET /submissions/{id}/report` | 200; 401; 403; 404; 409 (aún no calificada, o `FAILED`: lee `GET /submissions/{id}` para distinguir) |
| `POST /submissions/{id}/retry` | 202; 401; 403 (estudiante, o docente de otro curso); 404; 409; 503 |

### Textos `detail` reales y su texto propio

Todos están en inglés. Los de la columna «Texto sugerido» reemplazan al `detail`; los que no tienen una fila usan el mensaje por código de la tabla anterior.

| `detail` (inglés) | Cuándo | Texto sugerido |
|---|---|---|
| `Invalid credentials` | login | «Correo o contraseña incorrectos.» (en el formulario con el campo «Organización»: «Organización, correo o contraseña incorrectos.») |
| `Email already registered` | registro | «Ese correo ya tiene una cuenta en esta organización.» |
| `Invalid teacher signup code` | registro de docente | «El código de docente no es correcto.» |
| `Organization not found` | registro; panel del propietario | «No existe esa organización. Revisa el enlace.» |
| `Organization is suspended` | login, registro | «Tu organización está suspendida. Contacta con su administrador.» (a un `ADMIN`: «… Contacta con GradeFlow.») |
| `Invalid organization slug` | alta de organización | «El identificador solo admite minúsculas, números y guiones, de 3 a 40 caracteres.» |
| `Organization slug already taken` | alta de organización | «Ese identificador ya está en uso; prueba otro.» |
| `organization: must not be blank`, `organizationName: must not be blank`, `slug: must not be blank` | registro, login, alta | «Este campo es obligatorio.» |
| `plan: must not be null` | alta, solicitud de plan | «Elige un plan.» |
| `Plan BASIC allows at most 4 courses`, `Plan PRO allows at most 15 courses` | crear curso (402) | «Tu organización llegó al límite de cursos de su plan. Pide a su administrador que solicite un plan mayor.» (al `ADMIN`: «… Solicita un plan mayor en Plan.») |
| `ADMIN registration is not allowed`, `PLATFORM_ADMIN registration is not allowed` | registro | No debería ocurrir: no ofrezcas esos roles. |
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
| `Your organization has too many submissions being evaluated; try again in a few minutes` | entregar (429) | «Tu organización tiene muchas entregas en evaluación. Inténtalo en unos minutos.» No se guardó nada: deja los archivos en el formulario. |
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

Un solo archivo, sin dependencias, que corre tal cual con `node` 18 o superior y también en un navegador. Hace el recorrido completo: alta de una organización, lectura de su código de docentes y, con un docente y un estudiante de esa organización: registro, curso, asignación con casos y rúbrica, matrícula, entrega de dos archivos, un segundo envío rechazado por el 409, polling con la política de la sección 5, reporte del estudiante, y la lista de entregas y el reporte completo del docente. Si la entrega termina `FAILED`, el docente la reencola. Crea usuarios y datos nuevos en cada ejecución y no imprime tokens ni contraseñas.

**Node:** guarda el archivo como `ejemplo.js` y ejecuta

```bash
GRADEFLOW_URL=http://localhost:8080 node ejemplo.js
```

No necesita ningún código: el código de docentes lo lee de la organización que acaba de crear. Cada ejecución crea una organización `ejemplo-...` nueva.

**Navegador:** define `window.GRADEFLOW_URL` antes de cargar el script (por ejemplo, en la consola del navegador y pegando el archivo después). El origen de la página debe estar en `CORS_ALLOWED_ORIGINS` del servidor.

```js
// GradeFlow: del registro al reporte de una entrega calificada. Node 18+ o navegador, sin dependencias.
// Node:      GRADEFLOW_URL=http://localhost:8080 node ejemplo.js
// Navegador: define window.GRADEFLOW_URL antes de cargar este script. El origen de la página debe estar en
//            CORS_ALLOWED_ORIGINS del servidor.
// Crea una organización, usuarios y datos nuevos en cada ejecución. No imprime tokens, contraseñas ni códigos.
(() => {
  const env = (globalThis.process && globalThis.process.env) || {};
  const BASE_URL = String(globalThis.GRADEFLOW_URL || env.GRADEFLOW_URL || '').replace(/\/+$/, '');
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
    'Email already registered': 'Ese correo ya tiene una cuenta en esta organización.',
    'Invalid teacher signup code': 'El código de docente no es correcto.',
    'Organization not found': 'No existe esa organización. Revisa el enlace.',
    'Organization is suspended': 'Tu organización está suspendida. Contacta con su administrador.',
    'Organization slug already taken': 'Ese identificador ya está en uso; prueba otro.',
    'Invalid organization slug': 'El identificador solo admite minúsculas, números y guiones, de 3 a 40 caracteres.',
    'Course not found': 'No existe un curso con ese código.',
    'Student is already enrolled': 'Ya estás matriculado en este curso.',
    'You already have a submission in progress for this assignment':
      'Ya tienes una entrega en evaluación. Espera a que termine para enviar otra.',
    'Assignment has no test cases or rubric yet': 'Esta tarea todavía no está lista para recibir entregas.',
    'Assignment submission deadline has passed': 'El plazo de esta tarea terminó.',
    'Your organization has too many submissions being evaluated; try again in a few minutes':
      'Tu organización tiene muchas entregas en evaluación. Inténtalo en unos minutos.',
    'Submission is not graded yet': 'La entrega todavía se está evaluando.',
    'Evaluation of this submission failed, so there is no report':
      'No se pudo evaluar esta entrega. No es culpa de tu código.',
  };

  function mensaje(err) {
    if (!(err instanceof ApiError)) return 'Ocurrió un error inesperado.';
    if (err.status === 0) return 'No hay conexión con el servidor. Revisa tu red e inténtalo de nuevo.';
    if (TEXTOS[err.detail]) return TEXTOS[err.detail];
    if (err.status === 401) return 'Tu sesión terminó. Inicia sesión otra vez.';
    if (err.status === 402) return 'Tu organización llegó al límite de cursos de su plan.';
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
    if (!BASE_URL) throw new Error('Define GRADEFLOW_URL.');
    const run = Date.now().toString(36) + Math.random().toString(36).slice(2, 6);
    const password = 'Clave-' + run + '-Aa1!';
    const ORG = `ejemplo-${run}`; // el slug: minúsculas, números y guiones

    log('0. Servidor y planes');
    await api('GET', '/actuator/health');
    for (const p of await api('GET', '/api/v1/public/plans')) log(`  ${p.code}: hasta ${p.maxCourses} cursos`);

    log('1. Alta de la organización y su código de docentes');
    const admin = await api('POST', '/api/v1/organizations', {
      body: { organizationName: 'Colegio ' + run, slug: ORG, plan: 'PRO',
              email: `admin.${run}@example.com`, password, fullName: 'Admin ' + run },
    });
    log(`  ${admin.organization.slug}: rol ${admin.user.role}, plan ${admin.organization.plan}, solicitado ${admin.organization.requestedPlan}`);
    const org = await api('GET', '/api/v1/organization', { token: admin.accessToken });
    log(`  cursos ${org.courses} de ${org.maxCourses}; enlace de acceso: /o/${org.slug}/login`);
    const teacherCode = org.teacherCode; // el ADMIN lo comparte con sus docentes; no lo imprimimos

    log('2. Docente: registro, identidad, curso, asignación, casos y rúbrica');
    const teacher = await api('POST', '/api/v1/auth/register', {
      body: { organization: ORG, email: `docente.${run}@example.com`, password, fullName: 'Docente ' + run, role: 'TEACHER', teacherCode },
    });
    const tt = teacher.accessToken;
    const me = await api('GET', '/api/v1/me', { token: tt });
    log('  expiresIn (ms):', teacher.expiresIn, ' rol:', me.role, ' organización:', me.organizationSlug);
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

    log('3. Estudiante: registro, matrícula y asignación');
    const student = await api('POST', '/api/v1/auth/register', {
      body: { organization: ORG, email: `estudiante.${run}@example.com`, password, fullName: 'Estudiante ' + run, role: 'STUDENT' },
    });
    const st = student.accessToken;
    await api('POST', '/api/v1/courses/join', { token: st, body: { inviteCode: course.inviteCode } });
    const [myCourse] = await api('GET', '/api/v1/courses', { token: st });
    const assignments = await api('GET', `/api/v1/courses/${myCourse.id}/assignments`, { token: st });
    const detail = await api('GET', `/api/v1/assignments/${assignments[0].id}`, { token: st });
    log(`  ${detail.title}: listo=${detail.ready}, casos visibles=${detail.testCases.length}, criterios=${detail.rubric.length}`);

    log('4. Estudiante: entrega de dos archivos');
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

    log('5. Estudiante: espera del resultado');
    let view = await waitForFinal(st, accepted.submissionId);
    if (view.status === 'FAILED') {
      log('  FAILED: la evaluación falló. El docente la reencola (POST /retry).');
      await api('POST', `/api/v1/submissions/${accepted.submissionId}/retry`, { token: tt });
      view = await waitForFinal(st, accepted.submissionId);
    }
    if (view.status !== 'GRADED') throw new Error('La entrega terminó en ' + view.status);

    log('6. Estudiante: reporte');
    printReport(await api('GET', `/api/v1/submissions/${view.submissionId}/report`, { token: st }), view.files);

    log('7. Docente: lista de entregas y reporte completo');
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

Salida de referencia, de una ejecución contra una API y un worker locales con el sandbox real y una IA simulada (con DeepSeek cambian los puntajes y textos de la rúbrica y las anotaciones):

```text
0. Servidor y planes
  BASIC: hasta 4 cursos
  PRO: hasta 15 cursos
1. Alta de la organización y su código de docentes
  ejemplo-mxhhg274anfx: rol ADMIN, plan BASIC, solicitado PRO
  cursos 0 de 4; enlace de acceso: /o/ejemplo-mxhhg274anfx/login
2. Docente: registro, identidad, curso, asignación, casos y rúbrica
  expiresIn (ms): 86400000  rol: TEACHER  organización: ejemplo-mxhhg274anfx
3. Estudiante: registro, matrícula y asignación
  Sumar dos números: listo=true, casos visibles=2, criterios=2
4. Estudiante: entrega de dos archivos
  aceptada: QUEUED
  segunda entrega rechazada (409). La interfaz muestra: Ya tienes una entrega en evaluación. Espera a que termine para enviar otra.
5. Estudiante: espera del resultado
  estado: RUNNING
  estado: GRADED
6. Estudiante: reporte
  nota final: 2.37 / 5   (pruebas 1/3)
  caso "suma básica": pasó
  caso "negativos": falló
     esperado "-3\n", obtenido "2147483645\n"
  caso "números grandes": falló (oculto: solo se informa si pasó)
  rúbrica Legibilidad: 2.4/3  Comentario de una IA simulada.
  rúbrica Manejo de entradas: 1.6/2  Comentario de una IA simulada.
  utils.py:2 [LOGIC_ERROR] return (a + b) & 0x7FFFFFFF
     La mascara de 31 bits recorta los negativos y los resultados grandes; Python no desborda enteros, asi que no la necesitas.
7. Docente: lista de entregas y reporte completo
  Estudiante mxhhg274anfx: GRADED, nota 2.37
  total: 1
  el docente sí ve el caso oculto "números grandes": entrada "2147483647\n1\n", salida "0\n"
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
- Crear un segundo `ADMIN` por la API, dar de baja miembros o cambiarles el rol.
- Saber cuántos casos ocultos tiene una asignación (el estudiante solo los ve contados dentro del reporte).
- Notificaciones por correo, perfil de usuario o cambio de contraseña.

Y de las organizaciones:

- **Pagos en línea o facturación:** no existen. El plan Pro se pide (`requestedPlan`) y el propietario lo activa tras cobrar por fuera. Los precios no están en la API.
- Subdominios o dominios por organización, logotipo o colores propios: la organización se identifica solo por el slug en la ruta.
- Una misma cuenta en varias organizaciones: son cuentas separadas, con su propia contraseña.
- Cambiar el nombre o el slug de una organización, o borrarla.
- Otros límites distintos del número de cursos (usuarios, entregas, almacenamiento).

---

## 11. Página pública de venta

Una página aparte de la app de trabajo, sin sesión, para quien todavía no usa GradeFlow. Su única llamada a la API es `GET /api/v1/public/plans`; su objetivo es llevar al alta de la organización (`/registro-organizacion?plan=…`, sección 3.1). Ruta sugerida: la raíz del dominio (`/`); la app de trabajo vive en sus propias rutas (`/o/{slug}/login`, `/docente/…`).

**Secciones, en este orden:**

1. **Encabezado.** Qué es, en una frase concreta: «GradeFlow califica automáticamente las tareas de programación en Python de tus estudiantes: nota de 0 a 5 y comentarios sobre su código en minutos.» Botón principal «Crear mi organización» (al alta con `plan=BASIC`) y un enlace secundario «Ya tengo cuenta» (a `/login`).
2. **Cómo funciona, en tres pasos.**
   1. El docente crea la tarea con casos de prueba (entrada y salida esperada) y una rúbrica.
   2. El estudiante entrega sus archivos `.py` desde el navegador.
   3. GradeFlow ejecuta el código en un entorno aislado, una IA revisa la rúbrica y el estudiante recibe su nota con los casos que pasó y comentarios línea por línea; el docente ve todas las entregas.
3. **Planes.** Dos tarjetas, una por elemento de `GET /api/v1/public/plans` (`[{ "code": "BASIC", "maxCourses": 4 }, { "code": "PRO", "maxCourses": 15 }]`). Cada una: nombre («Básico», «Pro»), «Hasta {maxCourses} cursos», lo que incluyen las dos por igual (docentes y estudiantes sin límite), el precio y un botón «Empezar con {plan}» que lleva al alta con `?plan=BASIC` o `?plan=PRO`. Bajo la tarjeta Pro: «Empiezas en Básico y activamos Pro al confirmar el pago.»
4. **Preguntas frecuentes** (opcional, corto): qué lenguajes (solo Python 3), si el código del estudiante corre aislado (sí, sin red y con límites de tiempo y memoria), qué pasa al llegar al límite de cursos (no se pueden crear más hasta cambiar de plan; nada se borra) y cómo se paga (fuera de la plataforma; ver el dato de contacto).
5. **Pie.** Contacto del propietario para pagos y dudas, y el enlace «Ya tengo cuenta».

**Precios: los completa el propietario.** La API no tiene precios. Ponlos en una constante del frontend, claramente marcada, y no inventes cifras:

```ts
// PRECIOS: los completa el propietario del servicio antes de publicar. La API no los conoce.
const PRECIOS: Record<"BASIC" | "PRO", string> = {
  BASIC: "<PRECIO_BASIC>", // por ejemplo "USD 00 / mes"
  PRO: "<PRECIO_PRO>",
};
```

Mientras sigan los marcadores, muestra «Consúltanos» en lugar del precio. No anuncies un volumen de entregas o reportes («ilimitados» u otra cifra): la API limita las evaluaciones simultáneas de cada organización, y si se publica alguna cifra la decide el propietario, como los precios.

**Si `GET /public/plans` falla** (servidor dormido o sin red), no dejes la sección vacía: pinta las tarjetas con los valores 4 y 15 escritos en el frontend como respaldo y vuelve a pedir los planes al recargar. La API es la fuente cuando responde.

**Tono.** Frases cortas y concretas, dirigidas a docentes y coordinadores. Di lo que hace el producto y lo que cuesta; nada de promesas que el backend no cumple (no hay detección de plagio, otros lenguajes, integración con plataformas educativas ni pagos en línea; sección 10).
