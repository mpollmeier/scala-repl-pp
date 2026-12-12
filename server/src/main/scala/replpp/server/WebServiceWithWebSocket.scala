package replpp.server

import cask.model.Response
import io.undertow.server.{HttpHandler, HttpServerExchange}
import io.undertow.server.handlers.BlockingHandler
import io.undertow.util.{Headers, HttpString}
import org.slf4j.LoggerFactory
import ujson.Obj

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import scala.util.{Failure, Success, Try}

trait HasUUID { def uuid: UUID }

/** Base class for a cask web service whose clients post work via HTTP and get notified about results via websocket.
  * Every request (including websocket handshakes) first has to pass the checks of the given [[ServerSecurity]].
  */
abstract class WebServiceWithWebSocket[T <: HasUUID](
  override val host: String,
  override val port: Int,
  security: ServerSecurity) extends cask.MainRoutes {
  protected val logger = LoggerFactory.getLogger(getClass)

  override def defaultHandler: BlockingHandler = {
    val handler = super.defaultHandler
    handler.setRootHandler(new RequestGuard(security, handler.getHandler))
  }

  private var openConnections        = Set.empty[cask.WsChannelActor]
  private val resultMap              = new ConcurrentHashMap[UUID, (T, Boolean)]()

  def handler(): cask.WebsocketResult = {
    cask.WsHandler { connection =>
      connection.send(cask.Ws.Text("connected"))
      openConnections += connection
      cask.WsActor {
        case cask.Ws.Error(e) =>
          logger.error("Connection error", e)
          openConnections -= connection
        case cask.Ws.Close(_, _) | cask.Ws.ChannelClosed() =>
          logger.debug("Connection closed.")
          openConnections -= connection
      }
    }
  }

  def getResult(uuidParam: String): Response[Obj] = {
    Try(UUID.fromString(uuidParam)) match {
      case Success(uuid) if !resultMap.containsKey(uuid) =>
        Response(ujson.Obj("success" -> false, "err" -> "No result (yet?) found for specified UUID"), 200)
      case Success(uuid) =>
        val (result, success) = resultMap.remove(uuid)
        Response(resultToJson(result, success), 200)
      case Failure(_) =>
        Response(ujson.Obj("success" -> false, "err" -> "UUID parameter is incorrectly formatted"), 200)
    }
  }

  def returnResult(result: T): Unit = {
    resultMap.put(result.uuid, (result, true))
    openConnections.foreach { connection =>
      connection.send(cask.Ws.Text(result.uuid.toString))
    }
    Response(ujson.Obj("success" -> true, "uuid" -> result.uuid.toString), 200)
  }

  def resultToJson(result: T, success: Boolean): Obj

  initialize()
}

/** Refuses requests that don't pass [[ServerSecurity.check]], before cask dispatches them to any route. */
class RequestGuard(security: ServerSecurity, next: HttpHandler) extends HttpHandler {
  private val logger = LoggerFactory.getLogger(getClass)

  override def handleRequest(exchange: HttpServerExchange): Unit = {
    val headers = exchange.getRequestHeaders
    val request = RequestInfo(
      method = exchange.getRequestMethod.toString,
      isWebSocketUpgrade = "websocket".equalsIgnoreCase(headers.getFirst(Headers.UPGRADE)),
      header = name => Option(headers.getFirst(name))
    )
    security.check(request) match {
      case None => next.handleRequest(exchange)
      case Some(rejection) =>
        logger.warn(s"refused ${request.method} ${exchange.getRequestPath} from ${exchange.getSourceAddress}: " +
          s"${rejection.statusCode} ${rejection.message}")
        exchange.setStatusCode(rejection.statusCode)
        exchange.getResponseHeaders.put(Headers.CONTENT_TYPE, "application/json")
        rejection.headers.foreach { case (name, value) => exchange.getResponseHeaders.put(new HttpString(name), value) }
        exchange.getResponseSender.send(ujson.Obj("success" -> false, "err" -> rejection.message).render())
    }
  }
}


