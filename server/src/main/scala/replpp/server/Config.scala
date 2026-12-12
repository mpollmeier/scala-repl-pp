package replpp.server

import replpp.shaded.scopt.{OParser, OParserBuilder}

import java.nio.file.Paths

/** @param serverAuthToken
  *   secret that clients send as `Authorization: Bearer <token>` (or as basic auth password)
  * @param serverNoAuth
  *   explicitly run without any authentication. Otherwise, if no credentials are configured, a random token is
  *   generated at startup.
  * @param serverAllowedHosts
  *   additional values accepted in the `Host` request header, `*` disables the check. See [[ServerSecurity]].
  * @param serverAllowedOrigins
  *   browser origins (e.g. `http://localhost:3000`) that may send requests. By default no browser origin may.
  * @param serverAuthTokenEnvVar
  *   name of the environment variable the token is read from, mentioned in messages to the user. Applications that
  *   embed the server and read the token from their own variable set this accordingly.
  */
case class Config(baseConfig: replpp.Config,
                  serverHost: String = "localhost",
                  serverPort: Int = 8080,
                  serverAuthUsername: Option[String] = None,
                  serverAuthPassword: Option[String] = None,
                  serverAuthToken: Option[String] = None,
                  serverNoAuth: Boolean = false,
                  serverAllowedHosts: Seq[String] = Seq.empty,
                  serverAllowedOrigins: Seq[String] = Seq.empty,
                  serverAuthTokenEnvVar: String = ServerSecurity.AuthTokenEnvVar) {

  def requiresGeneratedToken: Boolean =
    !serverNoAuth && serverAuthToken.isEmpty && serverAuthUsername.isEmpty && serverAuthPassword.isEmpty
}

object Config {

  /** Checks for contradicting or unsafe server settings. */
  def validate(config: Config): Either[String, Unit] = {
    val hasCredentials =
      config.serverAuthToken.isDefined || config.serverAuthUsername.isDefined || config.serverAuthPassword.isDefined
    if (config.serverNoAuth && hasCredentials)
      Left(s"--server-no-auth cannot be combined with credentials (--server-auth-*, ${config.serverAuthTokenEnvVar})")
    else if (config.serverAuthUsername.isDefined != config.serverAuthPassword.isDefined)
      Left("--server-auth-username and --server-auth-password must be given together")
    else if (config.serverAuthToken.exists(_.isBlank))
      Left("the server auth token must not be empty")
    else if (config.serverAllowedOrigins.exists(origin => Set("*", "null").contains(ServerSecurity.normalizeOrigin(origin))))
      Left("--server-allowed-origin must be a concrete origin like http://localhost:3000, not '*' or 'null'")
    else Right(())
  }

  /** @param env
    *   environment variables, used to look up the auth token in [[ServerSecurity.AuthTokenEnvVar]]
    */
  def parse(args: Array[String], env: Map[String, String] = sys.env): Config = {
    given builder: OParserBuilder[Config] = OParser.builder[Config]
    import builder.*
    val parser = OParser.sequence(
      programName("scala-repl-pp-server"),
      replpp.Config.opts.predef((x, c) => c.copy(baseConfig = c.baseConfig.copy(predefFiles = c.baseConfig.predefFiles :+ x))),
      replpp.Config.opts.runBefore((x, c) => c.copy(baseConfig = c.baseConfig.copy(runBefore = c.baseConfig.runBefore :+ x))),
      replpp.Config.opts.runAfter((x, c) => c.copy(baseConfig = c.baseConfig.copy(runAfter = c.baseConfig.runAfter :+ x))),
      replpp.Config.opts.verbose((_, c) => c.copy(baseConfig = c.baseConfig.copy(verbose = true))),
      replpp.Config.opts.inheritClasspath((_, c) => c.copy(baseConfig = c.baseConfig.copy(classpathConfig = c.baseConfig.classpathConfig.copy(inheritClasspath = true)))),
      replpp.Config.opts.classpathIncludesEntry((x, c) => {
        val bc = c.baseConfig
        val cpc = bc.classpathConfig
        c.copy(baseConfig = bc.copy(classpathConfig = cpc.copy(inheritClasspathIncludes = cpc.inheritClasspathIncludes :+ x)))
      }),
      replpp.Config.opts.classpathExcludesEntry((x, c) => {
        val bc = c.baseConfig
        val cpc = bc.classpathConfig
        c.copy(baseConfig = bc.copy(classpathConfig = cpc.copy(inheritClasspathExcludes = cpc.inheritClasspathExcludes :+ x)))
      }),
      replpp.Config.opts.dependency((x, c) => c.copy(baseConfig = c.baseConfig.copy(classpathConfig = c.baseConfig.classpathConfig.copy(dependencies = c.baseConfig.classpathConfig.dependencies :+ x)))),
      replpp.Config.opts.repo((x, c) => c.copy(baseConfig = c.baseConfig.copy(classpathConfig = c.baseConfig.classpathConfig.copy(resolvers = c.baseConfig.classpathConfig.resolvers :+ x)))),
      replpp.Config.opts.remoteJvmDebug((_, c) => c.copy(baseConfig = c.baseConfig.copy(remoteJvmDebugEnabled = true))),
      replpp.Config.opts.scalacOption((x, c) => c.copy(baseConfig = c.baseConfig.copy(scalacOptions = c.baseConfig.scalacOptions :+ x))),

      note("Server mode"),
      opt[Unit]("colors")
        .action((_, c) => c.copy(baseConfig = c.baseConfig.copy(nocolors = false)))
        .text("use colored output (disabled by default for server mode)"),

      opt[String]("server-host")
        .action((x, c) => c.copy(serverHost = x))
        .text("Hostname on which to expose the REPL server"),

      opt[Int]("server-port")
        .action((x, c) => c.copy(serverPort = x))
        .text("Port on which to expose the REPL server"),

      opt[String]("server-auth-username")
        .action((x, c) => c.copy(serverAuthUsername = Option(x)))
        .text("Basic auth username for the REPL server"),

      opt[String]("server-auth-password")
        .action((x, c) => c.copy(serverAuthPassword = Option(x)))
        .text("Basic auth password for the REPL server - note that command line arguments are visible to other local users, prefer --server-auth-token-file"),

      opt[String]("server-auth-token-file")
        .validate(path => ServerSecurity.readTokenFile(Paths.get(path)).map(_ => ()))
        .action((x, c) => c.copy(serverAuthToken = ServerSecurity.readTokenFile(Paths.get(x)).toOption))
        .text(s"File containing the authentication token for the REPL server (alternatively: env var ${ServerSecurity.AuthTokenEnvVar}). If no credentials are given, a random token is generated and printed at startup."),

      opt[Unit]("server-no-auth")
        .action((_, c) => c.copy(serverNoAuth = true))
        .text("Disable authentication - DANGEROUS: anyone who can reach the server can run arbitrary code"),

      opt[String]("server-allowed-host")
        .unbounded()
        .action((x, c) => c.copy(serverAllowedHosts = c.serverAllowedHosts :+ x))
        .text("Additional host name accepted in the Host header (loopback names and --server-host are always accepted), '*' to accept any. May be given multiple times."),

      opt[String]("server-allowed-origin")
        .unbounded()
        .action((x, c) => c.copy(serverAllowedOrigins = c.serverAllowedOrigins :+ x))
        .text("Browser origin (e.g. http://localhost:3000) allowed to send requests. By default, browser requests from other websites are refused. May be given multiple times."),

      checkConfig(validate),

      help("help").text("Print this help text"),
    )

    val tokenFromEnv = env.get(ServerSecurity.AuthTokenEnvVar).map(_.trim).filter(_.nonEmpty)
    OParser.parse(parser, args, Config(replpp.Config(nocolors = true), serverAuthToken = tokenFromEnv))
      .getOrElse(throw new AssertionError("error while parsing commandline args - see errors above"))
  }
}
