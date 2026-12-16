package org.simplemodeling.textus.ai.provider.openai

import java.nio.file.{Files, LinkOption, Path}
import java.nio.file.attribute.{PosixFileAttributes, PosixFilePermission}
import java.time.{Instant, LocalDate, ZoneOffset}
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.control.NonFatal
import io.circe.Json
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.configuration.{ConfigurationOrigin, ConfigurationResolution, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.record.Record
import org.goldenport.schema.XSemiStructuredData

/**
  * @since   Nov. 28, 2026
  * @version Dec.  6, 2026
  */
/** Evidence is captured from the owning host's home configuration, never from
  * request claims. The host is responsible for maintaining its conservative
  * external-use and sizing evidence and protecting this configuration file.
  */
private[ai] final class OpenAiHostEvidenceVerifier private (
  evidence: Json,
  clock: () => Instant,
  machineLedger: Boolean
) extends OpenAiGroupAllocationVerifier with OpenAiRequestSizingVerifier {
  private def document: Option[Json] = Some(evidence)
  private def fields(j: Json, names: Set[String]): Boolean = j.asObject.exists(_.keys.toSet == names)
  private def str(j: Json, name: String): Option[String] = j.hcursor.get[String](name).toOption.filter(s =>
    s.nonEmpty && s == s.trim && s.length <= 512 && !s.exists(_.isControl))
  private def num(j: Json, name: String): Option[Long] = j.hcursor.get[Long](name).toOption
  private def instant(j: Json, name: String): Option[Instant] = str(j, name).flatMap(s => Try(Instant.parse(s)).toOption)
  private def active(from: Instant, until: Instant, now: Instant): Boolean =
    from.isBefore(until) && !now.isBefore(from) && now.isBefore(until)

  def refreshDailyGroups(connection: OpenAiRuntimeConfig, now: Instant): Option[Vector[OpenAiLedgerBackedAllowance.Group]] = {
    import OpenAiLedgerBackedAllowance.*
    val day = now.atZone(ZoneOffset.UTC).toLocalDate
    val groups = evidence.hcursor.get[Vector[Json]]("groups").toOption.getOrElse(Vector.empty).flatMap { j =>
      for {
        organization <- str(j, "organization").filter(_.matches("[A-Za-z0-9_-]+")).filter(v => connection.organization.forall(_ == v))
        project <- str(j, "project").filter(_.matches("[A-Za-z0-9_-]+")).filter(v => connection.project.forall(_ == v))
        model <- str(j, "model")
        pool <- str(j, "modelPool").filter(isDailyPool(model, _))
        _ <- str(j, "day").filter(_ == day.toString)
        limit <- num(j, "limitTokens").filter(_ > 0)
        external <- num(j, "externalTokens").filter(v => v >= 0 && v <= limit)
        from <- instant(j, "validFrom")
        until <- instant(j, "expiresAt")
        _ <- Option.when(active(from, until, now))(())
        allocationsource <- str(j, "allocationProvenance")
        externalsource <- str(j, "externalProvenance")
        input <- num(j, "inputTokenCeiling").filter(v => v > 0 && v <= 20000000L)
        output <- num(j, "maxOutputTokens").filter(v => v > 0 && v <= 128000L).map(_.toInt)
      } yield Group(Allocation(organization, project, model, pool, input, output, 0L,
        Some(Daily(day, limit, Window(from, until, allocationsource))), None, None,
        _current_sizing(connection, model), Some(output), Some(output)), external, externalsource, machineLedger)
    }
    Option.when(connection.endpoint.toString == "https://api.openai.com" &&
      validGroupSet(groups) && groupsAreCurrent(groups, this, now))(groups)
  }

  private def _current_sizing(connection: OpenAiRuntimeConfig, model: String): Option[OpenAiLedgerBackedAllowance.Sizing] = {
    val endpoint = connection.endpoint.toString
    val format = "chat-completions-bounded-record-v1"
    evidence.hcursor.get[Vector[Json]]("sizing").toOption.toVector.flatten.iterator.flatMap { j =>
      for {
        _ <- str(j, "model").filter(_ == model)
        _ <- str(j, "endpoint").filter(_ == endpoint)
        _ <- str(j, "format").filter(_ == format)
        perbyte <- num(j, "tokensPerByte")
        overhead <- num(j, "overheadTokens")
        source <- str(j, "provenance")
        _ <- Option.when(verify(endpoint, model, format, perbyte, overhead, source))(())
      } yield OpenAiLedgerBackedAllowance.Sizing(model, format, perbyte, overhead, source)
    }.nextOption()
  }

  def verify(organization: String, project: String, model: String, modelPool: String,
      day: LocalDate, limitTokens: Long, externalTokens: Long, validFrom: Instant, expiresAt: Instant,
      allocationProvenance: String, externalProvenance: String, inputTokenCeiling: Long,
      maxOutputTokens: Int): Boolean = try {
    val now = clock()
    val subjects = document.toVector.flatMap(_.hcursor.get[Vector[Json]]("groups").toOption.toVector.flatten).filter { j =>
      str(j, "organization").contains(organization) && str(j, "project").contains(project) &&
      str(j, "model").contains(model) && str(j, "modelPool").contains(modelPool) &&
      str(j, "day").flatMap(s => Try(LocalDate.parse(s)).toOption).contains(day)
    }
    def window(j: Json): Option[Boolean] = for {
      from <- instant(j, "validFrom")
      until <- instant(j, "expiresAt")
      if from.isBefore(until)
    } yield active(from, until, now)
    val current = subjects.filter(j => window(j).contains(true))
    subjects.forall(j => window(j).isDefined) && current.size == 1 && current.exists { j =>
      fields(j, Set("organization", "project", "model", "modelPool", "day", "limitTokens", "externalTokens",
        "validFrom", "expiresAt", "allocationProvenance", "externalProvenance", "inputTokenCeiling", "maxOutputTokens")) &&
      day == now.atZone(ZoneOffset.UTC).toLocalDate && limitTokens > 0 && externalTokens >= 0 &&
      externalTokens <= limitTokens && inputTokenCeiling > 0 && maxOutputTokens > 0 &&
      num(j, "limitTokens").contains(limitTokens) && num(j, "externalTokens").contains(externalTokens) &&
      num(j, "inputTokenCeiling").contains(inputTokenCeiling) && num(j, "maxOutputTokens").contains(maxOutputTokens.toLong) &&
      instant(j, "validFrom").contains(validFrom) && instant(j, "expiresAt").contains(expiresAt) &&
      active(validFrom, expiresAt, now) &&
      str(j, "allocationProvenance").contains(allocationProvenance) && str(j, "externalProvenance").contains(externalProvenance)
    }
  } catch { case NonFatal(_) => false }

  def verify(endpoint: String, model: String, format: String, tokensPerByte: Long,
      overheadTokens: Long, provenance: String): Boolean = try {
    val now = clock()
    val subjects = document.toVector.flatMap(_.hcursor.get[Vector[Json]]("sizing").toOption.toVector.flatten).filter { j =>
      str(j, "endpoint").contains(endpoint) && str(j, "model").contains(model) && str(j, "format").contains(format)
    }
    def window(j: Json): Option[Boolean] = for {
      from <- instant(j, "validFrom")
      until <- instant(j, "expiresAt")
      if from.isBefore(until)
    } yield active(from, until, now)
    val current = subjects.filter(j => window(j).contains(true))
    subjects.forall(j => window(j).isDefined) && current.size == 1 && current.exists { j =>
      fields(j, Set("endpoint", "model", "format", "tokensPerByte", "overheadTokens", "provenance", "validFrom", "expiresAt")) &&
      tokensPerByte > 0 && overheadTokens > 0 && num(j, "tokensPerByte").contains(tokensPerByte) &&
      num(j, "overheadTokens").contains(overheadTokens) && str(j, "provenance").contains(provenance) &&
      (for { from <- instant(j, "validFrom"); until <- instant(j, "expiresAt") } yield active(from, until, now)).contains(true)
    }
  } catch { case NonFatal(_) => false }
}

/** An immutable host observation of one actually available promotional allocation. */
private[ai] final case class OpenAiHostCreditEvidence(
  allocation: OpenAiCreditAllocation,
  modelPool: String,
  requestMicrounits: Long
) {
  def verifier(clock: () => Instant): OpenAiCreditGrantVerifier = new OpenAiCreditGrantVerifier {
    override def verifyAllocation(value: OpenAiCreditAllocation): Boolean =
      value == allocation && _active_(clock())

    def verify(grant: OpenAiCreditGrant): Boolean =
      _active_(clock()) && grant.request.scope.organization == allocation.organization &&
        grant.request.scope.modelPool == modelPool && grant.allocationId == allocation.allocationId &&
        grant.validFrom == allocation.validFrom && grant.expiresAt == allocation.expiresAt &&
        grant.allocationMicrounits == allocation.allocationMicrounits &&
        grant.allocationProvenance == allocation.allocationProvenance && grant.requestMicrounits == requestMicrounits

    private def _active_(now: Instant): Boolean =
      !now.isBefore(allocation.validFrom) && now.isBefore(allocation.expiresAt)
  }

  def matches(value: OpenAiLedgerBackedAllowance.Allocation): Boolean =
    value.organization == allocation.organization && value.project == allocation.project &&
      value.modelPool == modelPool && value.fullCostMicros == requestMicrounits && value.credit.exists { credit =>
        credit.id == allocation.allocationId && credit.limit == allocation.allocationMicrounits &&
          credit.window.from == allocation.validFrom && credit.window.until == allocation.expiresAt &&
          credit.window.provenance == allocation.allocationProvenance
      }
}

private[ai] object OpenAiHostCreditEvidence {
  val configurationKey = "textus.ai.bounded-task.openai-credit-host-evidence"

  def fromConfiguration(configuration: ResolvedConfiguration): Option[OpenAiHostCreditEvidence] =
    OpenAiHostEvidenceVerifier.trustedHomeRecord(configuration, configurationKey)
      .flatMap(XSemiStructuredData.toJson(_).toOption).flatMap(parse)

  def parse(json: Json): Option[OpenAiHostCreditEvidence] = {
    val c = json.hcursor
    def _text_(key: String): Option[String] = c.get[String](key).toOption.filter(s =>
      s.nonEmpty && s == s.trim && s.length <= 512 && !s.exists(_.isControl))
    def _id_(key: String): Option[String] = _text_(key).filter(_.matches("[A-Za-z0-9_-]+"))
    def _instant_(key: String): Option[Instant] = _text_(key).flatMap(s => Try(Instant.parse(s)).toOption)
    for {
      obj <- json.asObject
      if obj.keys.toSet == Set("version", "organization", "project", "allocationId", "modelPool",
        "limitMicros", "requestMicros", "validFrom", "expiresAt", "provenance", "dailyAllowanceExcluded")
      if c.get[Int]("version").toOption.contains(1)
      if c.get[Boolean]("dailyAllowanceExcluded").toOption.contains(true)
      organization <- _id_("organization")
      project <- _id_("project")
      id <- _id_("allocationId")
      pool <- _id_("modelPool")
      limit <- c.get[Long]("limitMicros").toOption.filter(_ > 0)
      request <- c.get[Long]("requestMicros").toOption.filter(n => n > 0 && n <= limit)
      from <- _instant_("validFrom")
      until <- _instant_("expiresAt").filter(from.isBefore)
      provenance <- _text_("provenance")
    } yield OpenAiHostCreditEvidence(OpenAiCreditAllocation(organization, project, id, from, until, limit, provenance),
      pool, request)
  }
}

private[ai] object OpenAiHostEvidenceVerifier {
  val configurationKey = "textus.ai.bounded-task.openai-host-evidence"

  enum ApiKey(val key: String) {
    case Daily extends ApiKey("textus.ai.openai.api-key")
    case Prepaid extends ApiKey("textus.ai.bounded-task.openai-prepaid.api-key")
  }

  // The launcher-selected Home anchors credential file trust, independently of request configuration.
  private[openai] def _home_path: Option[Path] =
    Try(System.getProperty("user.home")).toOption.flatMap(Option(_)) // cncf-car-lint: ignore
      .flatMap(s => Try(Path.of(s).toAbsolutePath.normalize()).toOption)

  /** Trust only the final value and its winning credential or Textus Home file. */
  private def _trusted_home_value(configuration: ResolvedConfiguration, key: String,
      homeroot: Option[Path], admitcncfkey: Boolean = false): Option[ConfigurationValue] = try {
    for {
      resolution <- configuration.trace.get(key)
      if configuration.configuration.values.get(key).contains(resolution.finalValue)
      if resolution.sourceType.contains("file")
      source <- resolution.sourceId
      rawpath <- Try(Path.of(source)).toOption.filter(_.isAbsolute)
      home <- homeroot
      if (resolution.origin == ConfigurationOrigin.Home &&
        rawpath.normalize().startsWith(home.resolve(".textus"))) ||
        (admitcncfkey && _trusted_cncf_key_file(resolution, rawpath, home))
    } yield resolution.finalValue
  } catch { case NonFatal(_) => None }

  private def _trusted_cncf_key_file(resolution: ConfigurationResolution, path: Path, home: Path): Boolean = {
    val directory = home.resolve(".cncf")
    val yaml = directory.resolve("config.yaml")
    val json = directory.resolve("config.json")
    // The installed launcher forwards Home YAML as an explicit file. It can
    // then outrank sources that would have overridden it at its native Home rank.
    val trustedorigin = resolution.origin match {
      case ConfigurationOrigin.Home => path == yaml || path == json
      case ConfigurationOrigin.Arguments => path == yaml && !resolution.history.exists { prior =>
        prior.origin match {
          case ConfigurationOrigin.Project | ConfigurationOrigin.Cwd |
              ConfigurationOrigin.Environment | ConfigurationOrigin.Arguments => true
          case _ => false
        }
      }
      case _ => false
    }
    trustedorigin && _owner_only_cncf_file(home, path.getFileName)
  }

  private def _owner_only_cncf_file(home: Path, filename: Path): Boolean = {
    import PosixFilePermission.*
    val root = home.toRealPath()
    val directory = root.resolve(".cncf")
    // Host credential admission must compare owner and mode without following file or directory symlinks.
    val owner = Files.getOwner(root) // cncf-car-lint: ignore
    val parent = Files.readAttributes(directory, classOf[PosixFileAttributes], LinkOption.NOFOLLOW_LINKS) // cncf-car-lint: ignore
    val file = Files.readAttributes(directory.resolve(filename), classOf[PosixFileAttributes], LinkOption.NOFOLLOW_LINKS) // cncf-car-lint: ignore
    val permissions = file.permissions().asScala
    parent.isDirectory && parent.owner() == owner &&
      !parent.permissions().contains(GROUP_WRITE) && !parent.permissions().contains(OTHERS_WRITE) &&
      file.isRegularFile && file.owner() == owner && permissions.contains(OWNER_READ) &&
      permissions.forall(Set(OWNER_READ, OWNER_WRITE))
  }

  private[openai] def _trusted_home_api_key(configuration: ResolvedConfiguration, credential: ApiKey,
      homeroot: Option[Path]): Option[String] =
    _trusted_home_value(configuration, credential.key, homeroot, admitcncfkey = true).collect {
      case ConfigurationValue.StringValue(value)
          if value.nonEmpty && !value.exists(character => character.isWhitespace || character.isControl) => value
    }

  private[ai] def trustedHomeRecord(configuration: ResolvedConfiguration, key: String): Option[Record] =
    _trusted_home_value(configuration, key, _home_path).flatMap(_ => configuration.get[Record](key).toOption.flatten)

  private[ai] def trustedHomeString(configuration: ResolvedConfiguration, key: String): Option[String] =
    _trusted_home_string(configuration, key, _home_path)

  private[openai] def _trusted_home_string(configuration: ResolvedConfiguration, key: String,
      homeroot: Option[Path]): Option[String] =
    _trusted_home_value(configuration, key, homeroot).collect { case ConfigurationValue.StringValue(value) => value }

  private[ai] def trustedHomePercentage(configuration: ResolvedConfiguration, key: String): Option[Int] =
    _trusted_home_value(configuration, key, _home_path).flatMap {
      case ConfigurationValue.NumberValue(value) if value.isValidInt => Some(value.toInt)
      case ConfigurationValue.StringValue(value) if value.matches("[0-9]{1,3}") => value.toIntOption
      case _ => None
    }.filter(value => value >= 0 && value <= 100)

  def fromConfiguration(configuration: ResolvedConfiguration,
      clock: () => Instant = () => RuntimeConfig.DEFAULT_EXECUTION_CLOCK.clock.instant()): Option[OpenAiHostEvidenceVerifier] =
    trustedHomeRecord(configuration, configurationKey)
      .flatMap(XSemiStructuredData.toJson(_).toOption).flatMap(fromEvidence(_, clock))

  private[ai] def fromEvidence(json: Json, clock: () => Instant = () => RuntimeConfig.DEFAULT_EXECUTION_CLOCK.clock.instant(),
      machineLedger: Boolean = false): Option[OpenAiHostEvidenceVerifier] =
    for {
      obj <- json.asObject
      if obj.keys.toSet == Set("version", "groups", "sizing")
      if json.hcursor.get[Int]("version").toOption.contains(1)
      groups <- json.hcursor.get[Vector[Json]]("groups").toOption
      sizing <- json.hcursor.get[Vector[Json]]("sizing").toOption
      if groups.size <= 64 && sizing.size <= 64
    } yield new OpenAiHostEvidenceVerifier(json, clock, machineLedger)
}
