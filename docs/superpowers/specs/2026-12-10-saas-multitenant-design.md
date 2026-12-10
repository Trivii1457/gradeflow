# GradeFlow SaaS: organizaciones, planes y panel del propietario

Fecha: 2026-12-10. Parte del backend MVP ya desplegado en Railway (`docs/superpowers/specs/2026-12-08-backend-mvp-design.md`).

## 1. Intención

GradeFlow pasa a ser un servicio para varias instituciones a la vez. Cada **organización** tiene sus propios docentes, estudiantes, cursos, asignaciones, entregas y reportes, y nadie puede ver ni tocar datos de otra. La aplicación de trabajo (la "parte operativa") queda separada de una **página pública de venta** que explica el producto y ofrece los planes.

## 2. Decisiones del usuario

- Alta libre, sin cobro en línea: una organización se registra sola y elige plan. El cobro se hace por fuera y el propietario cambia el plan a mano.
- Planes: **Básico**, hasta 4 cursos por organización, y **Pro**, hasta 15.
- El propietario del servicio tiene un panel propio para verlo todo. Nadie más ve datos de varias organizaciones; el `ADMIN` actual pasa a administrar solo su organización.
- Los cambios señalados en la conversación son correctos: correo, códigos de invitación y código de docente pasan a ser por organización, los datos actuales van a una primera organización y el frontend, que está en otro repositorio, se cambia solo a través de su documento.

## 3. Objetivos, no objetivos y antiobjetivos

**Objetivos**
- Separación lógica en la base de datos: cada fila de datos de una organización lleva su `organization_id`.
- Sesión por organización: el token pertenece a una organización y solo da acceso a ella.
- Límite de cursos según el plan.
- Panel del propietario: organizaciones, planes, uso y suspensión.
- Documento del frontend actualizado, con la página de venta, el alta, el inicio de sesión por organización, la administración de la organización y el panel del propietario.
- Despliegue en Railway sin perder los datos actuales.

**No objetivos**: pagos en línea, facturación, dominios o subdominios por organización, personalización visual por organización, un mismo usuario en varias organizaciones con una sola cuenta, borrado de organizaciones, límites distintos al número de cursos.

**Antiobjetivos**: cualquier camino por el que una organización lea o modifique datos de otra; romper las cuentas y datos que ya están en producción.

## 4. Enfoques considerados

| Enfoque | Qué cambia | Coste y riesgo |
|---|---|---|
| A. Columna `organization_id` y filtrado en la aplicación | Cada consulta filtra por organización | El más simple, pero un olvido en una consulta filtra datos de otra organización |
| **B. A más aislamiento por fila en PostgreSQL (RLS)** | Además, la base de datos rechaza filas de otra organización aunque la aplicación se equivoque | Algo más de trabajo; requiere un rol de base de datos sin privilegios, porque Railway conecta como superusuario y un superusuario ignora RLS |
| C. Un esquema o una base por organización | Aislamiento físico | Migraciones por organización, conexiones múltiples y alta compleja; desproporcionado para el tamaño actual |

**Elegido: B** (decisión del controlador, ante la petición explícita de separación en la base de datos sin cruce de datos). El filtrado en la aplicación da los códigos correctos (404 para recursos de otra organización) y RLS es la red de seguridad.

## 5. Diseño

### 5.1 Modelo de datos (migración V7)

- `organizations`: `id`, `name`, `slug` (único, minúsculas, 3 a 40 caracteres `[a-z0-9-]`), `plan` (`BASIC` | `PRO`), `requested_plan` (nulo o `PRO`/`BASIC`), `teacher_code` (código de registro de docentes de esa organización), `active`, `created_at`.
- `organization_id` (NOT NULL, FK) en `users`, `courses`, `course_enrollments`, `assignments`, `submissions` y `reports`. La única excepción es el propietario: `users.organization_id` es nulo solo para el rol `PLATFORM_ADMIN`.
- Correo único **por organización**: `UNIQUE (organization_id, email)` y un índice único parcial para los correos sin organización.
- `courses.invite_code` sigue siendo único global (es aleatorio), pero unirse a un curso solo busca dentro de la organización del estudiante.
- Datos actuales: se crea la organización `GradeFlow Demo` con slug `demo`, plan `PRO` y un código de docente aleatorio, y todas las filas existentes pasan a ella. Los `ADMIN` existentes quedan como `ADMIN` de `demo`.

### 5.2 Roles

- `ADMIN`: administrador de su organización. Puede hacer lo que hacía dentro de su organización y además gestionar la organización.
- `TEACHER` y `STUDENT`: igual que hoy, dentro de su organización.
- `PLATFORM_ADMIN` (nuevo): el propietario. No pertenece a ninguna organización y solo usa el panel.

### 5.3 Sesión

- El token incluye `org` (id) y `orgSlug`; `AuthenticatedUser` lleva `organizationId`.
- `POST /api/v1/organizations` (público): crea la organización y su primer `ADMIN` y devuelve la sesión. Si se elige Pro, la organización empieza en Básico con `requestedPlan = PRO` hasta que el propietario lo active (decisión del controlador: sin cobro en línea, elegir Pro no puede dar Pro gratis).
- `POST /api/v1/auth/login`: lleva `organization` (slug), `email` y `password`.
- `POST /api/v1/auth/register`: lleva `organization`. `TEACHER` exige el `teacher_code` de esa organización. Registrarse como `ADMIN` o `PLATFORM_ADMIN` no está permitido.
- `POST /api/v1/auth/platform/login`: inicio de sesión del propietario, sin organización.
- Organización suspendida: no puede iniciar sesión ni registrarse, y el filtro rechaza sus tokens vigentes. La comprobación es una consulta por clave primaria en cada petición, sin caché.
- La variable global `TEACHER_SIGNUP_CODE` desaparece.

### 5.4 Planes

- `GET /api/v1/public/plans` (público): `BASIC` con 4 cursos y `PRO` con 15. Los precios no están en el backend: la página de venta los pone.
- Crear un curso cuando la organización ya tiene tantos cursos como permite su plan responde **402** `Plan BASIC allows at most 4 courses`.
- Bajar de plan no borra nada: los cursos existentes siguen y solo se impide crear más.

### 5.5 Administración de la organización (`ADMIN`)

- `GET /api/v1/organization`: nombre, slug, plan, plan solicitado, límite y uso de cursos, código de docentes y estado.
- `POST /api/v1/organization/teacher-code`: genera un código de docentes nuevo; el anterior deja de valer.
- `GET /api/v1/organization/members`: miembros, filtrables por rol.
- `PUT /api/v1/organization/plan-request`: solicita un cambio de plan al propietario.

### 5.6 Panel del propietario (`PLATFORM_ADMIN`)

- `GET /api/v1/platform/summary`: totales de organizaciones, usuarios, cursos y entregas, y organizaciones con un cambio de plan pendiente.
- `GET /api/v1/platform/organizations`: organizaciones con plan, plan solicitado, estado y uso (miembros por rol, cursos, entregas).
- `PUT /api/v1/platform/organizations/{id}/plan`: aplica un plan y borra la solicitud.
- `PUT /api/v1/platform/organizations/{id}/active`: suspende o reactiva una organización.
- La cuenta del propietario se crea al arrancar la API a partir de `PLATFORM_ADMIN_EMAIL` y `PLATFORM_ADMIN_PASSWORD`. Si ya existe y la contraseña cambió, se actualiza, así se puede rotar desde las variables.

### 5.7 Aislamiento

1. **Aplicación**: toda búsqueda por id también exige la organización del usuario, y un recurso de otra organización responde 404, como si no existiera. Las listas filtran por organización. Esto afecta a `CourseService`, `SubmissionService`, los reportes y las listas de entregas.
2. **Base de datos**: una migración crea el rol `gradeflow_tenant` (NOLOGIN, solo los permisos de datos que necesita) y políticas RLS `organization_id = current_setting('app.organization_id')::uuid` en las seis tablas. Al empezar cada transacción de una petición con usuario de organización, la API ejecuta `SET LOCAL ROLE gradeflow_tenant` y `set_config('app.organization_id', ..., true)`. Ambos ajustes son locales a la transacción, así que la conexión vuelve limpia al pool.
3. Fuera de ese contexto (alta, inicio de sesión, panel del propietario, worker, Flyway) se conecta como dueño de las tablas, que no está sujeto a RLS. Esas rutas filtran explícitamente por organización.

### 5.8 Worker

Guarda el reporte con la organización de la entrega. No usa contexto de organización: solo trabaja por id de entrega.

### 5.9 Documentos y frontend

- `docs/frontend-integration.md`: dos aplicaciones (página de venta y app de trabajo), alta de organización, inicio de sesión por organización (ruta sugerida `/o/{slug}/login`), pantallas del `ADMIN` de organización, panel del propietario, plan y límite, y los errores nuevos (402, organización suspendida o no encontrada). La página de venta: qué es GradeFlow, cómo funciona, los dos planes con su límite y la llamada al alta.
- `api-contract/openapi.yaml`, README, `docs/architecture.md` y `docs/deploy-railway.md` actualizados.
- `scripts/smoke.sh`: crea una organización propia y comprueba que otra organización no ve sus datos.

### 5.10 Despliegue

- Variables nuevas en `app-api`: `PLATFORM_ADMIN_EMAIL` y `PLATFORM_ADMIN_PASSWORD`. `TEACHER_SIGNUP_CODE` se elimina.
- La API y el worker se despliegan juntos desde el fork: el worker antiguo no conoce `reports.organization_id`, y las entregas que se evalúen en esa ventana se reintentan solas.
- Los usuarios de ejemplo siguen funcionando con la organización `demo`.

## 6. Lo que queda al constructor

Nombres de clases y paquetes, el mecanismo exacto para ejecutar los ajustes al empezar la transacción, el formato del código de docentes, la caché de organizaciones suspendidas y el reparto de los endpoints entre controladores. La regla: lo más simple que cumpla lo anterior, siguiendo las convenciones del código actual.
