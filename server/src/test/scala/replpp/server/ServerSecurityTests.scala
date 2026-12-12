package replpp.server

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.util.Base64

class ServerSecurityTests extends AnyWordSpec with Matchers {
  private val Token = "s3cret-token"
  private val Security = ServerSecurity(
    token = Some(Token),
    usernamePassword = Some(UsernamePasswordAuth("user", "pass")),
    allowedHosts = Some(ServerSecurity.LoopbackHosts),
    allowedOrigins = Set("http://localhost:3000")
  )
  private val ValidHeaders = Map(
    "Host" -> "localhost:8080",
    "Authorization" -> s"Bearer $Token",
    "Content-Type" -> "application/json"
  )

  private def request(headers: Map[String, String], method: String = "POST", isWebSocketUpgrade: Boolean = false) = {
    val byLowerCaseName = headers.map { case (name, value) => name.toLowerCase -> value }
    RequestInfo(method, isWebSocketUpgrade, name => byLowerCaseName.get(name.toLowerCase))
  }

  private def basic(username: String, password: String) =
    "Basic " + Base64.getEncoder.encodeToString(s"$username:$password".getBytes(UTF_8))

  private def statusCode(security: ServerSecurity, req: RequestInfo): Option[Int] =
    security.check(req).map(_.statusCode)

  "check" should {
    "accept a request from a non-browser client with valid credentials" in {
      statusCode(Security, request(ValidHeaders)) shouldBe None
    }

    "refuse Host headers that aren't allowed (DNS rebinding)" in {
      statusCode(Security, request(ValidHeaders + ("Host" -> "attacker.example:8080"))) shouldBe Some(403)
      statusCode(Security, request(ValidHeaders - "Host")) shouldBe Some(400)
    }

    "accept all loopback forms of the Host header" in {
      Seq("localhost", "LOCALHOST:8080", "localhost.:8080", "127.0.0.1:8080", "[::1]:8080").foreach { host =>
        statusCode(Security, request(ValidHeaders + ("Host" -> host))) shouldBe None
      }
    }

    "not check the Host header if no allowlist is configured" in {
      val anyHost = Security.copy(allowedHosts = None)
      statusCode(anyHost, request(ValidHeaders + ("Host" -> "build-server.internal"))) shouldBe None
    }

    "refuse requests from browser origins that aren't allowed (CSRF)" in {
      statusCode(Security, request(ValidHeaders + ("Origin" -> "http://attacker.example"))) shouldBe Some(403)
      statusCode(Security, request(ValidHeaders + ("Origin" -> "null"))) shouldBe Some(403)
      statusCode(Security, request(ValidHeaders + ("Origin" -> "http://localhost:8080"))) shouldBe Some(403)
    }

    "accept requests from allowed browser origins" in {
      statusCode(Security, request(ValidHeaders + ("Origin" -> "HTTP://localhost:3000/"))) shouldBe None
    }

    "refuse cross-site requests by Sec-Fetch-Site if there's no Origin header" in {
      statusCode(Security, request(ValidHeaders + ("Sec-Fetch-Site" -> "cross-site"), method = "GET")) shouldBe Some(403)
      statusCode(Security, request(ValidHeaders + ("Sec-Fetch-Site" -> "same-site"), method = "GET")) shouldBe Some(403)
      statusCode(Security, request(ValidHeaders + ("Sec-Fetch-Site" -> "same-origin"), method = "GET")) shouldBe None
      statusCode(Security, request(ValidHeaders + ("Sec-Fetch-Site" -> "none"), method = "GET")) shouldBe None
    }

    "refuse cross-site websocket handshakes, which don't require authentication" in {
      val handshake = Map("Host" -> "localhost:8080", "Upgrade" -> "websocket")
      statusCode(Security, request(handshake, method = "GET", isWebSocketUpgrade = true)) shouldBe None
      statusCode(Security, request(handshake + ("Origin" -> "http://attacker.example"), "GET", isWebSocketUpgrade = true)) shouldBe Some(403)
    }

    "refuse requests without valid credentials" in {
      val rejection = Security.check(request(ValidHeaders - "Authorization"))
      rejection.map(_.statusCode) shouldBe Some(401)
      rejection.toSeq.flatMap(_.headers) shouldBe Seq("WWW-Authenticate" -> """Bearer realm="scala-repl-pp"""")
      statusCode(Security, request(ValidHeaders + ("Authorization" -> "Bearer wrong"))) shouldBe Some(401)
      statusCode(Security, request(ValidHeaders + ("Authorization" -> s"Token $Token"))) shouldBe Some(401)
      statusCode(Security, request(ValidHeaders + ("Authorization" -> "Basic not-base64!"))) shouldBe Some(401)
      statusCode(Security, request(ValidHeaders + ("Authorization" -> basic("user", "wrong")))) shouldBe Some(401)
      statusCode(Security, request(ValidHeaders + ("Authorization" -> basic("other", "pass")))) shouldBe Some(401)
    }

    "accept basic auth with the configured username and password, or with the token as password" in {
      statusCode(Security, request(ValidHeaders + ("Authorization" -> basic("user", "pass")))) shouldBe None
      statusCode(Security, request(ValidHeaders + ("Authorization" -> basic("anyone", Token)))) shouldBe None
      statusCode(Security, request(ValidHeaders + ("Authorization" -> s"bearer  $Token"))) shouldBe None
    }

    "require application/json for requests with a body" in {
      statusCode(Security, request(ValidHeaders + ("Content-Type" -> "text/plain"))) shouldBe Some(415)
      statusCode(Security, request(ValidHeaders + ("Content-Type" -> "application/x-www-form-urlencoded"))) shouldBe Some(415)
      statusCode(Security, request(ValidHeaders - "Content-Type")) shouldBe Some(415)
      statusCode(Security, request(ValidHeaders + ("Content-Type" -> "Application/JSON; charset=utf-8"))) shouldBe None
      statusCode(Security, request(ValidHeaders - "Content-Type", method = "GET")) shouldBe None
    }

    "still check host, origin and content type if authentication is disabled" in {
      val noAuth = Security.copy(token = None, usernamePassword = None)
      noAuth.authenticationRequired shouldBe false
      statusCode(noAuth, request(ValidHeaders - "Authorization")) shouldBe None
      statusCode(noAuth, request(ValidHeaders + ("Origin" -> "http://attacker.example"))) shouldBe Some(403)
      statusCode(noAuth, request(ValidHeaders + ("Host" -> "attacker.example"))) shouldBe Some(403)
      statusCode(noAuth, request(ValidHeaders + ("Content-Type" -> "text/plain"))) shouldBe Some(415)
    }
  }

  "fromConfig" should {
    val baseConfig = Config(replpp.Config())

    "allow loopback names and the bind host" in {
      ServerSecurity.fromConfig(baseConfig).allowedHosts shouldBe Some(ServerSecurity.LoopbackHosts)
      ServerSecurity.fromConfig(baseConfig.copy(serverHost = "MyHost.local", serverAllowedHosts = Seq("[fd00::1]:8080")))
        .allowedHosts shouldBe Some(ServerSecurity.LoopbackHosts ++ Set("myhost.local", "fd00::1"))
    }

    "not check the Host header when binding to all interfaces, unless hosts are configured" in {
      ServerSecurity.fromConfig(baseConfig.copy(serverHost = "0.0.0.0")).allowedHosts shouldBe None
      ServerSecurity.fromConfig(baseConfig.copy(serverHost = "::")).allowedHosts shouldBe None
      ServerSecurity.fromConfig(baseConfig.copy(serverHost = "0.0.0.0", serverAllowedHosts = Seq("joern.internal")))
        .allowedHosts shouldBe Some(ServerSecurity.LoopbackHosts + "joern.internal")
      ServerSecurity.fromConfig(baseConfig.copy(serverAllowedHosts = Seq("*"))).allowedHosts shouldBe None
    }

    "take over credentials and normalized origins" in {
      val security = ServerSecurity.fromConfig(baseConfig.copy(
        serverAuthUsername = Some("user"),
        serverAuthPassword = Some("pass"),
        serverAuthToken = Some(Token),
        serverAllowedOrigins = Seq("HTTP://LocalHost:3000/")
      ))
      security.usernamePassword shouldBe Some(UsernamePasswordAuth("user", "pass"))
      security.token shouldBe Some(Token)
      security.allowedOrigins shouldBe Set("http://localhost:3000")
    }
  }

  "generateToken" should {
    "generate distinct, url-safe tokens with 256 bits of entropy" in {
      val tokens = (1 to 10).map(_ => ServerSecurity.generateToken())
      tokens.distinct.size shouldBe tokens.size
      tokens.foreach { token =>
        token should fullyMatch regex "[A-Za-z0-9_-]{43}"
      }
    }
  }

  "readTokenFile" should {
    "trim the token and refuse empty or missing files" in {
      val tokenFile = Files.createTempFile("srp-token", ".txt")
      try {
        Files.writeString(tokenFile, s"  $Token\n")
        ServerSecurity.readTokenFile(tokenFile) shouldBe Right(Token)
        Files.writeString(tokenFile, "\n")
        ServerSecurity.readTokenFile(tokenFile).isLeft shouldBe true
      } finally Files.delete(tokenFile)
      ServerSecurity.readTokenFile(tokenFile).isLeft shouldBe true
    }
  }

  "UsernamePasswordAuth.toString" should {
    "not reveal the password" in {
      UsernamePasswordAuth("user", "pass").toString should not include "pass"
    }
  }
}
