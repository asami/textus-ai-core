package org.simplemodeling.textus.ai.runtime

import org.goldenport.Consequence

/** Optional overrides for the selected bounded provider profile. */
private[ai] final case class AiRoutingTimeouts(localMillis: Option[Long], dailyMillis: Option[Long],
    creditMillis: Option[Long], totalMillis: Long)

private[ai] object AiRoutingTimeouts {
  val default = AiRoutingTimeouts(None, None, None, 240000L)
  private val _prefix = "textus.ai.routing.timeout."

  def readC(read: String => Option[String], declared: String => Boolean): Consequence[AiRoutingTimeouts] = {
    def _duration_c_(leaf: String, maximum: Long): Consequence[Option[Long]] = {
      val key = _prefix + leaf + "-seconds"
      val raw = read(key)
      if (raw.isEmpty && !declared(key)) Consequence.success(None)
      else raw.flatMap(_.trim.toLongOption).filter(n => n > 0 && n <= maximum).fold(
        Consequence.configurationInvalid[Option[Long]](s"$key requires a whole number of seconds from 1 to $maximum")
      )(seconds => Consequence.success(Some(seconds * 1000L)))
    }
    for {
      local <- _duration_c_("local", 3600L)
      daily <- _duration_c_("daily", AiTaskDeadline.maxMillis / 1000L)
      credit <- _duration_c_("credit", AiTaskDeadline.maxMillis / 1000L)
      total <- _duration_c_("total", AiTaskDeadline.maxMillis / 1000L)
    } yield AiRoutingTimeouts(local, daily, credit, total.getOrElse(default.totalMillis))
  }
}
