# GradeFlow Backend

GradeFlow es una plataforma multi-tenant de evaluación automática de código. Esta rama implementa la **Fase 2: identidad, cursos, matrículas y vinculación segura de entregas** sobre el núcleo asíncrono y sandbox de la Fase 1, conforme a la arquitectura SaaS objetivo descrita en la [Wiki de GitHub](https://github.com/chronischer-zauderer/gradeflow/wiki).

El sistema autentica usuarios con JWT, aplica los roles `ADMIN`, `TEACHER` y `STUDENT`, permite crear cursos, matricular estudiantes mediante códigos de invitación, crear tareas y enviar código Python en JSON. Las entregas continúan procesándose de forma asíncrona mediante RabbitMQ y Docker.

## Estado actual

Implementado:

- Registro y login con BCrypt y JWT stateless.
- Cursos, matrículas y tareas con aislamiento por usuario y curso.
- API REST protegida para registrar y consultar entregas.
- Vinculación de cada submission con su estudiante autenticado.
- Persistencia en PostgreSQL mediante JPA y Flyway.
- Procesamiento asíncrono con RabbitMQ y `app-worker`.
- Ejecución de Python 3.14 en Docker sin red y con usuario no privilegiado.
- Límites de tiempo, salida, memoria, swap, CPU, procesos y escritura del sandbox.
- Pruebas unitarias, de integración con Testcontainers y del sandbox real cuando la imagen está disponible.

Fuera del alcance actual:

- Casos de prueba, calificación por rúbrica y reportes.
- Evaluación mediante IA y detección de plagio.
- Frontend, subida de archivos, almacenamiento externo y múltiples lenguajes.
- Despliegue productivo y escalabilidad horizontal.

## Requisitos

- Java 21. El proyecto declara un Gradle Toolchain 21; configura `JAVA_HOME` a un JDK 21 si tu entorno tiene varias versiones.
- Docker Engine o Docker Desktop con Docker Compose.
- Git.
- GNU Make es opcional; también se puede usar directamente `gradlew`.

Verifica el entorno con:

```bash
java -version
docker version
```

## Instalación rápida

Clona el repositorio mediante SSH o HTTPS:

```bash
git clone git@github.com:chronischer-zauderer/gradeflow.git
# o
git clone https://github.com/chronischer-zauderer/gradeflow.git
cd gradeflow
cp .env.example .env
```

En PowerShell:

```powershell
Copy-Item .env.example .env
```

Inicia PostgreSQL, RabbitMQ y Redis:

```bash
make infra-up
# alternativa: docker compose --env-file .env -f infra/docker-compose.yml up -d
```

Construye la imagen del sandbox:

```bash
docker build -t gradeflow-python-sandbox infra/sandbox-image/python
```

Compila el proyecto:

```bash
./gradlew clean build
# Windows: .\gradlew.bat clean build
# alternativa: make build
```

Ejecuta cada aplicación en una terminal separada:

```bash
make api       # app-api en http://localhost:8080
make worker    # app-worker, consumidor de RabbitMQ
```

## Arquitectura

El backend es un monolito modular con dos procesos desplegables:

```text
Cliente -> app-api -> PostgreSQL
                  -> RabbitMQ -> app-worker -> sandbox Docker
```

Módulos actuales:

| Módulo | Responsabilidad |
|---|---|
| `shared-kernel` | Tipos compartidos, cola y contratos SPI. |
| `identity` | Usuarios, roles, BCrypt y emisión/validación de JWT. |
| `assignments` | Cursos, matrículas, tareas y reglas de acceso. |
| `submissions` | Entregas, estados y autorización por matrícula/propiedad. |
| `sandbox-execution` | Puerto y adaptador Docker para ejecutar Python. |
| `evaluation-orchestrator` | Coordina sandbox, grading y feedback. |
| `app-api` | API HTTP, Flyway y publicación en RabbitMQ. |
| `app-worker` | Consumo de mensajes y procesamiento asíncrono. |

`grading`, `ai-evaluation` y `plagiarism` están preparados para fases posteriores. `grading` calcula la nota final y guarda el reporte; `ai-evaluation` revisa con DeepSeek y el worker no arranca sin `DEEPSEEK_API_KEY`.

## Sandbox y configuración

El worker lanza un contenedor efímero por entrega: recibe todos los archivos y entradas como JSON por stdin, `runner.py` ejecuta `main.py` una vez por entrada y devuelve un único JSON. El comando mantiene `--network none`, usuario `10001`, `--cap-drop ALL`, `no-new-privileges`, timeout y truncamiento de salida, y añade:

| Propiedad | Variable | Valor por defecto |
|---|---|---:|
| Proveedor | `SANDBOX_PROVIDER` | `docker` (o `railway`) |
| Token de proyecto Railway | `RAILWAY_SANDBOX_TOKEN` | vacío; obligatorio con `railway` |
| Entorno Railway | `RAILWAY_ENVIRONMENT_ID` | vacío; lo define Railway; obligatorio con `railway` |
| Imagen | `SANDBOX_IMAGE` | `gradeflow-python-sandbox` |
| Tiempo por caso | `SANDBOX_TEST_SECONDS` | `5` s |
| Tiempo por entrega | `SANDBOX_TOTAL_SECONDS` | `50` s |
| Resultado máximo | `SANDBOX_MAX_RESULT_BYTES` | `1048576` bytes |
| Memoria | `SANDBOX_MEMORY` | `256m` |
| Memoria + swap | `SANDBOX_MEMORY_SWAP` | `256m` |
| CPU | `SANDBOX_CPUS` | `0.5` |
| Procesos | `SANDBOX_PIDS_LIMIT` | `64` |
| Solo lectura | `SANDBOX_READ_ONLY` | `true` |
| Temporal | `SANDBOX_TMPFS` | `/tmp:rw,noexec,nosuid,size=64m` |
| Clave DeepSeek (obligatoria en el worker) | `DEEPSEEK_API_KEY` | sin valor |
| Modelo DeepSeek | `DEEPSEEK_MODEL` | `deepseek-flash` |
| URL base DeepSeek | `DEEPSEEK_BASE_URL` | `https://api.deepseek.com` |

Con `SANDBOX_PROVIDER=railway` (producción, donde no hay Docker) el worker crea una VM desechable de Railway por entrega, con red aislada, ejecuta el mismo `runner.py` como usuario `10001` sin red (`unshare -n`) y la destruye siempre al terminar; si falta `RAILWAY_SANDBOX_TOKEN` o `RAILWAY_ENVIRONMENT_ID`, el worker no arranca. La prueba real `RailwayLiveSandboxTest` solo corre con ambas variables exportadas.

Estos valores son adecuados para desarrollo local y deben revisarse antes de producción.

### Fallos, reintentos y reencolado

Si evaluar una entrega falla, el worker la reintenta en el mismo proceso hasta 3 intentos (esperas de 5 s y 20 s). Si todos fallan, la entrega queda `FAILED` y el mensaje pasa a la cola `submissions.evaluate.dlq` (visible en el panel de RabbitMQ, puerto `RABBITMQ_MANAGEMENT_PORT`). Si la API no logra publicar el mensaje, responde 503 y la entrega queda `FAILED`, así que el estudiante puede volver a entregar. El docente del curso (o un ADMIN) reencola con `POST /api/v1/submissions/{id}/retry`: acepta `FAILED`, `QUEUED` y `RUNNING`/`RETRYING` sin cambios en 15 minutos. `WORKER_CONCURRENCY` (por defecto `2`) fija los consumidores del worker.

Los brokers locales existentes conservan la cola anterior `gradeflow.submissions`: ya no se usa y se puede borrar. Las entregas cuyos mensajes estaban en esa cola, y las que quedaron `QUEUED` porque fallaron a la vez el broker y la base de datos, se recuperan con el endpoint de reencolado (`POST /api/v1/submissions/{id}/retry`).

### Caché de reportes

`GET /api/v1/submissions/{id}/report` guarda el reporte completo en Redis (`REDIS_URL`, por defecto `redis://localhost:6379`; `REDIS_PORT` para el contenedor) durante 1 h. Es solo caché: sin Redis la API sigue respondiendo desde PostgreSQL, y el worker no lo usa. A los estudiantes no se les envían los datos de los casos ocultos.

## Infraestructura local

| Servicio | Puerto | Credenciales por defecto |
|---|---:|---|
| PostgreSQL | `5432` | base/usuario/contraseña: `autograder` |
| RabbitMQ AMQP | `5672` | usuario/contraseña: `autograder` |
| RabbitMQ Management | `15672` | usuario/contraseña: `autograder` |
| API | `8080` | JWT Bearer en `/api/v1/**`, excepto `/api/v1/auth/**` |

Variables de seguridad:

| Variable | Valor local | Uso |
|---|---|---|
| `JWT_SECRET` | `gradeflow-local-development-secret-change-me-32` | Secreto HMAC de al menos 256 bits. |
| `JWT_EXPIRATION_MS` | `86400000` | Vigencia del token en milisegundos. |
| `TEACHER_SIGNUP_CODE` | `gradeflow-local-teacher-code` | Obligatorio. Código que debe enviarse como `teacherCode` para registrarse como profesor; si está vacío, nadie puede registrarse como profesor. |
| `CORS_ALLOWED_ORIGINS` | `http://localhost:3000` | Orígenes permitidos, separados por comas. Opcional. |

`JWT_SECRET` y `TEACHER_SIGNUP_CODE` son obligatorios: sin ellos la API no arranca. Si ya tienes un `.env` anterior, añade `TEACHER_SIGNUP_CODE` (cópialo de `.env.example`).

Comprueba el estado con:

```bash
docker compose --env-file .env -f infra/docker-compose.yml ps
```

La consola de RabbitMQ está disponible en `http://localhost:15672`.

## API activa

La migración de Flyway conserva una asignación demo histórica con el identificador `11111111-1111-1111-1111-111111111111`. Esa asignación no pertenece a un curso y se mantiene solo para compatibilidad con datos de Fase 1; las submissions nuevas de estudiantes deben usar una tarea creada dentro de un curso.

Registrar un profesor y guardar su token:

```bash
TEACHER_TOKEN=$(curl -s -X POST http://localhost:8080/api/v1/auth/register \
  -H 'Content-Type: application/json' \
  -d '{"email":"teacher@example.com","password":"Password123!","fullName":"Teacher One","role":"TEACHER","teacherCode":"gradeflow-local-teacher-code"}' | jq -r .accessToken)
```

Crear un curso:

```bash
curl -X POST http://localhost:8080/api/v1/courses \
  -H "Authorization: Bearer $TEACHER_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"name":"Algorithms","description":"Core"}'
```

La respuesta contiene `id` e `inviteCode`. Un estudiante debe registrarse, usar `POST /api/v1/courses/join` con ese código y crear una tarea como profesor antes de enviar una entrega.

Crear una tarea dentro del curso:

```bash
curl -X POST http://localhost:8080/api/v1/courses/<courseId>/assignments \
  -H "Authorization: Bearer $TEACHER_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"title":"Exercise 1","description":"Python exercise","language":"PYTHON"}'
```

El response contiene el `assignmentId` que debe utilizarse en el siguiente request.

Registrar una entrega autenticada:

```bash
curl -X POST http://localhost:8080/api/v1/assignments/<assignmentId>/submissions \
  -H "Authorization: Bearer $STUDENT_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"sourceCode":"print(\"Hola GradeFlow\")"}'
```

Respuesta: `202 Accepted` con `submissionId` y estado `QUEUED`.

Consultar una entrega:

```bash
curl -H "Authorization: Bearer $STUDENT_TOKEN" http://localhost:8080/api/v1/submissions/<submissionId>
```

Estados: `QUEUED`, `RUNNING`, `RETRYING`, `GRADED` y `FAILED`. El contrato completo está en [api-contract/openapi.yaml](api-contract/openapi.yaml) y la guía de integración en [docs/frontend-integration.md](docs/frontend-integration.md).

## Comandos

| Comando | Acción |
|---|---|
| `make build` | Compila todo el backend. |
| `make clean` | Elimina salidas de Gradle. |
| `make test` | Ejecuta todas las pruebas. |
| `make assemble` | Ensambla los artefactos sin ejecutar pruebas. |
| `make api` | Ejecuta `app-api`. |
| `make worker` | Ejecuta `app-worker`. |
| `make infra-up` | Inicia PostgreSQL y RabbitMQ. |
| `make infra-down` | Detiene los servicios sin borrar volúmenes. |

## Pruebas

```bash
./gradlew clean test
```

Las pruebas con Testcontainers requieren Docker. La prueba del sandbox real se omite si la imagen `gradeflow-python-sandbox` no está disponible. Para una prueba focalizada:

```bash
./gradlew :sandbox-execution:test
./gradlew :evaluation-orchestrator:test
```

## Troubleshooting

- **Java incorrecto:** configura `JAVA_HOME` a un JDK 21 y confirma con `java -version`.
- **No conecta a PostgreSQL o RabbitMQ:** ejecuta `docker compose --env-file .env -f infra/docker-compose.yml ps` y espera los healthchecks.
- **El worker no procesa:** confirma que `make worker` está ejecutándose y revisa RabbitMQ Management.
- **`401 Unauthorized`:** falta `Authorization: Bearer <token>` o el JWT expiró.
- **`403 Forbidden`:** el rol, curso, matrícula o propiedad de la entrega no permite la operación.
- **`409 Conflict`:** el correo ya existe o el estudiante ya está matriculado.
- **Falta la imagen del sandbox:** ejecuta de nuevo `docker build -t gradeflow-python-sandbox infra/sandbox-image/python`.
- **Puerto ocupado:** cambia `POSTGRES_PORT`, `RABBITMQ_PORT`, `RABBITMQ_MANAGEMENT_PORT` o `SERVER_PORT` en `.env`.
- **Datos locales obsoletos:** `docker compose --env-file .env -f infra/docker-compose.yml down -v` elimina también los volúmenes.

## Documentación

- [Arquitectura actual](docs/architecture.md)
- [Especificación de la Fase 1](docs/Fase1.md)
- [Integración frontend](docs/frontend-integration.md)
- [Contrato OpenAPI](api-contract/openapi.yaml)
- [Decisiones arquitectónicas](docs/adr)
- [Wiki de GitHub](https://github.com/chronischer-zauderer/gradeflow/wiki)
- [Reporte de cambios Fase 1 y SPI](docs/REPORTE_CAMBIOS_FASE1_SPI.md)
- [Reporte de cambios Fase 2](docs/REPORTE_CAMBIOS_FASE2_IDENTITY_COURSES.md)
- [Guía de pruebas dentro de Docker](docs/GUIA_EJECUCION_PRUEBAS_DOCKER.md)

## Licencia

Consulta [LICENSE](LICENSE).
