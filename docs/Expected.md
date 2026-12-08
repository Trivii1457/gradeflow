Estado final esperado del backend
La wiki describe el estado objetivo de la arquitectura, no confirma cuánto está implementado actualmente.

El backend debería ser un monolito modular en Java 21 0 mayor y Spring Boot 3.x, construido con Gradle y desplegado como dos procesos desde el mismo código: app-api, para la API REST, y app-worker, para procesar evaluaciones. No se plantea una arquitectura de microservicios.

Componentes principales
Módulos de dominio: identity, assignments, submissions, sandbox-execution, ai-evaluation, grading, plagiarism y evaluation-orchestrator, además de shared-kernel.
Procesamiento asíncrono: RabbitMQ recibe las entregas y permite reintentos y una cola de mensajes fallidos (DLQ).
Ejecución aislada: el código se prueba en contenedores Docker efímeros, sin red y con límites de CPU, memoria y tiempo.
Persistencia e infraestructura: PostgreSQL, almacenamiento de objetos MinIO/S3 y Redis para caché y límites de tasa.
Diseño mantenible: dominio desacoplado de Spring/JPA, persistencia con JPA y migraciones Flyway, y límites entre módulos verificados con Spring Modulith o ArchUnit.
Flujo que debe completar
La API recibe una entrega, la guarda y responde 202 Accepted con estado QUEUED.
El worker procesa la cola y ejecuta las pruebas reales en el sandbox.
La IA evalúa la rúbrica y propone anotaciones; no decide si la entrega aprueba.
El backend valida que cada anotación corresponda al archivo, línea y fragmento originales, calcula la nota y guarda el reporte.
La entrega termina en GRADED o FAILED; los fallos transitorios pueden pasar por RETRYING antes de reintentarse o agotarse.
Contrato de la API
La API debe exponerse bajo /api/v1, autenticarse con JWT y aplicar roles ADMIN, TEACHER y STUDENT. El contrato debe definirse en packages/api-contract/openapi.yaml, como fuente de verdad para generar el cliente TypeScript. Los errores siguen application/problem+json; el reporte final no está disponible hasta que la entrega llegue a GRADED.

En resumen: el backend final debe recibir y gestionar entregas por REST, evaluarlas de forma asíncrona y aislada, y producir reportes verificables, con responsabilidades separadas entre la API y el worker.