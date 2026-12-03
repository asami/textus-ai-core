package org.simplemodeling.textus.ai.provider.openai

import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.{KeyFactory, PublicKey, Signature}
import java.security.spec.X509EncodedKeySpec
import java.time.{Clock, Instant, ZoneOffset}
import java.util.Base64
import cats.~>
import io.circe.jawn.JawnParser
import org.goldenport.Consequence
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.context.{ExecutionContext, RuntimeContext}
import org.goldenport.cncf.unitofwork.{UnitOfWork, UnitOfWorkInterpreter, UnitOfWorkOp}
import org.goldenport.protocol.Property
import org.goldenport.record.Record
import scala.util.Try
import scala.util.control.NonFatal

/**
  * @since   Dec.  3, 2026
  * @version Dec.  3, 2026
  */
/** Reads the organization's signed daily evidence through the owning CNCF HTTP grant. */
private[ai] object OpenAiDailyEvidenceSource {
  val configurationKey = "textus.ai.bounded-task.openai-daily-evidence-source"
  private val _max_response_bytes = 65536
  private val _timeout_millis = 5000
  private val _parser = JawnParser(allowDuplicateKeys = false)

  final case class Source(url: URI, key: PublicKey)

  def parse(record: Record): Option[Source] = try {
    for {
      _ <- Option.when(record.fields.map(_.key).toSet == Set("url", "ed25519PublicKey"))(())
      address <- record.getAny("url").collect { case value: String => value }
      uri <- Try(new URI(address)).toOption.filter(_valid_url)
      keytext <- record.getAny("ed25519PublicKey").collect { case value: String => value }.filter(_.length <= 128)
      key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Base64.getDecoder.decode(keytext)))
    } yield Source(uri, key)
  } catch { case NonFatal(_) => None }

  private def _valid_url(uri: URI): Boolean = uri.getScheme == "https" && uri.getHost != null &&
    uri.getRawUserInfo == null && uri.getRawQuery == null && uri.getRawFragment == null &&
    Option(uri.getRawPath).exists(path => path.nonEmpty && path.startsWith("/"))

  def acquire(source: Source, connection: OpenAiRuntimeConfig, component: Component,
      clock: Clock): Consequence[OpenAiHostEvidenceVerifier] = {
    val properties = Vector(
      Property("http.total-timeout-ms", _timeout_millis.toString, None),
      Property("http.max-response-bytes", _max_response_bytes.toString, None),
      Property("http.follow-redirects", "false", None))
    val result = try {
      component.subsystem.flatMap { subsystem =>
        subsystem.httpDriver.map { driver =>
          val parent = subsystem.globalRuntimeContext
          val owner = Component.Context("openai-daily-evidence", parent, component, component.origin)
          lazy val context: ExecutionContext = ExecutionContext.create(runtime)
          lazy val unit = new UnitOfWork(context)
          lazy val runtime: RuntimeContext = new RuntimeContext(
            core = RuntimeContext.core("openai-daily-evidence", Some(owner), owner.observabilityContext, Some(driver)),
            unitofworksupplier = () => unit,
            unitofworkinterpreterfn = new (UnitOfWorkOp ~> Consequence) {
              override def apply[A](op: UnitOfWorkOp[A]): Consequence[A] = new UnitOfWorkInterpreter(unit).interpret(op)
            },
            commitaction = _ => (), abortaction = _ => (), disposeaction = _ => (), token = "openai-daily-evidence")
          new UnitOfWorkInterpreter(unit).interpret(UnitOfWorkOp.HttpGet(source.url.toString,
            headers = Map("Accept" -> "application/json"), properties = properties)).toOption
            .filter(_.code == 200).flatMap(_.getString)
        }.flatten
      }
    } catch { case NonFatal(_) => None }
    result match {
      case Some(body) => validate(source, connection, body, clock.instant(), () => clock.instant()).fold(
        Consequence.configurationInvalid(s"Cannot validate $configurationKey for today's UTC allowance"))(Consequence.success)
      case None => Consequence.configurationInvalid(s"Cannot acquire $configurationKey through the configured HTTP grant")
    }
  }

  private[ai] def validate(source: Source, connection: OpenAiRuntimeConfig, body: String,
      now: Instant, clock: () => Instant): Option[OpenAiHostEvidenceVerifier] = try {
    val day = now.atZone(ZoneOffset.UTC).toLocalDate.toString
    for {
      _ <- Option.when(body.getBytes(StandardCharsets.UTF_8).length <= _max_response_bytes)(())
      organization <- connection.organization
      project <- connection.project
      envelope <- _parser.parse(body).toOption
      _ <- envelope.asObject.filter(_.keys.toSet == Set("payload", "signature"))
      payload <- envelope.hcursor.get[String]("payload").toOption.map(Base64.getDecoder.decode)
      signature <- envelope.hcursor.get[String]("signature").toOption.map(Base64.getDecoder.decode).filter(_.length == 64)
      verifier = Signature.getInstance("Ed25519")
      _ = verifier.initVerify(source.key)
      _ = verifier.update(payload)
      _ <- Option.when(verifier.verify(signature))(())
      document <- _parser.parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString).toOption
      _ <- document.asObject.filter(_.keys.toSet == Set("version", "organization", "project", "utcDay", "groups", "sizing"))
      _ <- document.hcursor.get[String]("organization").toOption.filter(_ == organization)
      _ <- document.hcursor.get[String]("project").toOption.filter(_ == project)
      _ <- document.hcursor.get[String]("utcDay").toOption.filter(_ == day)
      groups <- document.hcursor.get[Vector[io.circe.Json]]("groups").toOption.filter(_.forall { group =>
        group.hcursor.get[String]("organization").toOption.contains(organization) &&
          group.hcursor.get[String]("project").toOption.contains(project) &&
          group.hcursor.get[String]("day").toOption.contains(day)
      })
      evidence <- OpenAiHostEvidenceVerifier.fromEvidence(
        document.mapObject(_.remove("organization").remove("project").remove("utcDay")), clock)
      _ <- evidence.refreshDailyGroups(connection, now).filter(_.size == groups.size)
    } yield evidence
  } catch { case NonFatal(_) => None }
}
