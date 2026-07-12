package zonzo

import java.io.{ByteArrayOutputStream, InputStream}
import java.lang.reflect.Method
import java.net.{URI, URLDecoder}
import java.nio.charset.{Charset, StandardCharsets}
import java.util.concurrent.Executors
import scala.util.matching.Regex

// ─────────────────────────────────────────────────────────────────────────────
//  1. HTTP method enum (Scala 3 enum)
// ─────────────────────────────────────────────────────────────────────────────

/** HTTP methods supported by zonzo routes. */
enum HttpMethod:
  case GET, POST, PUT, DELETE, HEAD, OPTIONS, PATCH

  def matches(s: String): Boolean = this.toString.equalsIgnoreCase(s)

object HttpMethod:
  def fromString(s: String): Option[HttpMethod] =
    values.find(_.matches(s))

// ─────────────────────────────────────────────────────────────────────────────
//  2. Parameter source — where to look for argument values
// ─────────────────────────────────────────────────────────────────────────────

/** Where to source parameter values from during request handling. */
enum ParamSource:
  /** Use request.params (merged query + form body, like webob). */
  case Params

  /** Use only POST body parameters. */
  case PostBody

  /** Look only in the JSON body. */
  case JsonBody

// ─────────────────────────────────────────────────────────────────────────────
//  3. Success / Error response types
// ─────────────────────────────────────────────────────────────────────────────

/** A successful response with body bytes, status code, and content
  * type.
  */
final case class SuccessResponse(
    status: Int,
    body: Array[Byte],
    contentType: String,
    headers: Map[String, String] = Map.empty
)

/** An error response (4xx / 5xx). */
final case class ErrorResponse(
    status: Int,
    message: String
)

// ─────────────────────────────────────────────────────────────────────────────
//  4. Request abstraction (corresponds to webob.Request in zonzo)
// ─────────────────────────────────────────────────────────────────────────────

/** Minimal HTTP request abstraction — corresponds to webob.Request in
  * zonzo.
  */
final class Request private (
    val method: HttpMethod,
    val pathInfo: String,
    val queryString: String,
    private val headersRaw: Map[String, List[String]],
    val bodyBytes: Array[Byte],
    val charset: Charset
):

  /** Case‑insensitive header lookup. */
  lazy val headers: Map[String, List[String]] =
    headersRaw.map((k, v) => (k.toLowerCase.nn, v))

  def header(name: String): Option[String] =
    headers.get(name.toLowerCase.nn).flatMap(_.headOption)

  def contentType: String =
    header("content-type").getOrElse("application/octet-stream")

  lazy val body: String = String(bodyBytes, charset)

  /** Try to parse body as JSON. Returns `None` on failure. */
  lazy val json: Option[ujson.Value] =
    if contentType.startsWith("application/json") then
      try Some(ujson.read(bodyBytes))
      catch case _: Exception => None
    else None

  /** Merge query-string and form-url-encoded POST body into one
    * key-value map.
    */
  lazy val params: Map[String, List[String]] =
    val queryParams = parseFormEncoded(queryString)
    val bodyParams =
      if contentType.startsWith("application/x-www-form-urlencoded")
      then
        parseFormEncoded(body)
      else Map.empty[String, List[String]]
    mergeMultiMaps(queryParams, bodyParams)

  private def parseFormEncoded(raw: String): Map[String, List[String]] =
    if raw == null || raw.isEmpty then Map.empty
    else
      raw
        .split("&")
        .toVector
        .flatMap { pair =>
          val parts = pair.split("=", 2)
          if parts.length == 2 then
            Some(URLDecoder.decode(
              parts(0),
              charset
            ) -> URLDecoder.decode(parts(1), charset))
          else None
        }
        .groupMap(_._1)(_._2)
        .view.mapValues(_.toList).toMap

  private def mergeMultiMaps(
      a: Map[String, List[String]],
      b: Map[String, List[String]]
  ): Map[String, List[String]] =
    (a.keySet ++ b.keySet).iterator.map(k =>
      k -> (a.getOrElse(k, Nil) ++ b.getOrElse(k, Nil))
    ).toMap

  override def toString: String = s"Request($method $pathInfo)"

object Request:

  private val utf8 = StandardCharsets.UTF_8

  def apply(
      method: String,
      uri: URI,
      headers: java.util.Map[String, java.util.List[String]],
      bodyStream: InputStream
  ): Request =
    import scala.jdk.CollectionConverters.*
    val scalaHeaders =
      headers.asScala.view.mapValues(_.asScala.toList).toMap
    val charset = extractCharset(
      scalaHeaders.get("content-type").flatMap(_.headOption)
    )
    val bodyBytes = readAllBytes(bodyStream)
    new Request(
      method = HttpMethod.fromString(method).getOrElse(HttpMethod.GET),
      pathInfo = uri.getRawPath.nn,
      queryString = Option(uri.getRawQuery).getOrElse(""),
      headersRaw = scalaHeaders,
      bodyBytes = bodyBytes,
      charset = charset
    )

  private def extractCharset(contentType: Option[String]): Charset =
    contentType.flatMap { ct =>
      val i = ct.indexOf("charset=")
      if i >= 0 then
        try Some(Charset.forName(ct.substring(i + 8).trim.nn))
        catch case _: Exception => None
      else None
    }.getOrElse(utf8)

  private def readAllBytes(in: InputStream): Array[Byte] =
    val buf = Array.ofDim[Byte](8192)
    val out = ByteArrayOutputStream()
    var n = 0
    while { n = in.read(buf); n != -1 } do out.write(buf, 0, n)
    out.toByteArray

// ─────────────────────────────────────────────────────────────────────────────
//  5. Call Plan — zero‑reflection runtime (analogous to zonzo's FunctionCallPlan)
// ─────────────────────────────────────────────────────────────────────────────

/** Pre‑analyzes a handler method's signature. Performed once at
  * registration to achieve zero‑reflection dispatch at request time.
  */
final class CallPlan private (
    /** Names of required parameters (no default value). */
    val required: Vector[String],
    /** Names → default values for parameters that have defaults. */
    val defaults: Map[String, Any],
    /** Which source to consult for missing params. */
    val paramSource: ParamSource
):
  val allParams: Vector[String] = required ++ defaults.keys.toVector

  override def toString: String =
    s"CallPlan(required=$required, defaults=$defaults, source=$paramSource)"

object CallPlan:

  /** Build a plan from a java.lang.reflect.Method (first param =
    * Request, skipped).
    */
  def fromMethod(method: Method, src: ParamSource): CallPlan =
    val allParams = method.getParameters.nn.toVector
    val handlerParams =
      if allParams.nonEmpty then allParams.tail else Vector.empty

    val required = handlerParams
      .filter(p =>
        !p.isNamePresent || !hasDefault(
          method,
          handlerParams.indexOf(p)
        )
      )
      .map(_.getName.nn)

    val defaults: Map[String, Any] = handlerParams.zipWithIndex.flatMap {
      (p, idx) =>
        if p.isNamePresent && hasDefault(method, idx) then
          try
            val dm = method.getDeclaringClass.nn.getMethod(
              s"${method.getName}$$default$$${idx + 2}"
            )
            val dv = dm.invoke(null)
            Some(p.getName.nn -> dv)
          catch case _: Exception => None
        else None
    }.toMap

    new CallPlan(required.toVector, defaults, src)

  /** Build a plan from explicit parameter names (for lambdas where
    * reflection may not carry names reliably).
    */
  def fromParamNames(
      required: Vector[String],
      defaults: Map[String, Any],
      src: ParamSource
  ): CallPlan =
    new CallPlan(required, defaults, src)

  private def hasDefault(method: Method, paramIndex: Int): Boolean =
    try
      val dm = method.getDeclaringClass.nn.getMethod(
        s"${method.getName}$$default$$${paramIndex + 2}"
      )
      true
    catch case _: NoSuchMethodException => false

// ─────────────────────────────────────────────────────────────────────────────
//  6. Route — path matching, argument extraction, handler invocation,
//     response encoding (the core dispatching unit, analogous to zonzo's Route)
// ─────────────────────────────────────────────────────────────────────────────

/** Represents a URL route. Compiles a path pattern into a regex,
  * matches incoming requests, extracts arguments, invokes the handler,
  * and encodes the response.
  */
final class Route private[zonzo] (
    val handler: AnyRef,
    val handlerMethod: Method,
    val plan: CallPlan,
    val pathPattern: String,
    val methods: Set[HttpMethod],
    val contentType: String,
    val prefix: String
):

  // ---- Path normalization and regex compilation --------------------------

  val path: String =
    val p = (prefix.stripSuffix("/") + "/" + pathPattern.stripPrefix(
      "/"
    )).replace("//", "/")
    if p.isEmpty then "/" else p

  private val pathRegexStr: String =
    val re = ":([a-zA-Z]\\w*)".r
    re.replaceAllIn(path, m => s"(?<${m.group(1)}>[^/]+)") + "$"

  val regex: Regex = pathRegexStr.r

  // ---- Named group extraction (cached) -----------------------------------

  private lazy val namedGroups: List[String] =
    "\\(\\?<([a-zA-Z]\\w*)>".r.findAllMatchIn(
      regex.pattern.pattern.nn
    ).map(_.group(1)).toList

  // ---- Request handling --------------------------------------------------

  /** Try to match and dispatch the request.
    * @return
    *   `Right(SuccessResponse)` on success, `Left(ErrorResponse)` on
    *   failure.
    */
  def handle(request: Request): Either[ErrorResponse, SuccessResponse] =
    // 1. Method check
    if methods.nonEmpty && !methods.exists(
        _.matches(request.method.toString)
      )
    then
      return Left(ErrorResponse(405, "Method Not Allowed"))

    // 2. Path matching
    val pathVars: Map[String, String] =
      val m = regex.pattern.matcher(request.pathInfo)
      if !m.matches() then return Left(ErrorResponse(404, "Not Found"))
      namedGroups.flatMap { name =>
        try
          val v = m.group(name)
          if v != null then Some(name -> v) else None
        catch case _: IllegalArgumentException => None
      }.toMap

    // 3. Build argument map (priority: path > JSON > query/params > defaults)
    val jsonData: Map[String, ujson.Value] = request.json match
      case Some(ujson.Obj(fields)) => fields.toMap
      case _ => Map.empty

    val sourceData: Map[String, List[String]] = plan.paramSource match
      case ParamSource.Params => request.params
      case ParamSource.PostBody => postBodyParams(request)
      case ParamSource.JsonBody => Map.empty

    // Resolve required args from external sources; defaults are fallback only
    var args = Map.empty[String, Any]
    var missing: Option[String] = None
    var i = 0
    while i < plan.required.length && missing.isEmpty do
      val name = plan.required(i)
      resolveArg(name, pathVars, jsonData, sourceData) match
        case Left(msg) => missing = Some(msg)
        case Right(v) => args = args + (name -> v)
      i += 1
    // Add defaulted params (never resolved from external sources)
    plan.defaults.foreach((name, value) =>
      args = args + (name -> value)
    )

    missing match
      case Some(msg) => Left(ErrorResponse(400, msg))
      case None => invokeHandler(request, args)

  // ---- Argument resolution (priority: path > JSON > query/post > defaults) --

  private def resolveArg(
      name: String,
      pathVars: Map[String, String],
      jsonData: Map[String, ujson.Value],
      sourceData: Map[String, List[String]]
  ): Either[String, Any] =
    pathVars.get(name)
      .orElse(jsonData.get(name).map(jsonValueToScala))
      .orElse(sourceData.get(name).flatMap(_.headOption))
      .toRight(s"Missing argument: $name")

  // ---- Handler invocation -------------------------------------------------

  private def invokeHandler(
      request: Request,
      args: Map[String, Any]
  ): Either[ErrorResponse, SuccessResponse] =
    try
      val orderedArgs = plan.allParams.map(args)
      val result =
        handlerMethod.invoke(handler, (request +: orderedArgs)*)
      encodeResponse(result)
    catch
      case e: java.lang.reflect.InvocationTargetException =>
        val cause = Option(e.getCause).getOrElse(e)
        Left(ErrorResponse(
          500,
          s"Internal Server Error: ${cause.getMessage}"
        ))
      case e: Exception =>
        Left(ErrorResponse(
          500,
          s"Internal Server Error: ${e.getMessage}"
        ))

  // ---- Response encoding -------------------------------------------------

  private def encodeResponse(result: Any)
      : Either[ErrorResponse, SuccessResponse] = result match
    case sr: SuccessResponse => Right(sr)
    case er: ErrorResponse => Left(er)

    // Map → JSON (when content-type is application/json)
    case m: Map[_, _] if contentType.contains("application/json") =>
      val js = ujson.write(ujson.Obj.from(m.map { (k, v) =>
        (k.toString, anyToUjson(v))
      }))
      Right(SuccessResponse(
        200,
        js.getBytes(StandardCharsets.UTF_8),
        contentType
      ))

    // Generic Map → string
    case m: Map[_, _] =>
      val str = m.map((k, v) => s"$k: $v").mkString(", ")
      Right(encodeString(str))

    // String
    case s: String => Right(encodeString(s))

    // Bytes
    case b: Array[Byte] => Right(SuccessResponse(200, b, contentType))

    // ujson.Value
    case v: ujson.Value =>
      val js = ujson.write(v)
      Right(SuccessResponse(
        200,
        js.getBytes(StandardCharsets.UTF_8),
        "application/json; charset=UTF-8"
      ))

    // Fallback
    case other => Right(encodeString(other.toString))

  private def encodeString(s: String): SuccessResponse =
    val encoding =
      "charset=([\\w-]+)".r.findFirstMatchIn(contentType) match
        case Some(m) =>
          try Charset.forName(m.group(1).nn)
          catch case _: Exception => StandardCharsets.UTF_8
        case None => StandardCharsets.UTF_8
    SuccessResponse(200, s.getBytes(encoding), contentType)

  // ---- Data conversion helpers -------------------------------------------

  private def postBodyParams(req: Request): Map[String, List[String]] =
    if req.contentType.startsWith("application/json") then
      req.json match
        case Some(ujson.Obj(fields)) =>
          fields.map((k, v) => (k, List(valueToString(v)))).toMap
        case _ => Map.empty
    else req.params

  private def jsonValueToScala(v: ujson.Value): Any = v match
    case ujson.Str(value) => value
    case ujson.Num(value) => value
    case ujson.Bool(value) => value
    case ujson.Null => null
    case ujson.Arr(items) => items.map(jsonValueToScala).toVector
    case ujson.Obj(fields) =>
      fields.map((k, v) => (k, jsonValueToScala(v))).toMap

  private def valueToString(v: ujson.Value): String = v match
    case ujson.Str(value) => value
    case ujson.Num(value) => value.toString
    case ujson.Bool(value) => value.toString
    case ujson.Null => "null"
    case other => ujson.write(other)

  private def anyToUjson(v: Any): ujson.Value = v match
    case s: String => ujson.Str(s)
    case n: Int => ujson.Num(n)
    case n: Long => ujson.Num(n.toDouble)
    case n: Double => ujson.Num(n)
    case n: Float => ujson.Num(n.toDouble)
    case b: Boolean => ujson.Bool(b)
    case null => ujson.Null
    case arr: Array[_] => ujson.Arr.from(arr.map(anyToUjson).toSeq)
    case seq: scala.collection.Seq[_] =>
      ujson.Arr.from(seq.map(anyToUjson))
    case m: Map[_, _] =>
      ujson.Obj.from(m.map((k, v) => (k.toString, anyToUjson(v))))
    case v: ujson.Value => v
    case other => ujson.Str(other.toString)

  override def toString: String = s"Route($methods $path)"

end Route

// ─────────────────────────────────────────────────────────────────────────────
//  7. Decorator‑style route builders (zonzo's @query / @post)
// ─────────────────────────────────────────────────────────────────────────────

/** Tag a handler method with route metadata. Analogous to zonzo's
  * `_tag`.
  */
private def tagRoute(
    handler: AnyRef,
    method: Method,
    route: String,
    methods: Set[HttpMethod],
    contentType: String,
    paramSource: ParamSource
): Route =
  Route(
    handler,
    method,
    CallPlan.fromMethod(method, paramSource),
    route,
    methods,
    contentType,
    ""
  )

/** Create a route that handles GET + POST + HEAD. Defaults to
  * `text/html`.
  */
def query(
    path: String,
    contentType: String = "text/html; charset=UTF-8"
)(
    handler: AnyRef
): Route =
  val m = handler.getClass.getDeclaredMethods.find(
    _.getName != "apply"
  ).getOrElse(
    handler.getClass.getDeclaredMethods.head
  )
  tagRoute(
    handler,
    m,
    path,
    Set(HttpMethod.GET, HttpMethod.POST, HttpMethod.HEAD),
    contentType,
    ParamSource.Params
  )

/** Create a route that handles POST only. Defaults to
  * `application/json`.
  */
def post(path: String, contentType: String = "application/json")(
    handler: AnyRef
): Route =
  val m = handler.getClass.getDeclaredMethods.head
  tagRoute(
    handler,
    m,
    path,
    Set(HttpMethod.POST),
    contentType,
    ParamSource.PostBody
  )

// ─────────────────────────────────────────────────────────────────────────────
//  8. Application — bucket‑based routing forest (O(1) lookup, like zonzo)
// ─────────────────────────────────────────────────────────────────────────────

/** A zonzo WSGI‑style application that uses segmented bucket routing
  * for O(1) lookup. Analogous to zonzo's `Application`.
  */
final class Application(routes: Vector[Route], prefix: String = ""):

  // Partition routes into segment‑keyed buckets + dynamic (parameterised) routes
  private val (
    buckets,
    dynamics
  ): (Map[String, Vector[Route]], Vector[Route]) =
    routes.foldLeft((
      Map.empty[String, Vector[Route]],
      Vector.empty[Route]
    )) {
      case ((b, d), route) =>
        val seg = route.path.stripPrefix("/").split(
          "/",
          2
        ).headOption.getOrElse("")
        if seg.nonEmpty && !seg.startsWith(":") then
          (
            b.updatedWith(seg)(opt =>
              Some(opt.getOrElse(Vector.empty) :+ route)
            ),
            d
          )
        else
          (b, d :+ route)
    }

  /** Register an additional route. Returns a new Application. */
  def register(route: Route): Application =
    new Application(routes :+ route, prefix)

  /** WSGI‑style callable entry point. Returns a SuccessResponse or
    * ErrorResponse.
    */
  def handle(request: Request): Either[ErrorResponse, SuccessResponse] =
    val seg = request.pathInfo.stripPrefix("/").split(
      "/",
      2
    ).headOption.getOrElse("")

    // Check segment bucket first, then dynamic routes
    val candidates = buckets.getOrElse(seg, Vector.empty) ++ dynamics
    // Try each candidate; skip 404s (path didn't match), return first hit
    candidates.iterator
      .map(_.handle(request))
      .find(r => r.isRight || r.left.exists(_.status != 404))
      .getOrElse(Left(ErrorResponse(404, "Not Found")))

  /** Start an embedded HTTP server on the given port. */
  def start(port: Int = 8080): zonzo.ZonzoServer =
    val server = ZonzoServer(this, port)
    server.start()
    server

  override def toString: String =
    s"Application(routes=${routes.size}, buckets=${buckets.size}, dynamics=${dynamics.size})"

object Application:

  /** Create an Application from a vararg list of routes. */
  def apply(routes: Route*): Application =
    new Application(routes.toVector, "")
  def apply(prefix: String, routes: Route*): Application =
    new Application(routes.toVector, prefix)

// ─────────────────────────────────────────────────────────────────────────────
//  9. Embedded HTTP server (JDK HttpServer)
// ─────────────────────────────────────────────────────────────────────────────

import com.sun.net.httpserver.{HttpServer, HttpExchange, HttpHandler}
import java.net.InetSocketAddress

/** Embedded HTTP server that wraps a zonzo Application. */
final class ZonzoServer private (
    app: Application,
    httpServer: HttpServer
):

  def port: Int = httpServer.getAddress.nn.getPort

  def start(): this.type =
    httpServer.start()
    println(s"⚡ zonzo server started on http://localhost:$port")
    this

  def stop(delay: Int = 0): Unit =
    httpServer.stop(delay)
    println(s"🛑 zonzo server stopped")

object ZonzoServer:

  def apply(app: Application, port: Int): ZonzoServer =
    val server = HttpServer.create(InetSocketAddress(port), 0)
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor())
    server.createContext("/", handlerFor(app))
    new ZonzoServer(app, server)

  private def handlerFor(app: Application): HttpHandler =
    (exchange: HttpExchange) =>
      try
        val request = Request(
          method = exchange.getRequestMethod.nn,
          uri = exchange.getRequestURI.nn,
          headers = exchange.getRequestHeaders.nn,
          bodyStream = exchange.getRequestBody.nn
        )

        app.handle(request) match
          case Right(success) =>
            sendResponse(
              exchange,
              success.status,
              success.body,
              success.contentType,
              success.headers
            )
          case Left(error) =>
            val body = error.message.getBytes(StandardCharsets.UTF_8)
            sendResponse(
              exchange,
              error.status,
              body,
              "text/plain; charset=UTF-8"
            )
      catch
        case e: Exception =>
          val body = s"Internal Server Error: ${e.getMessage}".getBytes(
            StandardCharsets.UTF_8
          )
          sendResponse(exchange, 500, body, "text/plain; charset=UTF-8")

  private def sendResponse(
      exchange: HttpExchange,
      status: Int,
      body: Array[Byte],
      contentType: String,
      extraHeaders: Map[String, String] = Map.empty
  ): Unit =
    val headers = exchange.getResponseHeaders.nn
    headers.set("Content-Type", contentType)
    extraHeaders.foreach((k, v) => headers.set(k, v))
    exchange.sendResponseHeaders(status, body.length.toLong)
    val os = exchange.getResponseBody.nn
    os.write(body)
    os.close()

// ─────────────────────────────────────────────────────────────────────────────
// 10. Convenience top‑level exports
// ─────────────────────────────────────────────────────────────────────────────

export HttpMethod.{GET, POST, PUT, DELETE, HEAD, OPTIONS, PATCH}
export ParamSource.{Params, PostBody, JsonBody}
