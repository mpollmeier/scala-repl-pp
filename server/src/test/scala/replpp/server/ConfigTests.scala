package replpp.server

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import replpp.Colors

import java.nio.file.{Files, Paths}

class ConfigTests extends AnyWordSpec with Matchers {
  val apacheRepo = "https://repository.apache.org/content/groups/public"

  "parse server and base config combined" in {
    val parsed = Config.parse(Array(
      "--server-host", "testHost",
      "--server-port", "42",
      "--server-auth-username", "test-user",
      "--server-auth-password", "test-pass",
      "--verbose",
      "--predef", "test-predef.sc",
      "--runBefore", "val foo = 42",
      "--runAfter", """println("goodbye")""",
    ), env = Map.empty)
    parsed.serverHost shouldBe "testHost"
    parsed.serverPort shouldBe 42
    parsed.serverAuthUsername shouldBe Some("test-user")
    parsed.serverAuthPassword shouldBe Some("test-pass")
    parsed.baseConfig.verbose shouldBe true
    parsed.baseConfig.predefFiles shouldBe Seq(Paths.get("test-predef.sc"))
    parsed.baseConfig.runBefore shouldBe Seq("val foo = 42")
    parsed.baseConfig.runAfter shouldBe Seq("""println("goodbye")""")
  }

  "require authentication by default" in {
    val parsed = Config.parse(Array.empty, env = Map.empty)
    parsed.serverAuthToken shouldBe None
    parsed.serverNoAuth shouldBe false
    parsed.requiresGeneratedToken shouldBe true
    parsed.copy(serverAuthToken = Some("token")).requiresGeneratedToken shouldBe false
    parsed.copy(serverAuthUsername = Some("user"), serverAuthPassword = Some("pass")).requiresGeneratedToken shouldBe false
    parsed.copy(serverNoAuth = true).requiresGeneratedToken shouldBe false
  }

  "parse security options" in {
    val tokenFile = Files.createTempFile("srp-token", ".txt")
    try {
      Files.writeString(tokenFile, "token-from-file\n")
      val parsed = Config.parse(Array(
        "--server-auth-token-file", tokenFile.toString,
        "--server-allowed-host", "joern.internal",
        "--server-allowed-host", "10.0.0.5",
        "--server-allowed-origin", "http://localhost:3000",
      ), env = Map(ServerSecurity.AuthTokenEnvVar -> "token-from-env"))
      parsed.serverAuthToken shouldBe Some("token-from-file")
      parsed.serverAllowedHosts shouldBe Seq("joern.internal", "10.0.0.5")
      parsed.serverAllowedOrigins shouldBe Seq("http://localhost:3000")
    } finally Files.delete(tokenFile)
  }

  "read the auth token from the environment" in {
    Config.parse(Array.empty, env = Map(ServerSecurity.AuthTokenEnvVar -> " token-from-env\n"))
      .serverAuthToken shouldBe Some("token-from-env")
    Config.parse(Array("--server-no-auth"), env = Map(ServerSecurity.AuthTokenEnvVar -> "")).serverNoAuth shouldBe true
  }

  "refuse contradicting or unsafe security options" in {
    val base = Config(replpp.Config())
    Config.validate(base) shouldBe Right(())
    Config.validate(base.copy(serverNoAuth = true)) shouldBe Right(())
    Config.validate(base.copy(serverNoAuth = true, serverAuthToken = Some("token"))).isLeft shouldBe true
    Config.validate(base.copy(serverAuthUsername = Some("user"))).isLeft shouldBe true
    Config.validate(base.copy(serverAuthPassword = Some("pass"))).isLeft shouldBe true
    Config.validate(base.copy(serverAuthToken = Some("  "))).isLeft shouldBe true
    Config.validate(base.copy(serverAllowedOrigins = Seq("*"))).isLeft shouldBe true
    Config.validate(base.copy(serverAllowedOrigins = Seq("null"))).isLeft shouldBe true

    assertThrows[AssertionError](Config.parse(Array("--server-auth-username", "user"), env = Map.empty))
    assertThrows[AssertionError](Config.parse(Array("--server-auth-token-file", "/does/not/exist"), env = Map.empty))
  }

}
