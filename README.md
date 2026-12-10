# GradeFlow Backend 

GradeFlow califica código Python automáticamente para varias instituciones a la vez. Cada organización (un colegio, una universidad) se da de alta sola, elige un plan y tiene sus propios usuarios y datos. Un docente crea cursos y asignaciones con casos de prueba y rúbrica; un estudiante entrega uno o varios archivos `.py`; un worker los ejecuta en un sandbox, una IA (DeepSeek) evalúa la rúbrica y la API entrega una nota de 0 a 5 con reporte y anotaciones por línea.

## Estado actual

El backend del MVP está completo y listo para desplegarse en Railway:

- Organizaciones: alta pública (`POST /api/v1/organizations`), login y registro por organización (su `slug`), código de docentes propio de cada organización y planes `BASIC` (4 cursos) y `PRO` (15 cursos). Sin cobro en línea: elegir Pro deja una solicitud que el propietario aplica.
- Aislamiento entre organizaciones en dos capas: la aplicación responde 404 a lo ajeno y PostgreSQL lo impone con seguridad por filas (RLS). Detalle en [docs/architecture.md](docs/architecture.md#organizaciones-y-aislamiento).
- Registro y login con JWT; roles `ADMIN` (administra su organización), `TEACHER`, `STUDENT` y `PLATFORM_ADMIN` (el propietario del servicio, con su panel en `/api/v1/platform/**`).
- Cursos con código de invitación, matrículas y asignaciones con casos de prueba (visibles y ocultos), rúbrica y peso de las pruebas.
- Entregas de varios archivos, una en curso por usuario y asignación y un máximo de entregas en curso por organización; lista paginada con la nota final.
- Evaluación asíncrona (RabbitMQ y `app-worker`): sandbox Docker en local o VMs de Railway en producción, revisión por IA, nota y reporte con anotaciones. Reintentos, cola de mensajes fallidos y reencolado por el docente.
- Reporte en caché (Redis, opcional), errores `application/problem+json` y CORS configurable.

Fuera del alcance: otros lenguajes, ZIP o repositorios Git, detección de plagio, rate limiting, SSE y refresh tokens ([lista completa](docs/frontend-integration.md#10-lo-que-el-backend-no-hace)). El frontend no está en este repositorio.

## Requisitos

- Java 21 (el proyecto declara un Gradle Toolchain 21; configura `JAVA_HOME` si tienes varias versiones).
- Docker Engine o Docker Desktop con Compose.
- Git. GNU Make es opcional: también sirve `./gradlew`.

## Inicio rápido en local

```bash
git clone https://github.com/chronischer-zauderer/gradeflow.git
cd gradeflow
cp .env.example .env                                   # PowerShell: Copy-Item .env.example .env
make infra-up                                          # PostgreSQL, RabbitMQ y Redis
docker build -t gradeflow-python-sandbox infra/sandbox-image/python
make api                                               # app-api en http://localhost:8080
make worker                                            # app-worker; exige DEEPSEEK_API_KEY en .env
```

`make infra-up` usa los valores por defecto; si cambiaste puertos o credenciales en `.env`, usa `docker compose --env-file .env -f infra/docker-compose.yml up -d`. Sin `make`, ejecuta `./gradlew :app-api:bootRun` y `./gradlew :app-worker:bootRun`.

Comprueba la instancia completa con la prueba de humo (necesita `bash`, `curl` y `jq`, y el worker corriendo); imprime `OK` si todo pasa. No pide ningún código: da de alta dos organizaciones nuevas, recorre el flujo en la primera y comprueba que la segunda no ve sus datos.

```bash
bash scripts/smoke.sh http://localhost:8080
```

**Cuenta del propietario.** Define `PLATFORM_ADMIN_EMAIL` y `PLATFORM_ADMIN_PASSWORD` en `.env` (o en el entorno) y reinicia la API: la crea al arrancar. Inicia sesión con `POST /api/v1/auth/platform/login` (`{ "email", "password" }`), no con el login de las organizaciones.

**Actualizar desde la versión sin organizaciones.** La API aplica las migraciones V7 y V8 al arrancar: los datos y usuarios existentes pasan a la organización `demo` (plan `PRO`) y todos los tokens anteriores dejan de valer (401), así que hay que iniciar sesión otra vez con la organización `demo`. Su código de docentes lo generó la migración: su `ADMIN` debe crear uno nuevo con `POST /api/v1/organization/teacher-code` antes de repartirlo.

## Variables de entorno

Se leen del entorno o de `../.env`. [`.env.example`](.env.example) trae los valores locales completos, incluidos los puertos del Compose. En producción las define Railway ([guía](docs/deploy-railway.md)).

| Variable | Usada por | Por defecto | Descripción |
|---|---|---|---|
| `JWT_SECRET` | api | **obligatoria** | Secreto HMAC de al menos 32 bytes. Sin ella la API no arranca. |
| `PLATFORM_ADMIN_EMAIL`, `PLATFORM_ADMIN_PASSWORD` | api | vacías | Cuenta del propietario (`PLATFORM_ADMIN`). Las dos o ninguna: si solo hay una, el correo no es válido o la contraseña no tiene de 8 a 72 bytes, la API no arranca. Al arrancar crea la cuenta si falta y, si la contraseña cambió, la actualiza. Cambiar el correo crea **otra** cuenta de propietario: borra la anterior a mano (SQL). Vacías: no se crea ninguna cuenta, pero vaciarlas **no** borra una cuenta que ya existe: sigue entrando con su última contraseña. Borrar la fila del propietario tampoco cierra sus sesiones; si la cuenta estuvo comprometida, rota además `JWT_SECRET` (todos los usuarios vuelven a iniciar sesión). |
| `JWT_EXPIRATION_MS` | api | `86400000` | Vigencia del token (24 h). |
| `TEACHER_SIGNUP_CODE` | — | — | **Eliminada.** Cada organización tiene su código de docentes, que su `ADMIN` ve y regenera. Si sigue definida, se ignora. |
| `CORS_ALLOWED_ORIGINS` | api | `http://localhost:3000` | Orígenes del frontend, separados por comas. |
| `MAX_IN_PROGRESS_PER_ORGANIZATION` | api | `30` | Entregas `QUEUED`, `RUNNING` o `RETRYING` que una organización puede tener a la vez; por encima la entrega recibe 429. Acota el gasto en sandbox y DeepSeek. |
| `PORT` / `SERVER_PORT` | api | `8080` | Puerto HTTP. Railway define `PORT`. |
| `SPRING_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD` | api, worker | PostgreSQL local | Base de datos. Solo la API migra con Flyway. |
| `RABBITMQ_HOST`, `_PORT`, `_USER`, `_PASSWORD` | api, worker | RabbitMQ local | Cola de evaluaciones. |
| `REDIS_URL` | api | `redis://localhost:6379` | Caché de reportes; sin Redis la API sigue funcionando. |
| `DEEPSEEK_API_KEY` | worker | **obligatoria** | Clave de DeepSeek. Sin ella el worker no arranca. |
| `DEEPSEEK_MODEL`, `DEEPSEEK_BASE_URL` | worker | `deepseek-flash`, `https://api.deepseek.com` | Modelo y endpoint de la IA. |
| `WORKER_CONCURRENCY` | worker | `2` | Evaluaciones simultáneas. |
| `SANDBOX_PROVIDER` | worker | `docker` | `docker` (local, CI) o `railway` (producción). |
| `RAILWAY_SANDBOX_TOKEN`, `RAILWAY_ENVIRONMENT_ID` | worker | vacías | Obligatorias con `SANDBOX_PROVIDER=railway`. |
| `SANDBOX_*` | worker | ver `.env.example` | Imagen y límites del sandbox: 5 s por caso, 50 s por entrega, 256 MB, 0.5 CPU, 64 procesos. |

## Más información

- Arquitectura y flujo de una evaluación: [docs/architecture.md](docs/architecture.md).
- Cómo construir el frontend: [docs/frontend-integration.md](docs/frontend-integration.md), con el contrato en [api-contract/openapi.yaml](api-contract/openapi.yaml).
- Despliegue en Railway: [docs/deploy-railway.md](docs/deploy-railway.md).

## Comandos y pruebas

| Comando | Acción |
|---|---|
| `make build` | Compila y prueba todo el backend. |
| `make test` | Ejecuta las pruebas. |
| `make assemble` | Ensambla los artefactos sin pruebas. |
| `make api`, `make worker` | Ejecuta `app-api` o `app-worker`. |
| `make infra-up`, `make infra-down` | Inicia o detiene PostgreSQL, RabbitMQ y Redis (sin borrar volúmenes). |

Las pruebas de integración usan Testcontainers y necesitan Docker; las del sandbox real se omiten si falta la imagen `gradeflow-python-sandbox`. Para una prueba focalizada: `./gradlew :sandbox-execution:test`.

## Problemas frecuentes

- **Java incorrecto:** configura `JAVA_HOME` a un JDK 21 y confirma con `java -version`.
- **No conecta a PostgreSQL, RabbitMQ o Redis:** `docker compose --env-file .env -f infra/docker-compose.yml ps` y espera los healthchecks.
- **El worker no procesa:** confirma que `make worker` corre y revisa RabbitMQ en `http://localhost:15672`. Los mensajes fallidos van a la cola `submissions.evaluate.dlq`; el docente reencola la entrega con `POST /api/v1/submissions/{id}/retry`.
- **El navegador dice *blocked by CORS policy*:** añade el origen del frontend a `CORS_ALLOWED_ORIGINS`.
- **Puerto ocupado:** cambia `POSTGRES_PORT`, `RABBITMQ_PORT`, `RABBITMQ_MANAGEMENT_PORT`, `REDIS_PORT` o `SERVER_PORT` en `.env`.
- **Datos locales obsoletos:** `docker compose --env-file .env -f infra/docker-compose.yml down -v` también borra los volúmenes.

## Documentación

- [Arquitectura](docs/architecture.md)
- [Integración con el frontend](docs/frontend-integration.md)
- [Contrato OpenAPI](api-contract/openapi.yaml)
- [Despliegue en Railway](docs/deploy-railway.md)
- [Diseño del backend MVP](docs/superpowers/specs/2026-12-08-backend-mvp-design.md)
- [Decisiones arquitectónicas](docs/adr)
- [Wiki de GitHub](https://github.com/chronischer-zauderer/gradeflow/wiki)
- Histórico: [Fase 1](docs/Fase1.md), [reporte Fase 1](docs/REPORTE_CAMBIOS_FASE1_SPI.md) y [reporte Fase 2](docs/REPORTE_CAMBIOS_FASE2_IDENTITY_COURSES.md)

## Licencia

Consulta [LICENSE](LICENSE).
