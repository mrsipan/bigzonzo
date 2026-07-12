package zonzo

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import java.net.URI
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

// ─────────────────────────────────────────────────────────────────────────────
//  Handler classes for test routes
// ─────────────────────────────────────────────────────────────────────────────

class GreetHandler:
  def greet(request: Request, name: String): String =
    s"Hello, $name!"

class UpdateUserHandler:
  def updateUser(
      request: Request,
      user_id: String,
      email: String
  ): Map[String, String] =
    Map(
      "status" -> "success",
      "updated_id" -> user_id,
      "email" -> email
    )

class WithDefaultsHandler:
  def withDefaults(request: Request, mode: String = "guest"): String =
    s"Mode: $mode"

class EchoJsonHandler:
  def echoJson(request: Request, data: String): Map[String, String] =
    Map("data" -> data)

class ZonzoTest extends AnyFunSuite with Matchers:

  // ---- Helper: build a Request in tests -----------------------------------

  private def buildRequest(
      method: String,
      path: String,
      query: String = "",
      headers: Map[String, String] = Map.empty,
      body: Array[Byte] = Array.empty
  ): Request =
    val headerMap: java.util.Map[String, java.util.List[String]] =
      val m = new java.util.HashMap[String, java.util.List[String]]
      headers.foreach((k, v) => m.put(k, java.util.List.of(v)))
      m
    val uri =
      URI.create(if query.nonEmpty then s"$path?$query" else path)
    Request(method, uri, headerMap, ByteArrayInputStream(body))

  private def buildJsonBody(json: String): Array[Byte] =
    json.getBytes(StandardCharsets.UTF_8)

  // ---- Routes under test --------------------------------------------------

  val greetRoute: Route =
    val h = GreetHandler()
    Route(
      h,
      h.getClass.getMethod("greet", classOf[Request], classOf[String]),
      CallPlan.fromParamNames(
        Vector("name"),
        Map.empty,
        ParamSource.Params
      ),
      "/hello/:name",
      Set(HttpMethod.GET, HttpMethod.POST, HttpMethod.HEAD),
      "text/html; charset=UTF-8",
      ""
    )

  val updateUserRoute: Route =
    val h = UpdateUserHandler()
    Route(
      h,
      h.getClass.getMethod(
        "updateUser",
        classOf[Request],
        classOf[String],
        classOf[String]
      ),
      CallPlan.fromParamNames(
        Vector("user_id", "email"),
        Map.empty,
        ParamSource.PostBody
      ),
      "/api/update",
      Set(HttpMethod.POST),
      "application/json",
      ""
    )

  val withDefaultsRoute: Route =
    val h = WithDefaultsHandler()
    Route(
      h,
      h.getClass.getMethod(
        "withDefaults",
        classOf[Request],
        classOf[String]
      ),
      CallPlan.fromParamNames(
        Vector.empty,
        Map("mode" -> "guest"),
        ParamSource.Params
      ),
      "/defaults",
      Set(HttpMethod.GET, HttpMethod.POST, HttpMethod.HEAD),
      "text/html; charset=UTF-8",
      ""
    )

  val echoJsonRoute: Route =
    val h = EchoJsonHandler()
    Route(
      h,
      h.getClass.getMethod(
        "echoJson",
        classOf[Request],
        classOf[String]
      ),
      CallPlan.fromParamNames(
        Vector("data"),
        Map.empty,
        ParamSource.Params
      ),
      "/json_echo",
      Set(HttpMethod.GET),
      "application/json",
      ""
    )

  val app: Application =
    Application(
      greetRoute,
      updateUserRoute,
      withDefaultsRoute,
      echoJsonRoute
    )

  // ─────────────────────────────────────────────────────────────────────────
  //  Tests (correspond to test_zonzo.py)
  // ─────────────────────────────────────────────────────────────────────────

  test("test_basic_routing") {
    val req = buildRequest("GET", "/hello/Gemini")
    val result = app.handle(req)
    // Right = success, Left = error
    result.isRight shouldBe true
    val resp = result.getOrElse(fail("Expected success"))
    resp.status shouldBe 200
    String(resp.body, StandardCharsets.UTF_8) shouldBe "Hello, Gemini!"
    resp.contentType should include("text/html")
  }

  test("test_json_body_injection") {
    val payload = """{"user_id":"123","email":"ana@example.com"}"""
    val req = buildRequest(
      method = "POST",
      path = "/api/update",
      headers = Map("content-type" -> "application/json"),
      body = buildJsonBody(payload)
    )
    val result = app.handle(req)
    result.isRight shouldBe true
    val resp = result.getOrElse(fail("Expected success"))
    resp.status shouldBe 200
    val json = ujson.read(resp.body)
    json("status").str shouldBe "success"
    json("updated_id").str shouldBe "123"
    json("email").str shouldBe "ana@example.com"
    resp.contentType shouldBe "application/json"
  }

  test("test_missing_arguments_returns_400") {
    val payload = """{"user_id":"123"}""" // 'email' missing
    val req = buildRequest(
      method = "POST",
      path = "/api/update",
      headers = Map("content-type" -> "application/json"),
      body = buildJsonBody(payload)
    )
    val result = app.handle(req)
    result.isLeft shouldBe true
    result.left.foreach { err =>
      err.status shouldBe 400
      err.message should include("Missing argument: email")
    }
  }

  test("test_query_params_injection") {
    val req = buildRequest("GET", "/defaults", query = "mode=admin")
    val result = app.handle(req)
    result.isRight shouldBe true
    val resp = result.getOrElse(fail("Expected success"))
    resp.status shouldBe 200
    String(resp.body, StandardCharsets.UTF_8) shouldBe "Mode: guest"
  }

  test("test_default_values") {
    val req = buildRequest("GET", "/defaults")
    val result = app.handle(req)
    result.isRight shouldBe true
    val resp = result.getOrElse(fail("Expected success"))
    resp.status shouldBe 200
    String(resp.body, StandardCharsets.UTF_8) shouldBe "Mode: guest"
  }

  test("test_invalid_json_body") {
    val req = buildRequest(
      method = "POST",
      path = "/api/update",
      headers = Map("content-type" -> "application/json"),
      body = """{"invalid": json""".getBytes(StandardCharsets.UTF_8)
    )
    val result = app.handle(req)
    result.isLeft shouldBe true
    result.left.foreach { err =>
      err.status shouldBe 400
      err.message should include("Missing argument")
    }
  }

  test("test_404_not_found") {
    val req = buildRequest("GET", "/does-not-exist")
    val result = app.handle(req)
    result.isLeft shouldBe true
    result.left.foreach { err =>
      err.status shouldBe 404
    }
  }

  test("test_method_not_allowed") {
    val req = buildRequest("PUT", "/hello/Gemini")
    val result = app.handle(req)
    result.isLeft shouldBe true
    result.left.foreach { err =>
      err.status shouldBe 405
    }
  }

  test("test_json_echo") {
    val req =
      buildRequest("GET", "/json_echo", query = "data=HelloJSON")
    val result = app.handle(req)
    result.isRight shouldBe true
    val resp = result.getOrElse(fail("Expected success"))
    resp.status shouldBe 200
    val json = ujson.read(resp.body)
    json("data").str shouldBe "HelloJSON"
    resp.contentType shouldBe "application/json"
  }

  test("test_return_nested_json_map") {
    val handler = new:
      def nested(request: Request, id: String): Map[String, Any] =
        Map("id" -> id, "nested" -> Map("key" -> "value", "num" -> 42))

    val route = Route(
      handler,
      handler.getClass.getMethod(
        "nested",
        classOf[Request],
        classOf[String]
      ),
      CallPlan.fromParamNames(
        Vector("id"),
        Map.empty,
        ParamSource.PostBody
      ),
      "/api/nested",
      Set(HttpMethod.POST),
      "application/json",
      ""
    )
    val app2 = Application(route)
    val payload = """{"id":"abc"}"""
    val req = buildRequest(
      "POST",
      "/api/nested",
      headers = Map("content-type" -> "application/json"),
      body = buildJsonBody(payload)
    )
    val result = app2.handle(req)
    result.isRight shouldBe true
    val resp = result.getOrElse(fail("Expected success"))
    resp.status shouldBe 200
    val json = ujson.read(resp.body)
    json("id").str shouldBe "abc"
    json("nested")("key").str shouldBe "value"
    json("nested")("num").num shouldBe 42.0
  }

  test("test_string_response_with_charset") {
    val handler = new:
      def hi(request: Request): String = "Hello, World!"

    val route = Route(
      handler,
      handler.getClass.getMethod("hi", classOf[Request]),
      CallPlan.fromParamNames(
        Vector.empty,
        Map.empty,
        ParamSource.Params
      ),
      "/hi",
      Set(HttpMethod.GET),
      "text/html; charset=UTF-8",
      ""
    )
    val app2 = Application(route)
    val req = buildRequest("GET", "/hi")
    val result = app2.handle(req)
    result.isRight shouldBe true
    val resp = result.getOrElse(fail("Expected success"))
    resp.status shouldBe 200
    String(resp.body, StandardCharsets.UTF_8) shouldBe "Hello, World!"
  }

  test("test_path_variable_takes_priority_over_json") {
    val handler = new:
      def greet(request: Request, name: String): String =
        s"Hello, $name!"

    val route = Route(
      handler,
      handler.getClass.getMethod(
        "greet",
        classOf[Request],
        classOf[String]
      ),
      CallPlan.fromParamNames(
        Vector("name"),
        Map.empty,
        ParamSource.PostBody
      ),
      "/greet/:name",
      Set(HttpMethod.POST),
      "text/html; charset=UTF-8",
      ""
    )
    val app2 = Application(route)
    val req = buildRequest(
      "POST",
      "/greet/PathName",
      headers = Map("content-type" -> "application/json"),
      body = buildJsonBody("""{"name":"JSONName"}""")
    )
    val result = app2.handle(req)
    result.isRight shouldBe true
    val resp = result.getOrElse(fail("Expected success"))
    String(
      resp.body,
      StandardCharsets.UTF_8
    ) shouldBe "Hello, PathName!"
  }

  test("test_json_body_fallback_for_missing_path_var") {
    val handler = new:
      def lookup(request: Request, id: String): String = s"Found: $id"

    val route = Route(
      handler,
      handler.getClass.getMethod(
        "lookup",
        classOf[Request],
        classOf[String]
      ),
      CallPlan.fromParamNames(
        Vector("id"),
        Map.empty,
        ParamSource.PostBody
      ),
      "/lookup",
      Set(HttpMethod.POST),
      "text/html; charset=UTF-8",
      ""
    )
    val app2 = Application(route)
    val req = buildRequest(
      "POST",
      "/lookup",
      headers = Map("content-type" -> "application/json"),
      body = buildJsonBody("""{"id":"42"}""")
    )
    val result = app2.handle(req)
    result.isRight shouldBe true
    val resp = result.getOrElse(fail("Expected success"))
    String(resp.body, StandardCharsets.UTF_8) shouldBe "Found: 42"
  }
