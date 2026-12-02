package org.simplemodeling.textus.ai

import cats.data.NonEmptyVector
import org.goldenport.Consequence
import org.goldenport.cncf.action.{ActionCall, CommandAction, CommandExecutionMode, ProcedureActionCall}
import org.goldenport.cncf.security.SecuritySubject
import org.goldenport.protocol.Request
import org.goldenport.protocol.operation.{OperationRequest, OperationResponse}
import org.goldenport.protocol.spec.{OperationDefinition, OperationDefinitionGroup, ParameterDefinition, RequestDefinition, ResponseDefinition, ServiceDefinition}
import org.goldenport.schema.{DataType, Multiplicity, ValueDomain, XString}
import org.goldenport.value.BaseContent
import org.simplemodeling.textus.ai.runtime.AiProviderPing

/**
  * @since   Dec.  2, 2026
  * @version Dec.  2, 2026
  */
private[ai] object AiProviderPingService {
  val definition: ServiceDefinition = ServiceDefinition(
    name = "Diagnostics",
    operations = OperationDefinitionGroup(NonEmptyVector.of[OperationDefinition](PingOperation))
  )

  private object PingOperation extends OperationDefinition {
    val specification: OperationDefinition.Specification = OperationDefinition.Specification(
      name = "ping",
      request = RequestDefinition(List(ParameterDefinition(content = BaseContent.simple("target"),
        kind = ParameterDefinition.Kind.Argument, domain = ValueDomain(XString, Multiplicity.One)))),
      response = ResponseDefinition(result = List(DataType.Named("OperationResponse")))
    )

    def createOperationRequest(request: Request): Consequence[OperationRequest] = {
      val targets = request.arguments.filter(_.name == "target").map(_.value) ++
        request.properties.filter(_.name == "target").map(_.value)
      targets match {
        case (value: String) :: Nil =>
          AiProviderPing.Target.values.find(_.wire == value)
            .map(target => Consequence.success(PingAction(request, target)))
            .getOrElse(Consequence.valueInvalid("Ping target must be one of: " +
              AiProviderPing.Target.values.map(_.wire).mkString(", ")))
        case _ => Consequence.valueInvalid("Ping requires one target")
      }
    }
  }

  private final case class PingAction(request: Request, target: AiProviderPing.Target) extends CommandAction {
    override def commandExecutionMode: CommandExecutionMode = CommandExecutionMode.Sync
    def createCall(c: ActionCall.Core): ActionCall = new ProcedureActionCall {
      val core = c
      def execute(): Consequence[OperationResponse] =
        if (PingAction.this.request.source.exists(_.isInstanceOf[Request.Source.Http]))
          Consequence.securityPermissionDenied("Provider ping is a local command")
        else if (!SecuritySubject.from(executionContext.security).isAuthenticated)
          Consequence.securityAuthenticationRequired("Provider ping requires an authenticated host subject")
        else core.component.flatMap(_.port.get[AiProviderPing.Routes]) match {
          case Some(routes) =>
            Consequence.success(OperationResponse.Json(AiProviderPing.run(target, routes)(using executionContext)))
          case None => Consequence.configurationInvalid("Provider ping routes are unavailable")
        }
    }
  }
}
