package org.goldenport.cncf.cli

import java.nio.file.Path
import org.goldenport.configuration.ResolvedConfiguration

/** Uses the launcher configuration path with an isolated test Home. */
object AiRoutingHomeFixture {
  def resolve(home: Path, cwd: Path): ResolvedConfiguration =
    CncfRuntime._resolve_configuration_snapshot(cwd, Array(
      s"--textus.test.home.path=$home",
      "--textus.test.home.inherit.runtime=false"
    ), environment = Map.empty).get.resolved
}
