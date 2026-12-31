package org.simplemodeling.textus.ai.runtime

import io.circe.{HCursor, Json}
import org.goldenport.Consequence
import org.goldenport.cncf.spi.ai.runner.AiExecutionClass
import org.goldenport.configuration.{ConfigurationOrigin, ConfigurationValue, ResolvedConfiguration}
import org.simplemodeling.textus.ai.provider.openai.{OpenAiLedgerBackedAllowance, OpenAiPrepaidCredit}

/** The role, subject and judgment level are independent request facts. */
object AiWorkRouting {
  import AiDispatchContract.WorkKind
  import AiDispatchContract.WorkKind.*
  import AiExecutionClass.*

  val capability = "textus-ai.work-routing.v1"
  val metadataKey = "ai.task.work-routing"
  private[ai] val _fields = Set("workPurpose", "executionClass", "independenceRequired")

  enum Purpose(val wire: String, val minimum: AiExecutionClass) {
    case PhaseStrategy extends Purpose("phase-strategy", DeepThinking)
    case StepStrategy extends Purpose("step-strategy", AdvancedThinking)
    case ImplementationDesign extends Purpose("implementation-design", AdvancedThinking)
    case NewCode extends Purpose("new-code", SimpleWork)
    case ModifyCode extends Purpose("modify-code", SimpleWork)
    case CompilerDiagnostic extends Purpose("compiler-diagnostic", SimpleWork)
    case TestFailure extends Purpose("test-failure", SimpleWork)
    case ReviewFinding extends Purpose("review-finding", SimpleWork)
    case UnexplainedFailure extends Purpose("unexplained-failure", AdvancedThinking)
    case ImplementationReview extends Purpose("implementation", SimpleWork)
    case DesignReview extends Purpose("design", AdvancedThinking)
    case Integration extends Purpose("integration", AdvancedThinking)
    case FocusedRereview extends Purpose("focused-rereview", SimpleWork)
    case Merge extends Purpose("merge", SimpleWork)
    case Architecture extends Purpose("architecture", AdvancedThinking)
    case RootCause extends Purpose("root-cause", AdvancedThinking)
    case Impact extends Purpose("impact", SimpleWork)
    case Classify extends Purpose("classification", SimpleWork)
    case Extract extends Purpose("extraction", SimpleWork)
    case WorkInstruction extends Purpose("work-instruction", SimpleWork)
  }

  final case class Classification private[AiWorkRouting] (kind: WorkKind, purpose: Option[Purpose],
      executionClass: AiExecutionClass, independenceRequired: Boolean) {
    def difficultReview: Boolean = _is_review(kind) && _rank(executionClass) >= _rank(AdvancedThinking)
  }

  private val _purposes: Map[WorkKind, Set[Purpose]] = {
    import Purpose.*
    val review = Set(ImplementationReview, DesignReview, Integration, FocusedRereview, Merge, Architecture)
    Map(StrategicDesign -> Set(PhaseStrategy, StepStrategy, ImplementationDesign),
      Implementation -> Set(NewCode, ModifyCode), CompilerRepair -> Set(CompilerDiagnostic),
      ProgramRepair -> Set(TestFailure, ReviewFinding, UnexplainedFailure),
      Review -> review, IndependentReview -> review, ScopedAnalysis -> Set(RootCause, Impact),
      WorkKind.Classification -> Set(Classify), Extraction -> Set(Extract), TaskInstructionGeneration -> Set(WorkInstruction))
  }
  private[ai] def _supports_work_order(kind: WorkKind): Boolean =
    _is_review(kind) || kind == ProgramRepair || kind == CompilerRepair

  private def _is_review(kind: WorkKind): Boolean = kind == Review || kind == IndependentReview
  private def _rank(value: AiExecutionClass): Int =
    Vector(SimpleWork, SimpleThinking, StandardWork, AdvancedThinking, DeepThinking).indexOf(value)

  private def _claude_default(level: AiExecutionClass): Cell.Model = level match {
    case SimpleWork => Cell.Model("sonnet", "low")
    case AdvancedThinking => Cell.Model("sonnet", "high")
    case DeepThinking => Cell.Model("opus", "medium")
    case _ => Cell.Model("sonnet", "medium")
  }

  private[ai] def _supports_claude_effort(model: String, effort: String): Boolean =
    Set("sonnet", "opus")(model) && (Set("low", "medium", "high")(effort) || model == "opus" && effort == "max")

  def classifyC(workKind: WorkKind, purpose: Purpose, executionClass: AiExecutionClass,
      independenceRequired: Boolean): Consequence[Classification] =
    if (!_purposes.get(workKind).exists(_(purpose)))
      Consequence.operationIllegal("ai.task.work-purpose", "Work purpose is incompatible with work kind")
    else if (_rank(executionClass) < _rank(purpose.minimum))
      Consequence.operationIllegal("ai.task.execution-class", "Execution class is below the work purpose minimum")
    else if (workKind == IndependentReview && !independenceRequired || independenceRequired && !_is_review(workKind))
      Consequence.operationIllegal("ai.task.independence", "Independence requirement is incompatible with work kind")
    else Consequence.success(Classification(workKind, Some(purpose), executionClass, independenceRequired))

  private[ai] def _read_c(cursor: HCursor): Consequence[Classification] = {
    val value = for {
      kind <- cursor.get[String]("workKind").toOption.flatMap(WorkKind.fromWire)
      purpose <- cursor.get[String]("workPurpose").toOption.flatMap(wire => Purpose.values.find(_.wire == wire))
      level <- cursor.get[String]("executionClass").toOption.flatMap(wire => AiExecutionClass.values.find(_.id == wire))
      independent <- cursor.get[Boolean]("independenceRequired").toOption
    } yield (kind, purpose, level, independent)
    value.fold(Consequence.operationIllegal[Classification]("ai.task.work-routing", "Incomplete or invalid work classification")) {
      case (kind, purpose, level, independent) => classifyC(kind, purpose, level, independent)
    }
  }

  private[ai] def _legacy(kind: Option[WorkKind], executionclass: Option[AiExecutionClass]): Option[Classification] =
    kind.filter(_is_review).map(value => Classification(value, None,
      executionclass.filter(_ == DeepThinking).getOrElse(AdvancedThinking), value == IndependentReview))

  private[ai] enum Destination(val wire: String) {
    case DailyOneMillion extends Destination("openai-daily-1m")
    case DailyTenMillion extends Destination("openai-daily-10m")
    case Prepaid extends Destination("openai-prepaid")
    case Claude extends Destination("claude-cli")
  }
  private[ai] enum Cell {
    case Inherited, Disabled
    case Model(model: String, effort: String)
    case PrepaidClass(executionClass: AiExecutionClass)
  }
  private[ai] final case class Plan(classification: Classification, cells: Map[Destination, Cell], claudeAllowed: Boolean = false) {
    def cell(destination: Destination): Cell = cells(destination)
    def claudeModel: Option[String] =
      if (!claudeAllowed) None
      else cell(Destination.Claude) match {
        case Cell.Model(model, _) => Some(model)
        case _ => None
      }
    def claudeEffort: Option[String] = cell(Destination.Claude) match {
      case Cell.Model(_, effort) => Some(effort)
      case _ => None
    }
    def allowsDaily(model: String, pool: String): Boolean =
      Destination.values.find(_pool(_).contains(pool)).exists(destination => _allows_cell(cell(destination), model)) &&
        allowsOpenAi(AiTaskAllowanceMode.VerifiedDaily, model)
    def dailyPriority(model: String): Int =
      if (OpenAiLedgerBackedAllowance.isDailyPool(model, AiProviderPing.DailyPool.OneMillion.identity)) 0 else 1
    def dailyEffort(model: String): Option[String] =
      if (classification.executionClass == DeepThinking && model == "gpt-6-astra") Some("medium")
      else Vector(Destination.DailyOneMillion, Destination.DailyTenMillion).map(cell).collectFirst {
        case Cell.Model(`model`, effort) if effort != "provider-default" => effort
      }
    def dailyAvailable: Boolean =
      Vector(Destination.DailyOneMillion, Destination.DailyTenMillion).exists(cell(_) != Cell.Disabled)
    def allowsOpenAi(mode: AiTaskAllowanceMode, model: String): Boolean = {
      val safe = !classification.difficultReview || (mode match {
        case AiTaskAllowanceMode.VerifiedDaily => model == "gpt-6-astra"
        case _ => _safe_review_model(model)
      })
      safe && (classification.executionClass != DeepThinking || model == "gpt-6-astra") && (mode match {
        case AiTaskAllowanceMode.VerifiedDaily =>
          Vector(Destination.DailyOneMillion, Destination.DailyTenMillion).exists(d => _allows_cell(cell(d), model))
        case AiTaskAllowanceMode.ProviderPrepaidCredit => _allows_cell(cell(Destination.Prepaid), model)
        case _ => classification.kind != StrategicDesign
      })
    }
  }

  private def _safe_review_model(model: String): Boolean =
    model == "gpt-6-astra" || model.matches("gpt-6(?:\\.[0-9]+)?-sol(?:-[0-9]{4}-[0-9]{2}-[0-9]{2})?")
  private[ai] def _safe_caller(plan: Plan, model: String): Boolean =
    !plan.classification.difficultReview || _safe_review_model(model)
  private[ai] def _matches_claude(selected: String, actual: String): Boolean =
    actual == selected || actual.matches(s"claude-$selected-[a-z0-9][a-z0-9.-]{0,99}")
  private def _allows_cell(cell: Cell, model: String): Boolean = cell match {
    case Cell.Disabled => false
    case Cell.Model(selected, _) => selected == model
    case _ => true
  }
  private def _pool(destination: Destination): Option[String] = destination match {
    case Destination.DailyOneMillion => Some(AiProviderPing.DailyPool.OneMillion.identity)
    case Destination.DailyTenMillion => Some(AiProviderPing.DailyPool.TenMillion.identity)
    case _ => None
  }

  private def _default(classification: Classification, destination: Destination): Cell = {
    import Destination.*
    import Cell.*
    val kind = classification.kind
    val review = _is_review(kind)
    val difficult = classification.difficultReview
    val strategy = kind == StrategicDesign
    val repair = kind == CompilerRepair || kind == ProgramRepair
    val deep = classification.executionClass == DeepThinking
    destination match {
      case DailyOneMillion if review || strategy => Model("gpt-6-astra", if (deep) "medium" else "provider-default")
      case DailyOneMillion if repair => Disabled
      case DailyTenMillion if deep || difficult || strategy => Disabled
      case DailyTenMillion if review || repair => Model("gpt-5.6-terra", "provider-default")
      case Prepaid if strategy => Disabled
      case Prepaid if review || repair =>
        PrepaidClass(if (review && !difficult) StandardWork else classification.executionClass)
      case Claude if review || repair || strategy => _claude_default(classification.executionClass)
      case _ => Inherited
    }
  }

  private def _at(values: Map[String, ConfigurationValue], key: String): Option[ConfigurationValue] =
    values.get(key).orElse(values.iterator.collect {
      case (prefix, ConfigurationValue.ObjectValue(children)) if key.startsWith(prefix + ".") =>
        _at(children, key.substring(prefix.length + 1))
    }.flatten.nextOption())

  private def _home_selection(configuration: Option[ResolvedConfiguration], key: String, effort: String): Boolean = {
    def _source_(value: ResolvedConfiguration, leaf: String, expected: String): Option[String] = {
      val segments = leaf.split("\\.")
      (segments.length to 1 by -1).iterator.map(length => segments.take(length).mkString("."))
        .flatMap(prefix => value.trace.get(prefix).map(prefix -> _)).nextOption().flatMap { case (prefix, resolution) =>
          Option.when(resolution.origin == ConfigurationOrigin.Home && resolution.sourceType.contains("file") &&
            _at(Map(prefix -> resolution.finalValue), leaf).contains(ConfigurationValue.StringValue(expected)))(
            resolution.sourceId).flatten
        }
    }
    configuration.exists(value => _source_(value, s"$key.model", "opus").exists(source =>
      _source_(value, s"$key.effort", effort).contains(source)))
  }

  private def _cell_c(configuration: Option[ResolvedConfiguration], key: String, fallback: Cell): Consequence[Cell] = {
    import ConfigurationValue.*
    val values = configuration.map(_.configuration.values).getOrElse(Map.empty)
    val leaves = Vector("enabled", "model", "effort", "executionClass")
    val children = leaves.flatMap(leaf => _at(values, s"$key.$leaf").map(leaf -> _)).toMap
    val invalid = Consequence.configurationInvalid[Cell](s"Invalid work routing cell $key")
    val configured = _at(values, key) match {
      case Some(ObjectValue(fields)) => fields ++ children
      case None => children
      case Some(_) => return invalid
    }
    if (configured.isEmpty) Consequence.success(fallback)
    else configured.get("enabled") match {
      case Some(BooleanValue(false)) if configured.size == 1 => Consequence.success(Cell.Disabled)
      case Some(BooleanValue(true)) => (configured.get("model"), configured.get("effort"), configured.get("executionClass")) match {
        case (Some(StringValue(model)), Some(StringValue(effort)), None) if configured.size == 3 =>
          Consequence.success(Cell.Model(model, effort))
        case (None, None, Some(StringValue(level))) if configured.size == 2 =>
          AiExecutionClass.values.find(_.id == level).fold(invalid)(value => Consequence.success(Cell.PrepaidClass(value)))
        case _ => invalid
      }
      case _ => invalid
    }
  }

  private[ai] def _resolve_c(classification: Classification, configuration: Option[ResolvedConfiguration],
      exactmodel: Option[String] = None): Consequence[Plan] = {
    import Destination.*
    import Cell.*
    val deep = classification.executionClass == DeepThinking
    if (classification.difficultReview && exactmodel.exists(model => !_safe_review_model(model)))
      return Consequence.operationIllegal("ai.task.prohibited-model", "Exact model is ineligible for difficult review")
    if (classification.kind == StrategicDesign && exactmodel.exists(_ != "gpt-6-astra"))
      return Consequence.operationIllegal("ai.task.prohibited-model", "Strategic design requires gpt-6-astra for API dispatch")
    val executions = OpenAiPrepaidCredit.executionsC(configuration)
    Destination.values.toVector.foldLeft(Consequence.success(Map.empty[Destination, Cell])) { (previous, destination) =>
      val kind = classification.kind
      val fallback = _default(classification, destination)
      val key = classification.purpose.map(purpose =>
        s"textus.ai.work-routing.${kind.wire}.${purpose.wire}.${classification.executionClass.id}.${destination.wire}")
      val configured = key.fold(Consequence.success(fallback))(_cell_c(configuration, _, fallback))
      def _validate_c_(cell: Cell): Consequence[Cell] = {
        val valid = cell match {
          case Disabled | Inherited => true
          case Model(model, effort) => destination match {
            case DailyOneMillion => kind != CompilerRepair && kind != ProgramRepair && model == "gpt-6-astra" &&
              (if (deep) effort == "medium" else Set("provider-default", "low", "medium", "high", "xhigh")(effort))
            case DailyTenMillion => !deep && !classification.difficultReview && kind != StrategicDesign &&
              model == "gpt-5.6-terra" && effort == "provider-default"
            case Claude => _supports_claude_effort(model, effort) &&
              (!deep || model == "opus") &&
              (kind != CompilerRepair && kind != ProgramRepair ||
                _rank(classification.executionClass) >= _rank(AdvancedThinking) || model == "sonnet") &&
              (model != "opus" || !Set("high", "max")(effort) || key.exists(_home_selection(configuration, _, effort)))
            case Prepaid => kind != StrategicDesign && model.matches("gpt-[a-z0-9][a-z0-9.-]{0,78}") &&
              (!classification.difficultReview || _safe_review_model(model)) &&
              (if (deep) model == "gpt-6-astra" && effort == "medium"
              else Set("provider-default", "low", "medium", "high", "xhigh", "max")(effort))
          }
          case _ => false
        }
        if (valid) Consequence.success(cell)
        else Consequence.configurationInvalid(s"Ineligible work routing choice for ${destination.wire}")
      }
      for {
        cells <- previous
        cell <- configured
        expanded <- cell match {
          case PrepaidClass(level) if destination == Prepaid && kind != StrategicDesign &&
              (!classification.difficultReview || _rank(level) >= _rank(classification.executionClass)) =>
            if (!OpenAiPrepaidCredit.enabled(configuration)) Consequence.success(Disabled)
            else executions.flatMap(_.get(level).fold(
              Consequence.configurationInvalid[Cell]("Missing prepaid execution class"))(value =>
              Consequence.success(Model(value.model, value.effort))))
          case other => Consequence.success(other)
        }
        normalized = expanded match {
          case Model("opus", "provider-default") if destination == Claude => Model("opus", "medium")
          case Model(model, "provider-default") if destination == Claude => Model(model, _claude_default(classification.executionClass).effort)
          case other => other
        }
        selected <- _validate_c_(normalized)
      } yield cells.updated(destination, selected)
    }.map(cells => Plan(classification, cells))
  }

  private[ai] def _metadata(plan: Plan): Map[String, String] = Map(
    "ai.task.work_kind" -> plan.classification.kind.wire,
    "ai.task.execution_class" -> plan.classification.executionClass.id,
    "ai.task.independence_required" -> plan.classification.independenceRequired.toString
  ) ++ plan.classification.purpose.map(purpose => "ai.task.work_purpose" -> purpose.wire)
}
