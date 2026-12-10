# Despliegue en Railway

Guía para desplegar GradeFlow desde el panel de Railway. Servicios: Postgres, Redis, RabbitMQ, `app-api` y `app-worker`. Las dos aplicaciones salen del mismo `Dockerfile`; la variable `APP` elige cuál se construye.

> Los valores entre `<...>` son datos tuyos. La URL de producción de esta guía es un marcador: `https://<DOMINIO-DE-PRODUCCION>`. Sustitúyela por el dominio que genere Railway. El despliegue actual está en `https://app-api-production-7496eef8.up.railway.app`, desde la rama `feat/backend-mvp` del fork `Trivii1457/gradeflow`.

## 1. Requisitos previos

- Cuenta de Railway con método de pago (el sandbox usa VMs de Railway, que tienen costo) y una clave de DeepSeek con saldo.
- Railway no puede seleccionar el repositorio original, así que despliega desde tu propio fork. En GitHub: `Fork` y **desmarca** "Copy the `main` branch only" para copiar todas las ramas. Desde la terminal, con todas las ramas:

  ```bash
  gh repo fork chronischer-zauderer/gradeflow --clone=false
  git remote add fork https://github.com/<tu-usuario>/gradeflow.git
  git push fork --all
  ```

  Railway desplegará la rama que elijas en cada servicio (la que contenga el `Dockerfile`).
- En tu máquina: `bash`, `curl`, `jq` y `openssl` (Git Bash en Windows sirve) para generar secretos y ejecutar la prueba de humo.
- Un token de proyecto de Railway para el sandbox (ver `RAILWAY_SANDBOX_TOKEN` más abajo).

## 2. Secretos que debes generar

Genéralos antes de empezar y guárdalos en un gestor de contraseñas. No los pongas en el repositorio ni en el chat.

| Secreto | Cómo generarlo |
|---|---|
| `JWT_SECRET` | `openssl rand -base64 48` |
| `PLATFORM_ADMIN_PASSWORD` | `openssl rand -base64 24` (contraseña de la cuenta del propietario; de 8 a 72 bytes) |
| `PLATFORM_ADMIN_EMAIL` | no es secreto: el correo con el que entrarás al panel del propietario |
| `RABBITMQ_DEFAULT_PASS` | `openssl rand -hex 24` |
| `RABBITMQ_DEFAULT_USER` | un nombre fijo, por ejemplo `gradeflow` |
| `DEEPSEEK_API_KEY` | panel de DeepSeek, sección de claves |
| `RAILWAY_SANDBOX_TOKEN` | Railway: Project Settings, Tokens, crear un token de proyecto para el entorno `production` |

Las contraseñas de Postgres y Redis las genera Railway con la plantilla.

## 3. Crear los servicios (en este orden)

Crea un proyecto vacío y añade los servicios con `+ New`. Los nombres importan: las variables de referencia (`${{Servicio.VARIABLE}}`) usan el nombre exacto del servicio. Esta guía supone `Postgres`, `Redis`, `RabbitMQ`, `app-api` y `app-worker`.

### 3.1 Postgres y Redis

`+ New`, Database, `Add PostgreSQL` y `Add Redis`. Sus variables las crea Railway. Postgres lleva volumen propio; Redis es solo caché y no necesita backup.

### 3.2 RabbitMQ

`+ New`, Docker Image, `rabbitmq:3-management-alpine`. En el servicio:

- Volumen montado en `/var/lib/rabbitmq` (sin él se pierden las colas al reiniciar).
- **Sin dominio público**: solo se usa por la red privada.
- Variables:

| Variable | Valor |
|---|---|
| `RABBITMQ_DEFAULT_USER` | `gradeflow` |
| `RABBITMQ_DEFAULT_PASS` | el secreto generado |
| `RABBITMQ_NODENAME` | `rabbit@localhost` (el nombre fijo evita que RabbitMQ pierda sus datos cuando cambia el host del contenedor) |

### 3.3 app-api

`+ New`, GitHub Repo, tu fork, la rama a desplegar. En `Settings`:

- Builder: Dockerfile (Railway detecta el `Dockerfile` de la raíz).
- Healthcheck Path: `/actuator/health`.
- Networking: `Generate Domain` (dominio público). Railway inyecta `PORT` y la aplicación lo respeta.
- Config as code (`railway.json`) está en retirada: toda la configuración va en estos ajustes del servicio, no en un archivo del repositorio.

Variables (pestaña `Variables`; Railway pasa a Docker como argumento de construcción las que el `Dockerfile` declara con `ARG`, y solo `APP` está declarada: ningún secreto entra en la imagen):

| Variable | Valor |
|---|---|
| `APP` | `app-api` |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://${{Postgres.PGHOST}}:${{Postgres.PGPORT}}/${{Postgres.PGDATABASE}}` |
| `SPRING_DATASOURCE_USERNAME` | `${{Postgres.PGUSER}}` |
| `SPRING_DATASOURCE_PASSWORD` | `${{Postgres.PGPASSWORD}}` |
| `RABBITMQ_HOST` | `${{RabbitMQ.RAILWAY_PRIVATE_DOMAIN}}` |
| `RABBITMQ_PORT` | `5672` |
| `RABBITMQ_USER` | `${{RabbitMQ.RABBITMQ_DEFAULT_USER}}` |
| `RABBITMQ_PASSWORD` | `${{RabbitMQ.RABBITMQ_DEFAULT_PASS}}` |
| `REDIS_URL` | `${{Redis.REDIS_URL}}` |
| `JWT_SECRET` | el secreto generado |
| `PLATFORM_ADMIN_EMAIL` | el correo del propietario |
| `PLATFORM_ADMIN_PASSWORD` | el secreto generado |
| `CORS_ALLOWED_ORIGINS` | origen(es) del frontend separados por comas, por ejemplo `https://gradeflow-frontend-production.up.railway.app,http://localhost:3000` |

`APP` falta o vale otra cosa: la construcción falla con `build argument APP must be app-api or app-worker`. `JWT_SECRET` ausente: la aplicación no arranca y el log nombra la variable (`Could not resolve placeholder '...'`). `PLATFORM_ADMIN_EMAIL` y `PLATFORM_ADMIN_PASSWORD` van juntas: con solo una, con un correo no válido o con una contraseña fuera de 8 a 72 bytes la API no arranca y el log dice cuál (`Set both PLATFORM_ADMIN_EMAIL and PLATFORM_ADMIN_PASSWORD, or neither`, `PLATFORM_ADMIN_EMAIL is not a valid email address`, `PLATFORM_ADMIN_PASSWORD must be 8 to 72 bytes long`); sin ninguna de las dos arranca sin cuenta de propietario. `TEACHER_SIGNUP_CODE` ya no existe: si sigue definida de una versión anterior, bórrala (se ignora).

### 3.4 app-worker

Mismo repositorio y rama, **sin dominio**. Variables:

| Variable | Valor |
|---|---|
| `APP` | `app-worker` |
| `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | los mismos que `app-api` |
| `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_USER`, `RABBITMQ_PASSWORD` | los mismos que `app-api` |
| `DEEPSEEK_API_KEY` | la clave de DeepSeek |
| `SANDBOX_PROVIDER` | `railway` |
| `RAILWAY_SANDBOX_TOKEN` | el token de proyecto |

`RAILWAY_ENVIRONMENT_ID` lo define Railway solo. Si falta una variable obligatoria el worker se detiene nombrándola. El worker no aplica Flyway: necesita que `app-api` ya haya creado el esquema.

## 4. Desplegar

Orden obligatorio:

1. Postgres, Redis y RabbitMQ en estado `Active`.
2. `app-api`: al arrancar aplica las migraciones de Flyway. Espera a que el healthcheck pase.
3. `app-worker`, enseguida: valida el esquema al arrancar, así que necesita que la API ya haya migrado.

Si despliegas el worker antes, falla con `missing table [...]` o `missing column [...]` hasta que la API haya migrado; basta con redesplegarlo después. Los dos servicios se despliegan solos con cada push a la rama, a la vez: si el worker cae así, redespliégalo cuando el healthcheck de la API esté en verde.

La migración V8 crea el rol de base de datos `gradeflow_tenant` (seguridad por filas, ver [arquitectura](architecture.md#organizaciones-y-aislamiento)), así que el usuario de `SPRING_DATASOURCE_USERNAME` debe poder hacer `CREATE ROLE`. El usuario `postgres` que crea la plantilla de Railway puede; si usas otro usuario sin ese permiso, Flyway falla con `permission denied to create role`.

**Cuenta del propietario.** Con `PLATFORM_ADMIN_EMAIL` y `PLATFORM_ADMIN_PASSWORD` definidas, `app-api` crea la cuenta al arrancar. Entra con `POST /api/v1/auth/platform/login` (`{ "email", "password" }`) o desde la pantalla del propietario del frontend (`/plataforma/login`); el login de organizaciones no la acepta.

### 4.1 Actualizar a la versión con organizaciones (una sola vez)

Pasa de la versión sin organizaciones a la 1.1.0 sin perder datos:

1. Toma un backup manual de Postgres (sección 10). Las migraciones no se deshacen.
2. Prepara los valores del propietario y compruébalos antes de desplegar: `PLATFORM_ADMIN_EMAIL` y `PLATFORM_ADMIN_PASSWORD` van las dos, y la contraseña debe tener de 8 a 72 **bytes** (`printf '%s' '<contraseña>' | wc -c`; una letra con tilde cuenta 2). Un valor inválido impide arrancar a la API nueva.
3. Sube primero el commit nuevo a tu fork (push o `Sync fork` en GitHub, en la rama que despliegan los servicios). **No guardes ni apliques variables antes:** el commit anterior todavía necesita `TEACHER_SIGNUP_CODE`, y aplicar variables redespliega el commit que esté en la rama. Railway agrupa los cambios de variables en un cambio pendiente (staged) hasta que pulsas `Deploy`: en `app-api` haz en ese mismo cambio las tres ediciones (borra `TEACHER_SIGNUP_CODE`, añade `PLATFORM_ADMIN_EMAIL` y `PLATFORM_ADMIN_PASSWORD`) y aplícalo cuando el commit nuevo ya esté en el fork. Si el push ya desplegó la versión nueva con las variables viejas no pasa nada: arranca sin propietario e ignora `TEACHER_SIGNUP_CODE`; aplica el cambio pendiente a continuación.
4. Espera el healthcheck de `app-api` (aplica V7 y V8). **Flyway confirma V7 y V8 antes de que la aplicación termine de arrancar:** si la API nueva no pasa el healthcheck, Railway sigue sirviendo la versión anterior sobre el esquema nuevo, y esa versión no puede escribir en él (500 al registrarse, al crear cursos y al entregar). Corrige la causa (logs, sección 12) y redespliega la versión nueva enseguida; volver al código anterior no sirve (sección 8).
5. El worker también se despliega solo con el push. Si cayó por validación del esquema (`missing table [...]`, `missing column [...]`) porque arrancó antes de que la API migrara, redespliégalo cuando la API esté sana. El worker anterior no conoce `reports.organization_id`, así que una entrega que evalúe en ese intervalo falla al guardar y se reintenta; si agota los intentos queda `FAILED` y el docente la reencola.
6. Avisa a los usuarios: **todas las sesiones dejan de valer** (los tokens anteriores no llevan organización y reciben 401) y deben iniciar sesión otra vez en la organización `demo` (ruta `/o/demo/login` del frontend). Todos los datos y usuarios existentes, incluidos los de ejemplo, están en `demo`, con plan `PRO`; los `ADMIN` existentes son `ADMIN` de `demo`.
7. El código de docentes de `demo` lo generó la migración. Su `ADMIN` debe generar uno nuevo (`POST /api/v1/organization/teacher-code`, o el botón de su pantalla) antes de repartirlo.
8. Ejecuta la prueba de humo (sección 5) y entra al panel del propietario.

## 5. Comprobar con la prueba de humo

Desde tu máquina:

```bash
bash scripts/smoke.sh https://<DOMINIO-DE-PRODUCCION>
```

No necesita ningún código ni secreto: da de alta una organización nueva, lee su código de docentes con `GET /api/v1/organization`, registra docente y estudiante en ella y recorre el flujo. Al final da de alta una segunda organización y comprueba que su `ADMIN` recibe 404 en la entrega y el reporte de la primera, y que el curso de la primera no aparece en su `GET /api/v1/courses`.

Se invoca con `bash` porque el bit de ejecución se puede perder al clonar o editar desde Windows.

Espera hasta 180 s la calificación y termina con `OK`. Si la primera entrega ya está calificada cuando se envía la segunda, avisa de que no pudo comprobar la regla de una entrega en curso y sigue. En un fallo imprime el paso, el estado HTTP y el detalle del error; nunca tokens ni contraseñas. Crea en cada ejecución dos organizaciones `smoke-...` (plan `BASIC`), sus usuarios `smoke-...@example.com` y un curso; quedan visibles en el panel del propietario y se pueden suspender desde él. No hay endpoint para borrarlas.

Además, comprueba a mano:

- En Railway no quedan VMs de sandbox activas (el worker las destruye al terminar cada entrega).
- La cola `submissions.evaluate.dlq` está vacía (sección 9).
- Los logs de `app-api` y `app-worker` no contienen secretos.

## 6. Crear otro ADMIN de una organización por SQL

Cada organización nace con un `ADMIN`, el que la dio de alta. No hay endpoint para crear otro. Registra al usuario como estudiante en esa organización y asciéndelo. En Railway: `Postgres`, `Data`, `Query` (o `railway connect Postgres`). El correo solo es único dentro de una organización, así que filtra también por el slug:

```sql
UPDATE users SET role = 'ADMIN'
WHERE email = '<correo>' AND organization_id = (SELECT id FROM organizations WHERE slug = '<slug>');
```

El usuario debe volver a iniciar sesión para recibir un token con el nuevo rol. No conviertas a nadie en `PLATFORM_ADMIN` por SQL: esa cuenta sale de las variables (sección 4).

## 7. Rotar secretos

Cambia la variable en el servicio y redespliega (Railway lo propone al guardar).

| Secreto | Efecto y pasos |
|---|---|
| `JWT_SECRET` | Invalida todas las sesiones; todos deben iniciar sesión de nuevo. Redespliega `app-api`. |
| `PLATFORM_ADMIN_PASSWORD` | Cambia la variable y redespliega `app-api`: al arrancar actualiza la contraseña de la cuenta. Los tokens ya emitidos siguen valiendo hasta que expiran. |
| `PLATFORM_ADMIN_EMAIL` | Cambiar el correo **no** renombra la cuenta: crea una segunda cuenta de propietario. Borra la anterior a mano: `DELETE FROM users WHERE role = 'PLATFORM_ADMIN' AND email = '<correo anterior>';`. Vaciar las dos variables **no** borra la cuenta existente: sigue entrando con su última contraseña. Borrar la fila tampoco cierra sus sesiones (sus tokens valen hasta que expiran); si la cuenta estuvo comprometida, rota además `JWT_SECRET` (todos los usuarios vuelven a iniciar sesión). |
| Código de docentes | Es de cada organización y lo regenera su `ADMIN` (`POST /api/v1/organization/teacher-code`). El anterior deja de valer al instante; los docentes ya registrados no se ven afectados. |
| Contraseña de Postgres | Usa el botón `Regenerate` del servicio Postgres (pestaña `Config`, sección `Connection`, ver databases/database-view en la documentación de Railway): es la vía soportada, porque cambiarla a mano solo cambia uno de los dos lados. La contraseña anterior deja de funcionar de inmediato para todo lo que tenga una copia, así que `app-api` y `app-worker` fallan hasta que los redespliegues (`Redeploy`) para que tomen el nuevo valor de las variables de referencia. Hay un corte breve. |
| `RABBITMQ_DEFAULT_PASS` | Cambiar la variable no basta: RabbitMQ solo la lee la primera vez que crea el usuario. Ejecuta en el servicio `rabbitmqctl change_password <usuario> <nueva>`, actualiza la variable y redespliega API y worker. Los mensajes en cola se conservan. |
| `DEEPSEEK_API_KEY` | Crea una clave nueva, actualiza `app-worker`, redespliega y revoca la anterior. Las entregas en curso pueden fallar y reintentar. |
| `RAILWAY_SANDBOX_TOKEN` | Crea otro token de proyecto, actualiza `app-worker`, redespliega y elimina el token anterior. |

## 8. Volver a una versión anterior

- **Solo código, sin migraciones nuevas entre versiones:** en cada servicio, `Deployments`, el despliegue bueno anterior, `Redeploy`. Despliega `app-api` y `app-worker` a la misma versión.
- **Flyway no deshace nada.** Las migraciones aplicadas quedan aplicadas y el esquema nuevo no vuelve atrás por revertir el código. Algunas son destructivas (V5 elimina `source_code`; V6 elimina `compilation_results`), así que una versión anterior que dependa de esas columnas no funcionará con el esquema nuevo. Tampoco se puede volver a la versión sin organizaciones sobre el esquema de V7 y V8: sus inserciones no llevan `organization_id`, que es obligatorio. Si una migración nueva salió mal, restaura el backup de Postgres tomado antes del despliegue (sección 10) y despliega el código anterior.
- Antes de cualquier despliegue que incluya una migración nueva, toma un backup manual.
- Flyway valida las migraciones ya aplicadas: no edites una migración publicada, añade una nueva.

## 9. Cola de mensajes fallidos (DLQ)

Una entrega que falla 3 veces queda `FAILED` y su mensaje pasa a `submissions.evaluate.dlq`. RabbitMQ no tiene dominio público; usa una terminal en el servicio (`railway ssh` con el CLI, o la consola del servicio):

```bash
rabbitmqctl list_queues name messages
rabbitmqctl purge_queue submissions.evaluate.dlq   # solo después de reencolar
```

Para reencolar, el docente del curso o un ADMIN llama a `POST /api/v1/submissions/{id}/retry` (acepta `FAILED`, `QUEUED` y `RUNNING`/`RETRYING` sin cambios en 15 minutos). Publica un mensaje nuevo; los de la DLQ no se reenvían solos, así que vacía la cola cuando termines. Antes de reencolar en masa, averigua la causa (sección 11): cada intento llama a DeepSeek, que cobra.

## 10. Backups

- En el servicio Postgres, pestaña `Backups`: activa los backups programados (diarios, y semanales si tu plan lo permite) y toma uno manual antes de cada despliegue con migraciones. La disponibilidad depende del plan de Railway.
- Prueba una restauración al menos una vez, en un entorno de pruebas, antes de necesitarla.
- Opcional: `pg_dump` periódico desde tu máquina con la URL pública de la base de datos, guardado fuera de Railway.
- RabbitMQ conserva las colas en su volumen; Redis es solo caché y se puede perder.

## 11. Límites de gasto

- **Railway:** en la página `Usage` del workspace, botón `Set Usage Limits`: define una alerta por correo personalizada y un límite duro para `Compute Usage`. Al alcanzar el límite duro los servicios quedan fuera de línea, incluida la API. Revisa el consumo de las VMs del sandbox tras la primera semana.
- **DeepSeek:** el servicio es de saldo prepagado; carga una cantidad acotada y no activas recarga automática. Cada entrega con reintentos consume hasta 3 llamadas.
- **Por organización:** cualquiera puede dar de alta una organización gratis, así que `app-api` limita las entregas en curso (`QUEUED`, `RUNNING` o `RETRYING`) de cada organización a `MAX_IN_PROGRESS_PER_ORGANIZATION` (30 si no la defines); por encima la entrega recibe 429. Si una organización abusa, suspéndela desde el panel del propietario: sus entregas pendientes ya no se evalúan (sección 12).

## 12. Qué mirar cuando algo falla

| Síntoma | Dónde mirar |
|---|---|
| La construcción falla con `APP must be ...` | Falta o está mal la variable `APP` del servicio. |
| `app-api` no arranca | Logs del despliegue: `Could not resolve placeholder 'X'` indica la variable que falta; error de Flyway indica un problema de migración o de la conexión a Postgres. |
| Healthcheck en rojo | `/actuator/health` depende de Postgres y RabbitMQ: revisa `RABBITMQ_*` y `SPRING_DATASOURCE_*` y que apunten al dominio privado. |
| `smoke.sh` se queda en `QUEUED` y expira | `app-worker` no está corriendo o no conecta a RabbitMQ; revisa sus logs. |
| `smoke.sh` termina en `FAILED` | Logs de `app-worker` (sandbox, token, clave de DeepSeek) y la DLQ. |
| El worker dice `RAILWAY_SANDBOX_TOKEN is required` | Falta `RAILWAY_SANDBOX_TOKEN` (o `RAILWAY_ENVIRONMENT_ID`) con `SANDBOX_PROVIDER=railway`. |
| Error CORS en el navegador | `CORS_ALLOWED_ORIGINS` debe contener exactamente el origen del frontend (esquema y sin barra final). |
| `401` tras un despliegue | Se rotó `JWT_SECRET`, o es el primer despliegue con organizaciones (los tokens anteriores no llevan organización): iniciar sesión de nuevo. |
| `app-api` no arranca con `PLATFORM_ADMIN_...` en el log | Falta una de las dos variables del propietario o su valor no es válido (sección 3.3). |
| Flyway falla en V8 con `permission denied to create role` | El usuario de la base de datos no puede crear roles; usa el usuario `postgres` de Railway (sección 4). |
| Un usuario no puede entrar y recibe `Organization is suspended` | El propietario suspendió su organización; se reactiva desde el panel (`PUT /api/v1/platform/organizations/{id}/active`). |
| Entregas de una organización suspendida terminan en `FAILED` | Suspender detiene las evaluaciones pendientes: el worker marca `FAILED` cada entrega de esa organización sin llamar al sandbox ni a DeepSeek y lo anota en el log (`Submission <id> failed: its organization is suspended`). Tras reactivarla, el docente del curso o un `ADMIN` las reencola con `POST /api/v1/submissions/{id}/retry`. |
| Una entrega recibe 429 `Your organization has too many submissions being evaluated...` | La organización alcanzó `MAX_IN_PROGRESS_PER_ORGANIZATION` (sección 11); se libera a medida que el worker termina. |
| Un docente no puede registrarse: `Invalid teacher signup code` | El código es por organización; el `ADMIN` puede haberlo regenerado. |
| Gasto inesperado | VMs de sandbox sin destruir, o reencolados en bucle hacia DeepSeek. |
