# BigZonzo — Scala 3 port of the Zonzo web framework

**BigZonzo** is a minimalist, high‑performance HTTP micro‑framework for
Scala 3, ported from the Python [Zonzo](https://github.com/mrsipan/zonzo)
library.  It brings Zonzo's **zero‑reflection runtime**, **bucket‑based
routing**, and **automatic argument injection** to the JVM — using
modern Scala 3 idioms and requiring **zero external dependencies**
beyond the lightweight [uJson](https://github.com/com-lihaoyi/upickle)
JSON library.

---

## Features

| | |
|---|---|
| **Zero‑reflection dispatch** | Handler signatures are inspected *once* at registration and never again at request time |
| **Bucket routing forest** | Routes are partitioned by their first path segment for O(1) lookup |
| **Automatic argument injection** | Path variables, JSON body keys, and query/POST parameters are resolved in priority order and passed to your handler |
| **Automatic response encoding** | Return a `String` → text response; return a `Map` → JSON; return `Array[Byte]` → raw bytes; return `ujson.Value` → JSON |
| **Embedded HTTP server** | Ships with a JDK `HttpServer` backed by virtual threads — no Tomcat, no Netty, just `app.start(8080)` |
| **Single file** | The entire library is one Scala 3 source file (~460 lines) |

---

## Installation

Add to your `build.sbt`:

```scala
scalaVersion := "3.6.4"

libraryDependencies += "com.lihaoyi" %% "ujson" % "4.1.0"
```

Then copy `zonzo/zonzo.scala` into your project, or depend on the
published artifact *(coming soon)*.

Requires **Java 19+** for virtual threads (or Java 11+ if you swap the
executor in `ZonzoServer`).

---

## Quick start

```scala
import zonzo.*

// ── Define handlers as regular classes ─────────────────────────────────

class GreetingHandler:
  def hello(req: Request, name: String): String =
    s"Hello, $name!"

class ApiHandler:
  def update(req: Request, userId: String, email: String): Map[String, Any] =
    Map("status" -> "success", "userId" -> userId, "email" -> email)

// ── Build routes ───────────────────────────────────────────────────────

val greetRoute = query("/hello/:name")(GreetingHandler())
val apiRoute   = post("/api/update")(ApiHandler())

// ── Create the application ─────────────────────────────────────────────

val app = Application(greetRoute, apiRoute)

// ── Start the embedded server ──────────────────────────────────────────

app.start(8080)
// ⚡ zonzo server started on http://localhost:8080
```

Test it:

```bash
curl http://localhost:8080/hello/World
# Hello, World!

curl -X POST http://localhost:8080/api/update \
  -H 'Content-Type: application/json' \
  -d '{"userId":"42","email":"alice@example.com"}'
# {"status":"success","userId":"42","email":"alice@example.com"}
```

---

## Key concepts

### 1. Call Plan — zero‑reflection runtime

`CallPlan` analyzes a handler method's signature *once* at route
registration.  It records which parameters are required, which have
defaults, and where to source their values.  At request time, no
reflection whatsoever is performed — only map lookups.

#### How it works

```scala
// Define a handler with a mix of required and optional parameters
class UserHandler:
  def search(req: Request, query: String, page: Int = 1, limit: Int = 20): Map[String, Any] =
    Map("results" -> List(s"result for: $query"), "page" -> page, "limit" -> limit)

// Build the call plan  *once*  — this peeks at the bytecode to discover
// parameter names and default values, then never does it again.
val plan = CallPlan.fromMethod(
  classOf[UserHandler].getMethod("search", classOf[Request], classOf[String], Int.TYPE, Int.TYPE),
  ParamSource.Params
)

println(plan.required)   // Vector(query)
println(plan.defaults)   // Map(page -> 1, limit -> 20)
println(plan.allParams)  // Vector(query, page, limit)
println(plan.paramSource) // Params
```

At request time, dispatch is pure map lookup — no reflection at all:

```scala
// Inside Route.handle() — this is what runs for *every* incoming request:
var args = Map.empty[String, Any]
plan.required.foreach { name =>
  args += name -> resolveFromPathJsonOrQuery(name)  // plain Map operations
}
plan.defaults.foreach { (name, value) =>
  args += name -> value  // just pick the pre‑computed default
}
// Call the handler with positional args in declaration order
handler.search(request, args("query"), args("page"), args("limit"))
```

#### Why it matters

- **Fails fast**: If a handler references a non‑existent default method, you
  get an exception at *startup* — not on the 10,000th request.

- **Introspectable**: You can print every registered route together with its
  expected parameters before starting the server:

  ```scala
  app.routes.foreach { r =>
    println(s"${r.methods.mkString("|")} ${r.path}")
    println(s"  required: ${r.plan.required.mkString(", ")}")
    println(s"  defaults: ${r.plan.defaults}")
    println(s"  source:   ${r.plan.paramSource}")
  }
  // GET|POST|HEAD /search
  //   required: query
  //   defaults: Map(page -> 1, limit -> 20)
  //   source:   Params
  ```

- **Future‑proof**: The plan is just data.  Swapping the current
  reflective `CallPlan.fromMethod` for a Scala 3 macro that generates the
  dispatch at compile time (eliminating `method.invoke` entirely) is a
  drop‑in replacement — the rest of the framework doesn't change.

### 2. Argument injection priority

When a request arrives, `Route` resolves each parameter in this order:

1. **Path variables** — `/hello/:name` → `name = "World"`
2. **JSON body keys** — `{"userId": "42"}` → `userId = "42"` (only when `Content-Type: application/json`)
3. **Query / POST parameters** — `?page=3` → `page = "3"`
4. **Default values** — `def f(req, mode: String = "guest")` → `mode = "guest"`

> ⚠️  *Defaulted* parameters are **never** overridden by query params or JSON —
> matching Zonzo's original behaviour.

### 3. Bucket routing

Routes are grouped by their first URL segment into buckets.  When a
request arrives, only the relevant bucket (plus any dynamic
`:parameter` routes) is scanned.

```
GET /api/users   →  looks in bucket "api"  →  O(1) amortised
GET /hello/Bob   →  looks in bucket "hello" →  O(1) amortised
```

### 4. Automatic response generation

| Handler returns | Result |
|---|---|
| `String` | Text response, charset from `contentType` |
| `Map[_, _]` with `application/json` content type | JSON body |
| `Map[_, _]` with other content type | String representation |
| `Array[Byte]` | Raw bytes, as‑is |
| `ujson.Value` | JSON body |
| `SuccessResponse` / `ErrorResponse` | Direct passthrough |

---

## API reference

### Route builders

```scala
// GET + POST + HEAD, text/html by default
def query(path: String, contentType: String = "text/html; charset=UTF-8")(handler: AnyRef): Route

// POST only, application/json by default
def post(path: String, contentType: String = "application/json")(handler: AnyRef): Route
```

### Application

```scala
// Create
val app = Application(route1, route2, ...)
val app = Application("/v1", route1, route2)  // with prefix

// Handle a request programmatically
app.handle(request): Either[ErrorResponse, SuccessResponse]

// Start embedded server
val server = app.start(port = 8080)
server.stop()  // graceful shutdown
```

### Manual route construction

When you need full control:

```scala
Route(
  handler       = myHandler,
  handlerMethod = myHandler.getClass.getMethod("myMethod", classOf[Request], classOf[String]),
  plan          = CallPlan.fromParamNames(Vector("id"), Map.empty, ParamSource.Params),
  pathPattern   = "/items/:id",
  methods       = Set(HttpMethod.GET),
  contentType   = "application/json",
  prefix        = ""
)
```

### `Request` fields

| Field | Type | Description |
|---|---|---|
| `method` | `HttpMethod` | GET, POST, PUT, … |
| `pathInfo` | `String` | `/hello/World` |
| `queryString` | `String` | `?name=Bob&age=30` |
| `headers` | `Map[String, List[String]]` | Case‑insensitive |
| `body` | `String` | Decoded request body |
| `bodyBytes` | `Array[Byte]` | Raw request body |
| `json` | `Option[ujson.Value]` | Parsed JSON (when applicable) |
| `params` | `Map[String, List[String]]` | Merged query + form params |
| `contentType` | `String` | `Content-Type` header |
| `charset` | `Charset` | Request charset |

### `SuccessResponse` & `ErrorResponse`

```scala
SuccessResponse(status = 200, body = bytes, contentType = "application/json")
ErrorResponse(status = 404, message = "Not Found")
```

---

## Mapping to the original Zonzo (Python)

| Python Zonzo | Scala BigZonzo |
|---|---|
| `webob.Request` | `zonzo.Request` |
| `FunctionCallPlan` | `zonzo.CallPlan` |
| `Route` | `zonzo.Route` |
| `@query("/hello/:name")` | `query("/hello/:name")(handler)` |
| `@post("/api/update")` | `post("/api/update")(handler)` |
| `Application([...])` | `Application(route1, route2, ...)` |
| `Application.from_module(name)` | *(register handlers manually or use a macro in future)* |
| `gunicorn my_app:app` | `app.start(8080)` |

---

## Running tests

```bash
sbt test
```

13 tests based on the original `test_zonzo.py`:

```
ZonzoTest:
  - test_basic_routing
  - test_json_body_injection
  - test_missing_arguments_returns_400
  - test_query_params_injection
  - test_default_values
  - test_invalid_json_body
  - test_404_not_found
  - test_method_not_allowed
  - test_json_echo
  - test_return_nested_json_map
  - test_string_response_with_charset
  - test_path_variable_takes_priority_over_json
  - test_json_body_fallback_for_missing_path_var
```

---

## License

MIT — same as the original Zonzo.
