package org.simplemodeling.textus.ai.runtime

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import org.goldenport.Consequence
import org.goldenport.configuration.{Configuration, ConfigurationValue}
import org.goldenport.configuration.source.file.ConfigTextDecoder
import org.simplemodeling.textus.ai.provider.codex.CodexReasoningLevel
import scala.util.control.NonFatal

/** Resolution of a new caller assignment; retained selections are values, not lookups. */
object AiModelFamilyProfile {
  // The assignment profile is read afresh from the launcher-selected Home.
  private[runtime] def _host_home: Path =
    Path.of(System.getProperty("user.home")) // cncf-car-lint: ignore

  enum Family(val wire: String) {
    case Sol extends Family("sol")
    case Astra extends Family("astra")
    case Terra extends Family("terra")
    case Luna extends Family("luna")
  }
  enum Source(val wire: String) {
    case HomeConf extends Source("home-conf")
    case HomeJson extends Source("home-json")
    case Packaged extends Source("packaged")
  }
  enum Availability(val wire: String) {
    case Available extends Availability("available")
    case Unavailable extends Availability("unavailable")
    case Unknown extends Availability("unknown")
  }
  final case class Selection(family: Family, source: Source, profileRevision: String,
    model: AiDispatchContract.ConcreteModelId, effort: CodexReasoningLevel,
    codexAvailability: Availability)

  val capability: String = "textus-ai.codex-model-family-resolution.v1"
  val assignmentCapability: String = "textus-ai.codex-assignment-resolution.v2"

  enum AssignmentTarget {
    case Explicit(family: Family)
    case Role(role: AiDispatchContract.CallerRole)
  }

  final case class AssignmentRequest(target: AssignmentTarget, effort: CodexReasoningLevel,
    codexAvailability: Availability)

  /** The v2 role mapping applies only to newly resolved assignments. */
  def resolveAssignmentC(request: AssignmentRequest, home: Path): Consequence[Selection] = {
    val family = request.target match {
      case AssignmentTarget.Explicit(value) => value
      case AssignmentTarget.Role(AiDispatchContract.CallerRole.Hardest) => Family.Sol
      case AssignmentTarget.Role(AiDispatchContract.CallerRole.Mechanical) => Family.Luna
      case AssignmentTarget.Role(_) => Family.Terra
    }
    resolveC(family, request.effort, home, request.codexAvailability)
  }

  /** Caller-supplied availability concerns Codex only and does not decide API eligibility. */
  def resolveC(family: Family, effort: CodexReasoningLevel, home: Path,
    codexAvailability: Availability): Consequence[Selection] = Consequence.run {
    for {
      packaged <- _packaged_c
      conf <- _read_c(home.resolve(".textus").resolve("config.conf"))
      json <- _read_c(home.resolve(".textus").resolve("config.json"))
      choice <- _select_c(family, conf, json, packaged)
    } yield Selection(family, choice._2, packaged._1,
      AiDispatchContract.ConcreteModelId(choice._1), effort, codexAvailability)
  }

  /** Explicit reselection is the same operation as a new assignment. */
  def reselectC(family: Family, effort: CodexReasoningLevel, home: Path,
    codexAvailability: Availability): Consequence[Selection] =
    resolveC(family, effort, home, codexAvailability)

  private def _read_c(path: Path): Consequence[Option[Configuration]] =
    try {
      if (Files.notExists(path)) Consequence.success(None)
      else {
        // Read only the fixed Home profile files at the assignment boundary.
        val content = Files.readString(path, StandardCharsets.UTF_8) // cncf-car-lint: ignore
        ConfigTextDecoder.decode(path.getFileName.toString, content).map(Some(_))
      }
    } catch {
      case NonFatal(_) => Consequence.configurationInvalid(s"Cannot read model-family configuration: $path")
    }

  private def _packaged_c: Consequence[(String, Map[String, String])] =
    try {
      Option(getClass.getClassLoader.getResourceAsStream("textus-ai-model-families.json")) match {
      case None => Consequence.configurationInvalid("Missing packaged model-family profile")
      case Some(stream) =>
        val content = scala.util.Using.resource(stream)(s => new String(s.readAllBytes(), StandardCharsets.UTF_8))
        io.circe.parser.decode[Map[String, String]](content).toOption match {
          case Some(values) if values.get("revision").contains("textus-ai.model-families.v1") &&
              Family.values.forall(f => values.get(f.wire).exists(_valid_model)) =>
            Consequence.success(values("revision") -> values)
          case _ => Consequence.configurationInvalid("Invalid packaged model-family profile")
        }
      }
    } catch {
      case NonFatal(_) => Consequence.configurationInvalid("Cannot read packaged model-family profile")
    }

  private def _valid_model(value: String): Boolean =
    value.nonEmpty && value == value.trim && org.goldenport.datatype.ExternalId.isValidValue(value)

  private def _lookup(values: Map[String, ConfigurationValue], key: String): Option[ConfigurationValue] =
    values.get(key).orElse {
      val dot = key.indexOf('.')
      if (dot < 0) None
      else values.get(key.substring(0, dot)) match {
        case Some(ConfigurationValue.ObjectValue(children)) => _lookup(children, key.substring(dot + 1))
        case Some(invalid) => Some(invalid)
        case None => None
      }
    }

  private def _select_c(family: Family, conf: Option[Configuration], json: Option[Configuration],
    packaged: (String, Map[String, String])): Consequence[(String, Source)] = {
    val key = s"textus.ai.model-families.${family.wire}"
    val configured = conf.flatMap(c => _lookup(c.values, key)).map(_ -> Source.HomeConf)
      .orElse(json.flatMap(c => _lookup(c.values, key)).map(_ -> Source.HomeJson))
    configured match {
      case Some((ConfigurationValue.StringValue(value), source)) if _valid_model(value) => Consequence.success(value -> source)
      case Some(_) => Consequence.configurationInvalid(s"Invalid model-family setting: $key")
      case None => Consequence.success(packaged._2(family.wire) -> Source.Packaged)
    }
  }
}
