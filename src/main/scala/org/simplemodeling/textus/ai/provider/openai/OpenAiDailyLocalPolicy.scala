package org.simplemodeling.textus.ai.provider.openai

import java.time.{Instant, ZoneOffset}
import io.circe.Json
import org.goldenport.configuration.ResolvedConfiguration
import org.goldenport.record.Record
import org.goldenport.schema.XSemiStructuredData
import scala.util.Try

/**
  * @since   Dec.  3, 2026
  * @version Dec.  6, 2026
  */
/** Operator-approved allocation for a single shared ledger or an exclusive host share. */
private[ai] object OpenAiDailyLocalPolicy {
  val configurationKey = "textus.ai.bounded-task.openai-daily-local-policy"
  val machineShareKey = "textus.ai.bounded-task.openai-daily-machine-share-percent"

  final case class Policy(mode: String, organization: String, project: String, validFrom: Instant, expiresAt: Instant,
      provenance: String, groups: Vector[Json], sizing: Vector[Json]) {
    def evidence(connection: OpenAiRuntimeConfig, share: Int, now: Instant,
        clock: () => Instant): Option[OpenAiHostEvidenceVerifier] = {
      val day = now.atZone(ZoneOffset.UTC).toLocalDate
      val start = day.atStartOfDay(ZoneOffset.UTC).toInstant
      val reset = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant
      val until = if (expiresAt.isBefore(reset)) expiresAt else reset
      val account = connection.organization.contains(organization) && connection.project.contains(project)
      if (!account || share < 0 || share > 100 || start.isBefore(validFrom) || !now.isBefore(until) ||
          (mode == "single-machine" && share != 100)) None
      else {
        val current = groups.map(_.mapObject(_.add("organization", Json.fromString(organization))
          .add("project", Json.fromString(project)).add("day", Json.fromString(day.toString))
          .add("validFrom", Json.fromString(start.toString)).add("expiresAt", Json.fromString(until.toString))
          .add("allocationProvenance", Json.fromString(provenance))
          .add("externalProvenance", Json.fromString(s"operator-assigned-local-ledger:$mode"))
          .add("externalTokens", Json.fromLong(0L))))
        val currentsizing = sizing.map(_.mapObject(_.add("validFrom", Json.fromString(start.toString))
          .add("expiresAt", Json.fromString(until.toString))))
        val document = Json.obj("version" -> Json.fromInt(1), "groups" -> Json.fromValues(current),
          "sizing" -> Json.fromValues(currentsizing))
        OpenAiHostEvidenceVerifier.fromEvidence(document, clock, machineLedger = true).filter { verifier =>
          verifier.refreshDailyGroups(connection, now).exists(_.size == groups.size)
        }
      }
    }
  }

  /** A host allocation cannot be widened by project/CLI values or malformed overrides. */
  def disabled(configuration: Option[ResolvedConfiguration]): Boolean =
    configuration.flatMap(OpenAiHostEvidenceVerifier.trustedHomePercentage(_, machineShareKey)).contains(0)

  def machineShare(configuration: Option[ResolvedConfiguration], policy: Option[Policy]): Option[Int] = {
    val declared = configuration.exists(_.configuration.values.contains(machineShareKey))
    val trusted = configuration.flatMap(OpenAiHostEvidenceVerifier.trustedHomePercentage(_, machineShareKey))
    policy match {
      case _ if trusted.contains(0) => trusted
      case Some(value) if value.mode == "assigned" => trusted
      case Some(_) => trusted.orElse(Option.when(!declared)(100)).filter(_ == 100)
      case None if !declared => Some(100)
      case None => configuration.flatMap(_.configuration.values.get(machineShareKey)).flatMap {
        case org.goldenport.configuration.ConfigurationValue.StringValue("100") => Some(100)
        case org.goldenport.configuration.ConfigurationValue.NumberValue(value) if value == BigDecimal(100) => Some(100)
        case _ => None
      }
    }
  }

  def parse(record: Record): Option[Policy] = for {
    j <- XSemiStructuredData.toJson(record).toOption
    _ <- j.asObject.filter(_.keys.toSet == Set("version", "mode", "organization", "project", "validFrom", "expiresAt",
      "provenance", "groups", "sizing"))
    _ <- j.hcursor.get[Int]("version").toOption.filter(_ == 1)
    mode <- j.hcursor.get[String]("mode").toOption.filter(Set("single-machine", "assigned"))
    organization <- j.hcursor.get[String]("organization").toOption.filter(_.matches("[A-Za-z0-9_-]+"))
    project <- j.hcursor.get[String]("project").toOption.filter(_.matches("[A-Za-z0-9_-]+"))
    from <- j.hcursor.get[String]("validFrom").toOption.flatMap(s => Try(Instant.parse(s)).toOption)
    until <- j.hcursor.get[String]("expiresAt").toOption.flatMap(s => Try(Instant.parse(s)).toOption)
    _ <- Option.when(from.isBefore(until) && from == from.atZone(ZoneOffset.UTC).toLocalDate.atStartOfDay(ZoneOffset.UTC).toInstant)(())
    provenance <- j.hcursor.get[String]("provenance").toOption.filter(s => s.nonEmpty && s.length <= 512 && s == s.trim && !s.exists(_.isControl))
    groups <- j.hcursor.get[Vector[Json]]("groups").toOption.filter(_.forall(_.asObject.exists(_.keys.toSet ==
      Set("model", "modelPool", "limitTokens", "inputTokenCeiling", "maxOutputTokens"))))
    sizing <- j.hcursor.get[Vector[Json]]("sizing").toOption.filter(_.forall(_.asObject.exists(_.keys.toSet ==
      Set("endpoint", "model", "format", "tokensPerByte", "overheadTokens", "provenance"))))
  } yield Policy(mode, organization, project, from, until, provenance, groups, sizing)
}
