package replpp.server

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.{MessageDigest, SecureRandom}
import java.util.Base64
import scala.util.Try

case class UsernamePasswordAuth(username: String, password: String) {
  override def toString: String = s"UsernamePasswordAuth($username, <redacted>)"
}

/** The parts of an incoming HTTP request that [[ServerSecurity.check]] looks at.
  *
  * @param header
  *   looks up the first value of a request header by its (case-insensitive) name
  */
case class RequestInfo(method: String, isWebSocketUpgrade: Boolean, header: String => Option[String])

/** Why a request was refused, and the HTTP response to send instead of handling it. */
case class Rejection(statusCode: Int, message: String, headers: Seq[(String, String)] = Seq.empty)

/** Security policy of the REPL server. The server evaluates arbitrary code, so every request has to pass all checks:
  *
  *   1. `Host` header allowlist: defeats DNS rebinding, where an attacker's domain resolves to 127.0.0.1 and thereby
  *      becomes same-origin with the server from the browser's point of view.
  *   1. `Origin` / `Sec-Fetch-Site`: refuses requests (including websocket handshakes) that a browser sends on behalf
  *      of another website (CSRF, cross-site websocket hijacking). Non-browser clients don't send these headers.
  *   1. Authentication: a bearer token and/or basic auth credentials. Required for everything except the websocket
  *      handshake, which only broadcasts the UUIDs of finished queries; fetching their results requires authentication.
  *   1. `Content-Type: application/json` for requests with a body: browsers can't send that cross-origin without a
  *      CORS preflight, which this server never approves.
  *
  * @param token
  *   accepted as `Authorization: Bearer <token>`, and as the password of basic auth (with any username) for clients
  *   that only support basic auth
  * @param allowedHosts
  *   normalized (see [[ServerSecurity.normalizeHost]]) host names accepted in the `Host` header; `None` disables the
  *   check
  * @param allowedOrigins
  *   normalized (see [[ServerSecurity.normalizeOrigin]]) browser origins that may talk to the server
  */
case class ServerSecurity(
  token: Option[String],
  usernamePassword: Option[UsernamePasswordAuth],
  allowedHosts: Option[Set[String]],
  allowedOrigins: Set[String]
) {
  import ServerSecurity.*

  def authenticationRequired: Boolean = token.isDefined || usernamePassword.isDefined

  /** @return the reason to refuse the given request, or `None` if it may be handled */
  def check(request: RequestInfo): Option[Rejection] =
    checkHost(request)
      .orElse(checkOrigin(request))
      .orElse(checkAuthentication(request))
      .orElse(checkContentType(request))

  /** @param authorizationHeader value of the `Authorization` request header, if any */
  def isAuthorized(authorizationHeader: Option[String]): Boolean = {
    if (!authenticationRequired) true
    else {
      authorizationHeader.map(_.trim.split("\\s+", 2)) match {
        case Some(Array(scheme, credentials)) if scheme.equalsIgnoreCase("Bearer") =>
          token.exists(constantTimeEquals(_, credentials.trim))
        case Some(Array(scheme, credentials)) if scheme.equalsIgnoreCase("Basic") =>
          decodeBasicCredentials(credentials.trim).exists { case (username, password) =>
            val matchesUsernamePassword = usernamePassword.exists { expected =>
              constantTimeEquals(expected.username, username) & constantTimeEquals(expected.password, password)
            }
            matchesUsernamePassword || token.exists(constantTimeEquals(_, password))
          }
        case _ => false
      }
    }
  }

  private def checkHost(request: RequestInfo): Option[Rejection] = {
    allowedHosts.flatMap { hosts =>
      request.header("Host").map(normalizeHost) match {
        case Some(host) if hosts.contains(host) => None
        case Some(host) =>
          Some(Rejection(403, s"Host '$host' is not allowed. If this is intended, allow it with --server-allowed-host."))
        case None => Some(Rejection(400, "Missing Host header"))
      }
    }
  }

  private def checkOrigin(request: RequestInfo): Option[Rejection] = {
    request.header("Origin") match {
      case Some(origin) if allowedOrigins.contains(normalizeOrigin(origin)) => None
      case Some(origin) =>
        Some(Rejection(403, s"Origin '$origin' is not allowed. If this is intended, allow it with --server-allowed-origin."))
      case None =>
        request.header("Sec-Fetch-Site").map(_.trim.toLowerCase) match {
          case Some(site) if !SafeFetchSites.contains(site) => Some(Rejection(403, s"Cross-site request ($site) refused"))
          case _ => None
        }
    }
  }

  private def checkAuthentication(request: RequestInfo): Option[Rejection] = {
    if (request.isWebSocketUpgrade || isAuthorized(request.header("Authorization"))) None
    else Some(Rejection(401, "Unauthorized", Seq("WWW-Authenticate" -> """Bearer realm="scala-repl-pp"""")))
  }

  private def checkContentType(request: RequestInfo): Option[Rejection] = {
    val mediaType = request.header("Content-Type").map(_.split(';').head.trim.toLowerCase)
    if (MethodsWithoutBody.contains(request.method.toUpperCase) || mediaType.contains(JsonMediaType)) None
    else Some(Rejection(415, s"Content-Type must be $JsonMediaType"))
  }
}

object ServerSecurity {
  val AuthTokenEnvVar = "SRP_SERVER_AUTH_TOKEN"
  val LoopbackHosts: Set[String] = Set("localhost", "127.0.0.1", "::1")
  private val WildcardHosts = Set("", "0.0.0.0", "::")
  private val SafeFetchSites = Set("same-origin", "none")
  private val MethodsWithoutBody = Set("GET", "HEAD", "OPTIONS")
  private val JsonMediaType = "application/json"
  private val utf8 = StandardCharsets.UTF_8

  def fromConfig(config: Config): ServerSecurity = {
    val usernamePassword = for {
      username <- config.serverAuthUsername
      password <- config.serverAuthPassword
    } yield UsernamePasswordAuth(username, password)
    ServerSecurity(
      token = config.serverAuthToken,
      usernamePassword = usernamePassword,
      allowedHosts = allowedHosts(config),
      allowedOrigins = config.serverAllowedOrigins.map(normalizeOrigin).toSet
    )
  }

  /** Loopback names and the host the server binds to are always allowed. Binding to all interfaces (e.g. `0.0.0.0`)
    * means clients may use any name, so unless hosts were explicitly configured the check is disabled there, like
    * Jupyter's `allow_remote_access`. Authentication still applies.
    */
  private def allowedHosts(config: Config): Option[Set[String]] = {
    val bindHost = normalizeHost(config.serverHost)
    if (config.serverAllowedHosts.contains("*")) None
    else if (isWildcard(config.serverHost) && config.serverAllowedHosts.isEmpty) None
    else {
      val bindHostMaybe = Option.unless(isWildcard(config.serverHost))(bindHost)
      Some(LoopbackHosts ++ bindHostMaybe ++ config.serverAllowedHosts.map(normalizeHost))
    }
  }

  def isWildcard(host: String): Boolean = WildcardHosts.contains(normalizeHost(host))

  def isLoopback(host: String): Boolean = LoopbackHosts.contains(normalizeHost(host)) || normalizeHost(host).startsWith("127.")

  /** Lower-cases a host (as given in a `Host` header or on the command line) and strips port, IPv6 brackets and a
    * trailing dot, e.g. `[::1]:8080` -> `::1` and `LocalHost.:8080` -> `localhost`.
    */
  def normalizeHost(host: String): String = {
    val trimmed = host.trim.toLowerCase
    val withoutPort =
      if (trimmed.startsWith("[")) trimmed.drop(1).takeWhile(_ != ']')
      else if (trimmed.count(_ == ':') == 1) trimmed.takeWhile(_ != ':')
      else trimmed
    withoutPort.stripSuffix(".")
  }

  def normalizeOrigin(origin: String): String = origin.trim.toLowerCase.stripSuffix("/")

  /** 256 bits from a `SecureRandom`, url-safe base64 encoded so it can be pasted into shells and urls unquoted. */
  def generateToken(): String = {
    val bytes = new Array[Byte](32)
    new SecureRandom().nextBytes(bytes)
    Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)
  }

  /** Reads an authentication token from a file, ignoring surrounding whitespace (e.g. a trailing newline). */
  def readTokenFile(path: Path): Either[String, String] = {
    Try(Files.readString(path, utf8).trim).toEither.left.map(err => s"cannot read token file $path: $err").flatMap {
      case "" => Left(s"token file $path is empty")
      case token => Right(token)
    }
  }

  /** Compares the SHA-256 digests in constant time, so neither the content nor the length of the expected value leak
    * through a timing side channel.
    */
  private def constantTimeEquals(expected: String, actual: String): Boolean = {
    def sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.getBytes(utf8))
    MessageDigest.isEqual(sha256(expected), sha256(actual))
  }

  private def decodeBasicCredentials(encoded: String): Option[(String, String)] = {
    Try(new String(Base64.getDecoder.decode(encoded), utf8)).toOption.flatMap { decoded =>
      decoded.split(":", 2) match {
        case Array(username, password) => Some((username, password))
        case _ => None
      }
    }
  }
}
