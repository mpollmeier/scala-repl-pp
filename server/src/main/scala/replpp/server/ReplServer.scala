package replpp.server

import cask.model.Response
import org.slf4j.LoggerFactory
import replpp.{Colors, DefaultRunBeforeLines, globalRunBeforeLines, precompilePredefFiles}
import ujson.Obj

import java.io.{PrintWriter, StringWriter}
import java.util.UUID
import scala.util.{Failure, Success}

/** Result of executing a query, containing in particular output received on standard out. */
case class QueryResult(output: String, uuid: UUID, success: Boolean) extends HasUUID

object ReplServer {
  private val logger = LoggerFactory.getLogger(getClass)

  def startHttpServer(serverConfig: Config): Unit = {
    Config.validate(serverConfig).left.foreach(err => throw new IllegalArgumentException(err))
    val security = ServerSecurity.fromConfig(withGeneratedTokenIfRequired(serverConfig))
    warnAboutInsecureSettings(serverConfig, security)

    val baseConfig = precompilePredefFiles(serverConfig.baseConfig)
    val compilerArgs = replpp.compilerArgs(baseConfig)
    val runBeforeCode = DefaultRunBeforeLines(using Colors.BlackWhite) ++ globalRunBeforeLines ++ baseConfig.runBefore
    val embeddedRepl = new EmbeddedRepl(compilerArgs, runBeforeCode, baseConfig.runAfter, baseConfig.verbose)
    Runtime.getRuntime.addShutdownHook(new Thread(() => {
      logger.info("Shutting down embedded repl...")
      embeddedRepl.shutdown()
    }))

    val server = new ReplServer(embeddedRepl, serverConfig.serverHost, serverConfig.serverPort, security)
    logger.info(s"Starting REPL server on ${serverConfig.serverHost}:${serverConfig.serverPort}")
    try {
      server.main(Array.empty)
    } catch {
      case _: java.net.BindException =>
        logger.error(s"Could not bind socket on port ${serverConfig.serverPort} - exiting.")
        embeddedRepl.shutdown()
        System.exit(1)
      case e: Throwable =>
        logger.error("Unhandled exception thrown while attempting to start server - exiting", e)

        embeddedRepl.shutdown()
        System.exit(1)
    }
  }

  /** Without any configured credentials (and without an explicit `serverNoAuth`), generate a random token for this
    * session and print it, like Jupyter does. Otherwise any website the user visits could run code on their machine.
    */
  private def withGeneratedTokenIfRequired(serverConfig: Config): Config = {
    if (!serverConfig.requiresGeneratedToken) serverConfig
    else {
      val token = ServerSecurity.generateToken()
      println(
        s"""REPL server: no credentials configured, generated an authentication token for this session:
           |
           |    $token
           |
           |Send it with each request as `Authorization: Bearer <token>`, or as the basic auth password (any username).
           |To choose your own token, use --server-auth-token-file or the ${serverConfig.serverAuthTokenEnvVar} environment variable.
           |""".stripMargin
      )
      serverConfig.copy(serverAuthToken = Some(token))
    }
  }

  private def warnAboutInsecureSettings(serverConfig: Config, security: ServerSecurity): Unit = {
    val host = serverConfig.serverHost
    if (!security.authenticationRequired) {
      System.err.println(
        s"WARNING: REPL server authentication is DISABLED (--server-no-auth). Anyone who can connect to $host:${serverConfig.serverPort} can run arbitrary code as this user.")
    }
    if (!ServerSecurity.isLoopback(host)) {
      System.err.println(
        s"WARNING: REPL server listens on non-loopback address '$host'. Traffic (including credentials) is unencrypted - use a TLS-terminating reverse proxy for remote access.")
    }
    if (security.allowedHosts.isEmpty) {
      System.err.println(
        "WARNING: REPL server does not check the Host header, which leaves it open to DNS rebinding. Use --server-allowed-host to restrict it.")
    }
  }
}

class ReplServer(repl: EmbeddedRepl,
                 host: String,
                 port: Int,
                 security: ServerSecurity)
  extends WebServiceWithWebSocket[QueryResult](host, port, security) {

  @cask.websocket("/connect")
  override def handler(): cask.WebsocketResult = super.handler()

  @cask.get("/result/:uuidParam")
  override def getResult(uuidParam: String): Response[Obj] = {
    val response = super.getResult(uuidParam)
    logger.debug(s"GET /result/$uuidParam: statusCode=${response.statusCode}")
    response
  }

  @cask.postJson("/query")
  def postQuery(query: String): Response[Obj] = {
    val (uuid, resultFuture) = repl.queryAsync(query.linesIterator)
    logger.debug(s"query[uuid=$uuid, length=${query.length}]: submitted to queue")
    resultFuture.onComplete {
      case Success(output) =>
        logger.debug(s"query[uuid=$uuid]: got result (length=${output.length})")
        returnResult(QueryResult(output, uuid, success = true))
      case Failure(exception) =>
        logger.info(s"query[uuid=$uuid] failed with $exception")
        returnResult(QueryResult(render(exception), uuid, success = false))
    }
    Response(ujson.Obj("success" -> true, "uuid" -> uuid.toString), 200)
  }

  @cask.postJson("/query-sync")
  def postQuerySimple(query: String): Response[Obj] = {
    logger.debug(s"POST /query-sync query.length=${query.length}")
    val result = repl.query(query.linesIterator)
    logger.debug(s"query-sync: got result: length=${result.output.length}")
    Response(ujson.Obj("success" -> true, "stdout" -> result.output, "uuid" -> result.uuid.toString), 200)
  }

  override def resultToJson(result: QueryResult, success: Boolean): Obj = {
    ujson.Obj("success" -> success, "uuid" -> result.uuid.toString, "stdout" -> result.output)
  }

  private def render(throwable: Throwable): String = {
    val sw = new StringWriter
    throwable.printStackTrace(new PrintWriter(sw))
    throwable.getMessage() + System.lineSeparator() + sw.toString()
  }

  initialize()
}
