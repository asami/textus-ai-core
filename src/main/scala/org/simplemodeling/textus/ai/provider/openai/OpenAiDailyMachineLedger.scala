package org.simplemodeling.textus.ai.provider.openai

import java.nio.file.Path
import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.datastore.{ComponentDataStore, ManagedComponentDataStore}
import org.goldenport.configuration.{Configuration, ResolvedConfiguration}
import scala.util.Try

/**
  * @since   Dec.  3, 2026
  * @version Dec.  3, 2026
  */
private[ai] final case class OpenAiDailyMachineLedger(store: ManagedComponentDataStore)

private[ai] object OpenAiDailyMachineLedger {
  val storeName = "daily-allowance"

  /** The host owns one fixed shared destination. CNCF owns its selection,
    * connectivity probe, resource lease and operation-local context.
    */
  def admitConfigurationC(configuration: Option[ResolvedConfiguration], componentId: ComponentId,
      factoryConfiguration: Vector[Configuration] = Vector.empty): Consequence[Configuration] = {
    val settings = for {
      config <- configuration
      selector <- ComponentDataStore.Request.forComponent(componentId, storeName).canonicalComponentSelector
    } yield {
      val policyaliases = Vector("textus", "cncf").map(prefix => s"$prefix.component.$selector.datastores.$storeName.policy")
      val pathaliases = Vector("textus", "cncf").map(prefix => s"$prefix.local-data.$selector.$storeName.path")
      val policykeys = policyaliases.filter(config.configuration.values.contains)
      val pathkeys = pathaliases.filter(config.configuration.values.contains)
      val policies = policykeys.flatMap(OpenAiHostEvidenceVerifier.trustedHomeString(config, _))
      val paths = pathkeys.flatMap(OpenAiHostEvidenceVerifier.trustedHomeString(config, _))
        .flatMap(value => Try(Path.of(value)).toOption.filter(path =>
          path.isAbsolute && value == value.trim && path.normalize().toString == value).map(_.toString))
      val aliases = (policyaliases ++ pathaliases).toSet
      val matched = factoryConfiguration.flatMap(_.values).filter(entry => aliases.contains(entry._1))
        .forall { case (key, value) => config.configuration.values.get(key).contains(value) }
      Option.when(policykeys.nonEmpty && policies.size == policykeys.size && policies.forall(_ == "local-only") &&
        pathkeys.nonEmpty && paths.size == pathkeys.size && paths.distinct.size == 1 && matched) {
        // Supply both aliases to CNCF's existing component parameter layer.
        // This admits one Home selection; global/ambient fallback cannot replace it.
        Configuration((policyaliases.map(_ -> org.goldenport.configuration.ConfigurationValue.StringValue("local-only")) ++
          pathaliases.map(_ -> org.goldenport.configuration.ConfigurationValue.StringValue(paths.head))).toMap)
      }
    }
    settings.flatten.fold(Consequence.configurationInvalid[Configuration](
      "Local OpenAI policy requires a trusted Home local-only daily-allowance datastore and one canonical absolute shared path"))(Consequence.success)
  }
}
