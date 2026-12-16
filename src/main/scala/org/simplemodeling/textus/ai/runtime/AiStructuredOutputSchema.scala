package org.simplemodeling.textus.ai.runtime

import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.record.Record

/** The structured output contract shared by API rendering and result validation.
  * @since   Dec.  2, 2026
  * @version Dec. 16, 2026
  */
final class AiStructuredOutputSchema private (val root: AiStructuredOutputSchema.ObjectValue) {
  def validateC(value: Record): Consequence[Unit] =
    value.toJsonStringC.flatMap(text => AiStructuredOutputSchema._parse_c(text).flatMap(_validate_json_c))

  private[ai] def validateJsonC(value: Json): Consequence[Unit] = _validate_json_c(value)

  private[runtime] def _validate_json_c(json: Json): Consequence[Unit] =
    if (root._accepts(json)) Consequence.unit
    else Consequence.operationIllegal("ai.output.schema", "Structured result does not satisfy its output schema")

  private[runtime] def _to_wire_json: Json = root._to_wire_json
}

object AiStructuredOutputSchema {
  final case class FieldName(value: String)
  final case class TextValue(value: String)
  final case class Field(name: FieldName, schema: Value, required: Boolean)

  sealed abstract class Value {
    private[runtime] def _accepts(value: Json): Boolean
    private[runtime] def _to_wire_json: Json
  }

  final case class ObjectValue(fields: Vector[Field], open: Boolean) extends Value {
    private[runtime] def _accepts(value: Json): Boolean = value.asObject.exists { obj =>
      fields.forall(f => obj(f.name.value).fold(!f.required)(f.schema._accepts)) &&
        (open || obj.keys.forall(name => fields.exists(_.name.value == name)))
    }

    private[runtime] def _to_wire_json: Json = Json.obj((Vector("type" -> Json.fromString("object")) ++
      Option.when(fields.nonEmpty)("properties" -> Json.obj(fields.map(f => f.name.value -> f.schema._to_wire_json)*)) ++
      Option.when(fields.exists(_.required))("required" -> Json.fromValues(fields.filter(_.required).map(f => Json.fromString(f.name.value)))) ++
      Option.when(!open)("additionalProperties" -> Json.False))*)
  }

  final case class ArrayValue(items: Value) extends Value {
    private[runtime] def _accepts(value: Json): Boolean = value.asArray.exists(_.forall(items._accepts))
    private[runtime] def _to_wire_json: Json = Json.obj("type" -> Json.fromString("array"), "items" -> items._to_wire_json)
  }

  final case class BoundedArray(items: Value, maximum: Int) extends Value {
    private[runtime] def _accepts(value: Json): Boolean =
      value.asArray.exists(itemsvalues => itemsvalues.size <= maximum && itemsvalues.forall(items._accepts))
    private[runtime] def _to_wire_json: Json =
      Json.obj("type" -> Json.fromString("array"), "items" -> items._to_wire_json, "maxItems" -> Json.fromInt(maximum))
  }

  final case class AnyOf(alternatives: Vector[Value]) extends Value {
    private[runtime] def _accepts(value: Json): Boolean = alternatives.exists(_._accepts(value))
    private[runtime] def _to_wire_json: Json = Json.obj("anyOf" -> Json.fromValues(alternatives.map(_._to_wire_json)))
  }

  case object NullValue extends Value {
    private[runtime] def _accepts(value: Json): Boolean = value.isNull
    private[runtime] def _to_wire_json: Json = Json.obj("type" -> Json.fromString("null"))
  }

  final case class Text(allowed: Vector[TextValue] = Vector.empty) extends Value {
    private[runtime] def _accepts(value: Json): Boolean =
      value.asString.exists(text => allowed.isEmpty || allowed.exists(_.value == text))
    private[runtime] def _to_wire_json: Json = Json.obj((Vector("type" -> Json.fromString("string")) ++
      Option.when(allowed.nonEmpty)("enum" -> Json.fromValues(allowed.map(v => Json.fromString(v.value)))))*)
  }

  final case class Numeric(integral: Boolean, minimum: Option[BigDecimal], maximum: Option[BigDecimal]) extends Value {
    private[runtime] def _accepts(value: Json): Boolean =
      value.asNumber.flatMap(_.toBigDecimal).exists(n =>
        (!integral || n.isWhole) && minimum.forall(_ <= n) && maximum.forall(_ >= n))
    private[runtime] def _to_wire_json: Json = Json.obj((Vector("type" -> Json.fromString(if (integral) "integer" else "number")) ++
      minimum.map(n => "minimum" -> Json.fromBigDecimal(n)) ++ maximum.map(n => "maximum" -> Json.fromBigDecimal(n)))*)
  }

  case object BooleanValue extends Value {
    private[runtime] def _accepts(value: Json): Boolean = value.isBoolean
    private[runtime] def _to_wire_json: Json = Json.obj("type" -> Json.fromString("boolean"))
  }

  def createC(root: ObjectValue): Consequence[AiStructuredOutputSchema] =
    if (_valid(root, 0)) Consequence.success(new AiStructuredOutputSchema(root))
    else Consequence.operationIllegal("ai.output.schema", "Invalid structured output schema")

  private def _valid(value: Value, depth: Int): Boolean = depth <= 32 && (value match {
    case ObjectValue(fields, _) =>
      fields.map(_.name).distinct.size == fields.size &&
        fields.forall(f => f.name.value.nonEmpty && _valid(f.schema, depth + 1))
    case ArrayValue(items) => _valid(items, depth + 1)
    case BoundedArray(items, maximum) => maximum >= 0 && _valid(items, depth + 1)
    case AnyOf(alternatives) => alternatives.nonEmpty && alternatives.forall(_valid(_, depth + 1))
    case NullValue => true
    case Text(values) => values.distinct == values
    case Numeric(_, minimum, maximum) => minimum.forall(n => maximum.forall(_ >= n))
    case BooleanValue => true
  })

  /** Decode the provider-neutral JSON schema subset used by structured AI work. */
  def fromRecordC(schema: Record): Consequence[AiStructuredOutputSchema] =
    schema.toJsonStringC.flatMap(_parse_c).flatMap(_decode_c(_, diagnostic = false))

  private[runtime] def fromDiagnosticRecordC(schema: Record): Consequence[AiStructuredOutputSchema] =
    schema.toJsonStringC.flatMap(_parse_c).flatMap(_read_json_c)

  private def _parse_c(text: String): Consequence[Json] =
    io.circe.parser.parse(text).fold(
      _ => Consequence.operationIllegal("ai.output.schema", "Invalid structured output JSON"),
      Consequence.success)

  private[ai] def _read_json_c(json: Json): Consequence[AiStructuredOutputSchema] =
    _decode_c(json, diagnostic = true)

  private def _decode_c(json: Json, diagnostic: Boolean): Consequence[AiStructuredOutputSchema] =
    _read(json, 0, diagnostic) match {
    case Some(root: ObjectValue) => Consequence.success(new AiStructuredOutputSchema(root))
    case _ => Consequence.operationIllegal("ai.output.schema", "Unsupported structured output schema")
  }

  private def _read(json: Json, depth: Int, diagnostic: Boolean): Option[Value] = for {
    obj <- json.asObject if depth <= 32
    value <- if (diagnostic && obj.keys.toSet == Set("anyOf"))
      obj("anyOf").flatMap(_.asArray).filter(_.nonEmpty).flatMap(values =>
        _sequence(values.map(_read(_, depth + 1, diagnostic)))).map(AnyOf.apply)
    else obj("type").flatMap(_.asString).flatMap {
      case "object" if obj.keys.toSet.subsetOf(Set("type", "properties", "required", "additionalProperties")) =>
        for {
          properties <- obj("properties").fold(Some(io.circe.JsonObject.empty))(_.asObject)
          required <- obj("required").fold(Some(Vector.empty[String]))(_strings)
          open <- obj("additionalProperties").fold(Some(true))(_.asBoolean)
          if required.distinct == required && required.forall(properties.contains)
          fields <- _sequence(properties.toVector.map { case (name, value) =>
            Option.when(name.nonEmpty)(FieldName(name)).flatMap(n => _read(value, depth + 1, diagnostic)
              .map(schema => Field(n, schema, required.contains(name))))
          })
        } yield ObjectValue(fields, open)
      case "array" if obj.keys.toSet == Set("type", "items") =>
        obj("items").flatMap(_read(_, depth + 1, diagnostic)).map(ArrayValue.apply)
      case "array" if diagnostic && obj.keys.toSet == Set("type", "items", "maxItems") => for {
        items <- obj("items").flatMap(_read(_, depth + 1, diagnostic))
        maximum <- obj("maxItems").flatMap(_.asNumber).flatMap(_.toInt).filter(_ >= 0)
      } yield BoundedArray(items, maximum)
      case "null" if diagnostic && obj.keys.toSet == Set("type") => Some(NullValue)
      case "string" if obj.keys.toSet.subsetOf(Set("type", "enum")) =>
        obj("enum").fold(Some(Vector.empty[String]))(v => _strings(v).filter(a => a.nonEmpty && a.distinct == a))
          .map(values => Text(values.map(TextValue.apply)))
      case kind @ ("integer" | "number") if obj.keys.toSet.subsetOf(Set("type", "minimum", "maximum")) => for {
        minimum <- obj("minimum").fold(Some(Option.empty[BigDecimal]))(_.asNumber.flatMap(_.toBigDecimal).map(Some(_)))
        maximum <- obj("maximum").fold(Some(Option.empty[BigDecimal]))(_.asNumber.flatMap(_.toBigDecimal).map(Some(_)))
        if minimum.forall(n => maximum.forall(_ >= n))
      } yield Numeric(kind == "integer", minimum, maximum)
      case "boolean" if obj.keys.toSet == Set("type") => Some(BooleanValue)
      case _ => None
    }
  } yield value

  private def _strings(value: Json): Option[Vector[String]] =
    value.asArray.flatMap(a => _sequence(a.map(_.asString)))

  private def _sequence[A](values: Vector[Option[A]]): Option[Vector[A]] =
    Option.when(values.forall(_.nonEmpty))(values.flatten)
}
