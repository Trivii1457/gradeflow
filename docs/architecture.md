# Arquitectura del backend

GradeFlow es un monolito modular con dos aplicaciones desplegables que comparten PostgreSQL:

- `app-api` expone la API REST, autentica con JWT, ejecuta las migraciones de Flyway y publica en RabbitMQ.
- `app-worker` consume la cola, evalúa cada entrega y guarda el resultado. No expone HTTP.

Redis solo guarda en caché los reportes ya calificados; sin Redis la API lee de PostgreSQL. El esquema completo de decisiones está en el [diseño del MVP](superpowers/specs/2026-12-08-backend-mvp-design.md) y en los [ADR](adr).

## Módulos

Gradle declara qué módulo puede depender de cuál: las aplicaciones ensamblan módulos y las reglas de negocio viven en los módulos.

| Módulo | Responsabilidad |
|---|---|
| `shared-kernel` | Roles, errores de negocio, nombres de colas y contratos compartidos (`TestCase`, `Criterion`, `Report`, `Annotation`...). |
| `identity` | Usuarios, BCrypt y emisión y validación de JWT. |
| `assignments` | Cursos, matrículas, asignaciones, casos de prueba, rúbrica y reglas de acceso. |
| `submissions` | Entregas, validación de archivos, estados y reencolado. |
| `sandbox-execution` | Puerto `SandboxExecutor`, sus dos proveedores y `runner.py`. |
| `ai-evaluation` | Revisión por DeepSeek: valida la rúbrica y las anotaciones que devuelve. |
| `grading` | Cálculo de la nota (0 a 5) y persistencia del reporte. |
| `evaluation-orchestrator` | Flujo del worker: sandbox, comparación de salidas, IA, nota y reporte. |
| `app-api`, `app-worker` | Las dos aplicaciones. |

`plagiarism` es un módulo vacío reservado; no hay detección de plagio.

## Flujo de una evaluación

```mermaid
sequenceDiagram
    participant F as Frontend
    participant A as app-api
    participant DB as PostgreSQL
    participant Q as RabbitMQ
    participant W as app-worker
    participant S as Sandbox
    participant AI as DeepSeek
    F->>A: POST /assignments/{id}/submissions
    A->>DB: guarda la entrega QUEUED
    A->>Q: publica el id
    A-->>F: 202 QUEUED
    Q->>W: entrega el mensaje
    W->>DB: RUNNING
    W->>S: archivos y entradas de los casos
    S-->>W: salida de cada caso
    W->>W: compara con la salida esperada
    W->>AI: enunciado, rúbrica, código y resultados
    AI-->>W: puntajes y anotaciones
    W->>DB: reporte y GRADED (una transacción)
    F->>A: GET /submissions/{id} (polling)
    F->>A: GET /submissions/{id}/report
```

La salida esperada nunca entra al sandbox, así que el código del estudiante no puede leerla. A la IA no se le envían nombre, correo ni ids, y de los casos ocultos solo el nombre y si pasaron. Cada cambio de estado se confirma por separado, así que `RUNNING` es visible desde la API.

## Estados de una entrega

`QUEUED` → `RUNNING` → `GRADED`. Si una evaluación falla pasa a `RETRYING` y el worker la reintenta hasta 3 veces (esperas de 5 s y 20 s); agotados los intentos queda `FAILED` y el mensaje va a la cola `submissions.evaluate.dlq`. Si la API no logra publicar, responde 503 y la entrega queda `FAILED`. El docente reencola con `POST /submissions/{id}/retry` las que están `FAILED`, `QUEUED` o atascadas (`RUNNING` o `RETRYING` sin cambios en 15 minutos). Un error del código del estudiante no es `FAILED`: termina en `GRADED` con casos fallidos. Un índice único en PostgreSQL impide que un estudiante tenga más de una entrega en curso por asignación. Los textos para la interfaz están en la [guía del frontend](frontend-integration.md#4-estados-de-una-entrega).

## Sandbox

Un único script, `runner.py`, recibe por stdin los archivos y las entradas, ejecuta `main.py` una vez por caso en un directorio nuevo y devuelve un JSON. El proveedor se elige con `SANDBOX_PROVIDER`:

| Proveedor | Uso | Cómo aísla |
|---|---|---|
| `docker` (por defecto) | Local y CI | Un contenedor efímero por entrega: sin red, usuario `10001`, sin capacidades, solo lectura, límites de memoria, CPU y procesos. |
| `railway` | Producción, donde no hay Docker | Una VM desechable de Railway por entrega, con red aislada; corre `runner.py` como usuario sin privilegios y sin red (`unshare -n`) y la destruye siempre. Exige `RAILWAY_SANDBOX_TOKEN` y `RAILWAY_ENVIRONMENT_ID`. |

Límites: 5 s por caso, 50 s por entrega, 16 KB de stdout y 4 KB de stderr por caso. Las variables están en el [README](../README.md#variables-de-entorno) y el despliegue en [deploy-railway.md](deploy-railway.md).
