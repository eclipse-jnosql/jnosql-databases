/*
 *  Copyright (c) 2026 Contributors to the Eclipse Foundation
 *   All rights reserved. This program and the accompanying materials
 *   are made available under the terms of the Eclipse Public License 2.0
 *   and Apache License v2.0 which accompanies this distribution.
 *   The Eclipse Public License is available at https://www.eclipse.org/legal/epl-2.0
 *   and the Apache License v2.0 is available at https://www.apache.org/licenses/LICENSE-2.0.
 *
 *   You may elect to redistribute this code under either of these licenses.
 *
 *   Contributors:
 *
 *   Otavio Santana
 */
package org.eclipse.jnosql.databases.mongodb.communication;

import com.mongodb.MongoClientSettings;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.Value;
import org.eclipse.jnosql.communication.function.FunctionArgument;
import org.eclipse.jnosql.communication.function.NativeFunction;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.CriteriaOperand;
import org.eclipse.jnosql.communication.semistructured.Element;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

@DisplayName("MongoDB native function translation")
class NativeFunctionFilterTest {

    private static FunctionArgument attribute(String name) {
        return new FunctionArgument.AttributePath(name);
    }

    private static CriteriaOperand function(String name, FunctionArgument... arguments) {
        return new CriteriaOperand.Function(NativeFunction.of(name, arguments));
    }

    private static CriteriaOperand constant(Object value) {
        return new CriteriaOperand.Constant(Value.of(value));
    }

    private static CriteriaCondition compare(CriteriaOperand left, Condition condition, CriteriaOperand right) {
        return CriteriaCondition.of(left, condition, right);
    }

    private static String json(Bson bson) {
        return bson.toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry()).toJson();
    }

    private static String convert(CriteriaCondition condition) {
        return json(DocumentQueryConversor.convert(condition));
    }

    @Nested
    @DisplayName("Given a native function on the left side")
    class LeftSide {

        @ParameterizedTest(name = "{0} is translated to {1}")
        @CsvSource({"ABS,$abs", "LENGTH,$strLenCP", "LOWER,$toLower", "UPPER,$toUpper"})
        void shouldTranslateUnaryFunctions(String function, String operator) {
            var condition = compare(function(function, attribute("name")), Condition.EQUALS, constant("x"));

            var json = convert(condition);

            assertSoftly(soft -> {
                soft.assertThat(json).startsWith("{\"$expr\": {\"$and\"");
                soft.assertThat(json).contains(operator);
                soft.assertThat(json).contains("{\"$ifNull\": [\"$name\", null]}");
                soft.assertThat(json).contains("{\"$literal\": \"x\"}");
            });
        }

        @Test
        @DisplayName("LEFT keeps the argument order and counts code points")
        void shouldTranslateLeft() {
            var condition = compare(function("LEFT", attribute("name"), FunctionArgument.literal(3)),
                    Condition.EQUALS, constant("Ota"));

            assertThat(convert(condition))
                    .contains("\"$substrCP\": [\"$$f0a0\", 0, \"$$f0a1\"]")
                    .contains("\"f0a1\": {\"$literal\": 3}");
        }

        @Test
        @DisplayName("RIGHT starts at the length minus the requested size, never below zero")
        void shouldTranslateRight() {
            var condition = compare(function("RIGHT", attribute("name"), FunctionArgument.literal(3)),
                    Condition.EQUALS, constant("vio"));

            assertThat(convert(condition))
                    .contains("\"$max\": [0, {\"$subtract\": [{\"$strLenCP\": \"$$f0a0\"}, \"$$f0a1\"]}]");
        }

        @Test
        @DisplayName("A null attribute propagates null instead of an empty string")
        void shouldPropagateNull() {
            var condition = compare(function("UPPER", attribute("name")), Condition.EQUALS, constant("X"));

            assertThat(convert(condition))
                    .contains("{\"$cond\": [{\"$or\": [{\"$eq\": [\"$$f0a0\", null]}]}, null,");
        }

        @Test
        @DisplayName("A string attribute is guarded so a non-string value fails instead of being coerced")
        void shouldGuardStringAttribute() {
            var condition = compare(function("UPPER", attribute("name")), Condition.EQUALS, constant("X"));

            assertThat(convert(condition)).contains("$type").contains("$strLenCP");
        }

        @Test
        @DisplayName("A nested native function keeps its structure")
        void shouldTranslateNested() {
            var inner = NativeFunction.of("LEFT", attribute("name"), FunctionArgument.literal(3));
            var condition = compare(function("UPPER", new FunctionArgument.NativeArgument(inner)),
                    Condition.EQUALS, constant("OTA"));

            var json = convert(condition);

            assertSoftly(soft -> {
                soft.assertThat(json).contains("\"f0a0\": {\"$let\": {\"vars\": {\"f1a0\"");
                soft.assertThat(json).contains("$toUpper").contains("$substrCP");
            });
        }

        @Test
        @DisplayName("An evaluated nested function is an ordinary literal argument")
        void shouldKeepEvaluatedArgumentAsLiteral() {
            var condition = compare(function("LEFT", attribute("name"),
                            new FunctionArgument.ValueArgument(Value.of(3))),
                    Condition.EQUALS, constant("Ota"));

            assertThat(convert(condition)).contains("\"f0a1\": {\"$literal\": 3}");
        }

        @Test
        @DisplayName("LENGTH may be used as the length of LEFT")
        void shouldAllowLengthAsLength() {
            var length = NativeFunction.of("LENGTH", attribute("other"));
            var condition = compare(function("LEFT", attribute("name"), new FunctionArgument.NativeArgument(length)),
                    Condition.EQUALS, constant("Ota"));

            assertThat(convert(condition)).contains("$strLenCP");
        }
    }

    @Nested
    @DisplayName("Given a native function on the right or on both sides")
    class OtherSides {

        @Test
        @DisplayName("name = UPPER(otherName) requires both sides to be non-null")
        void shouldTranslateRightSide() {
            var condition = compare(new CriteriaOperand.Attribute("name"), Condition.EQUALS,
                    function("UPPER", attribute("otherName")));

            var json = convert(condition);

            assertSoftly(soft -> {
                soft.assertThat(json).contains("{\"$ne\": [{\"$ifNull\": [\"$name\", null]}, null]}");
                soft.assertThat(json).contains("$toUpper");
                soft.assertThat(json).contains("\"$otherName\"");
            });
        }

        @Test
        @DisplayName("UPPER(firstName) = UPPER(lastName) translates both functions")
        void shouldTranslateBothSides() {
            var condition = compare(function("UPPER", attribute("firstName")), Condition.EQUALS,
                    function("UPPER", attribute("lastName")));

            assertThat(convert(condition)).contains("$firstName").contains("$lastName");
        }

        @Test
        @DisplayName("Comparing with a null constant tests for null")
        void shouldCompareWithNull() {
            var condition = compare(function("UPPER", attribute("name")), Condition.EQUALS, constant(null));

            assertThat(convert(condition)).contains("\"$eq\": [{\"$let\"").endsWith("{\"$literal\": null}]}}");
        }
    }

    @Nested
    @DisplayName("Given other predicate types")
    class Predicates {

        @ParameterizedTest(name = "{0} is translated to {1}")
        @CsvSource({"GREATER_THAN,$gt", "GREATER_EQUALS_THAN,$gte", "LESSER_THAN,$lt", "LESSER_EQUALS_THAN,$lte"})
        void shouldTranslateOrdering(Condition condition, String operator) {
            var predicate = compare(function("ABS", attribute("balance")), condition, constant(100));

            assertThat(convert(predicate)).contains(operator).contains("{\"$literal\": 100}");
        }

        @Test
        void shouldTranslateLike() {
            var predicate = compare(function("UPPER", attribute("name")), Condition.LIKE, constant("OT%"));

            assertThat(convert(predicate)).contains("$regexMatch").contains("^\\\\QO\\\\E\\\\QT\\\\E.*$");
        }

        @Test
        void shouldTranslateIn() {
            var predicate = compare(function("UPPER", attribute("name")), Condition.IN,
                    constant(List.of("A", "B")));

            assertThat(convert(predicate)).contains("\"$in\"").contains("{\"$literal\": [\"A\", \"B\"]}");
        }

        @Test
        void shouldTranslateBetween() {
            var predicate = compare(function("ABS", attribute("balance")), Condition.BETWEEN,
                    constant(List.of(1, 5)));

            assertThat(convert(predicate)).contains("$gte").contains("$lte");
        }

        @Test
        @DisplayName("AND, OR and NOT keep the structure of the condition tree")
        void shouldKeepBooleanGrouping() {
            var upper = compare(function("UPPER", attribute("name")), Condition.EQUALS, constant("A"));
            var plain = CriteriaCondition.eq("id", 1);
            var other = CriteriaCondition.eq("id", 2);

            var json = json(DocumentQueryConversor.convert(upper.and(plain.or(other.negate()))));

            assertSoftly(soft -> {
                soft.assertThat(json).startsWith("{\"$and\": [{\"$expr\"");
                soft.assertThat(json).contains("{\"$or\": [{\"id\": 1}, {\"$nor\": [{\"id\": 2}]}]}");
            });
        }

        @Test
        @DisplayName("A negated native predicate is wrapped in $nor")
        void shouldNegate() {
            var upper = compare(function("UPPER", attribute("name")), Condition.EQUALS, constant("A"));

            assertThat(convert(upper.negate())).startsWith("{\"$nor\": [{\"$expr\"");
        }
    }

    @Nested
    @DisplayName("Given constants that look like MongoDB syntax")
    class Injection {

        @ParameterizedTest
        @ValueSource(strings = {"$name", "$$ROOT", "' || 1 == 1", "\\", "\"quote\"", "{\"$where\": \"1\"}", "ôÆ😀"})
        void shouldKeepConstantsAsLiterals(String payload) {
            var condition = compare(function("UPPER", attribute("name")), Condition.EQUALS, constant(payload));

            var expected = new BsonDocument("$literal", new BsonString(payload)).toJson();

            assertThat(convert(condition)).contains(expected);
        }

        @Test
        void shouldRejectOperatorAsAttributeName() {
            var condition = compare(function("UPPER", attribute("$where")), Condition.EQUALS, constant("A"));

            assertThatThrownBy(() -> convert(condition)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Invalid MongoDB field name");
        }

        @Test
        void shouldRejectOperatorInNestedAttributeName() {
            var condition = compare(function("UPPER", attribute("a.$b")), Condition.EQUALS, constant("A"));

            assertThatThrownBy(() -> convert(condition)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("Given unsupported or invalid native functions")
    class Rejections {

        @Test
        void shouldRejectUnknownFunction() {
            var condition = compare(function("SOUNDEX", attribute("name")), Condition.EQUALS, constant("A"));

            assertThatThrownBy(() -> convert(condition)).isInstanceOf(UnsupportedOperationException.class)
                    .hasMessageContaining("MongoDB").hasMessageContaining("SOUNDEX");
        }

        @Test
        void shouldRejectLengthFromAttribute() {
            var condition = compare(function("LEFT", attribute("name"), attribute("size")), Condition.EQUALS,
                    constant("A"));

            assertThatThrownBy(() -> convert(condition)).isInstanceOf(UnsupportedOperationException.class)
                    .hasMessageContaining("LEFT");
        }

        @Test
        void shouldRejectLikeOnNumericResult() {
            var condition = compare(function("LENGTH", attribute("name")), Condition.LIKE, constant("1%"));

            assertThatThrownBy(() -> convert(condition)).isInstanceOf(UnsupportedOperationException.class)
                    .hasMessageContaining("LENGTH");
        }

        @Test
        void shouldRejectNegativeLength() {
            var condition = compare(function("LEFT", attribute("name"),
                    new FunctionArgument.ValueArgument(Value.of(-1))), Condition.EQUALS, constant("A"));

            assertThatThrownBy(() -> convert(condition)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("negative");
        }

        @Test
        void shouldRejectWrongValueType() {
            var condition = compare(function("LEFT", attribute("name"),
                    new FunctionArgument.ValueArgument(Value.of("three"))), Condition.EQUALS, constant("A"));

            assertThatThrownBy(() -> convert(condition)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("position 2");
        }
    }

    @Nested
    @DisplayName("Given scalar operations and attribute references")
    class ScalarOperations {

        private CriteriaOperand operation(String name, FunctionArgument... arguments) {
            return function(name, arguments);
        }

        private FunctionArgument nested(String name, FunctionArgument... arguments) {
            return new FunctionArgument.NativeArgument(NativeFunction.of(name, arguments));
        }

        @ParameterizedTest(name = "{0} attribute comparison uses {1}")
        @CsvSource({"gt,$gt", "gte,$gte", "lt,$lt", "lte,$lte", "eq,$eq"})
        void shouldCompareAttributes(String type, String operator) {
            var element = Element.of("stock", ReferenceToken.of("minimumStock"));
            var condition = switch (type) {
                case "gt" -> CriteriaCondition.gt(element);
                case "gte" -> CriteriaCondition.gte(element);
                case "lt" -> CriteriaCondition.lt(element);
                case "lte" -> CriteriaCondition.lte(element);
                default -> CriteriaCondition.eq(element);
            };

            var json = convert(condition);

            assertSoftly(soft -> {
                soft.assertThat(json).contains(operator + "\": [{\"$ifNull\": [\"$stock\", null]}, "
                        + "{\"$ifNull\": [\"$minimumStock\", null]}]");
                soft.assertThat(json).doesNotContain("$literal");
            });
        }

        @Test
        @DisplayName("A string equal to the attribute name stays a literal")
        void shouldKeepLiteralApart() {
            var json = convert(compare(function("UPPER", attribute("stock")), Condition.EQUALS,
                    constant("$minimumStock")));

            assertThat(json).contains("{\"$literal\": \"$minimumStock\"}")
                    .doesNotContain("{\"$ifNull\": [\"$minimumStock\"");
        }

        @ParameterizedTest(name = "{0} is translated to {1}")
        @CsvSource({"ADD,$add", "SUBTRACT,$subtract", "MULTIPLY,$multiply"})
        void shouldTranslateBinaryArithmetic(String name, String operator) {
            var condition = compare(operation(name, attribute("price"), attribute("quantity")),
                    Condition.GREATER_THAN, constant(1000));

            var json = convert(condition);

            assertSoftly(soft -> {
                soft.assertThat(json).contains("\"" + operator + "\": [\"$$f0a0\", \"$$f0a1\"]");
                soft.assertThat(json).contains("\"f0a0\": {\"$cond\": [{\"$isNumber\"");
                soft.assertThat(json).contains("\"$gt\"").contains("{\"$literal\": 1000}");
            });
        }

        @Test
        @DisplayName("The operand order of SUBTRACT is preserved")
        void shouldKeepOperandOrder() {
            var condition = compare(operation("SUBTRACT", attribute("income"), attribute("expenses")),
                    Condition.EQUALS, constant(1));

            assertThat(convert(condition)).containsSubsequence("\"f0a0\": ", "$income", "\"f0a1\": ", "$expenses");
        }

        @Test
        @DisplayName("NEGATE multiplies by minus one and POSITIVE keeps the operand")
        void shouldTranslateUnarySigns() {
            var negate = convert(compare(operation("NEGATE", attribute("balance")), Condition.EQUALS, constant(1)));
            var positive = convert(compare(operation("POSITIVE", attribute("balance")), Condition.EQUALS,
                    constant(1)));

            assertSoftly(soft -> {
                soft.assertThat(negate).contains("\"$multiply\": [-1, \"$$f0a0\"]");
                soft.assertThat(positive).doesNotContain("$multiply").contains("{\"$cond\": [{\"$or\"");
            });
        }

        @Test
        @DisplayName("ABS over a subtraction keeps the nested expression")
        void shouldTranslateNestedArithmetic() {
            var inner = nested("SUBTRACT", attribute("income"), attribute("expenses"));
            var condition = compare(operation("ABS", inner), Condition.GREATER_THAN, constant(100));

            assertThat(convert(condition)).contains("$abs").contains("$subtract").contains("$income")
                    .contains("$expenses");
        }

        @Test
        @DisplayName("A bound value is an ordinary literal")
        void shouldUseBoundValue() {
            var condition = compare(operation("MULTIPLY", attribute("price"),
                    new FunctionArgument.ValueArgument(Value.of(3))), Condition.EQUALS, constant(9));

            assertThat(convert(condition)).contains("\"f0a1\": {\"$literal\": 3}");
        }

        @Test
        @DisplayName("A BigInteger that fits in a long becomes a long")
        void shouldNormalizeBigInteger() {
            var condition = compare(operation("ADD", attribute("a"),
                    new FunctionArgument.ValueArgument(Value.of(BigInteger.TEN))), Condition.EQUALS, constant(1));

            assertThat(convert(condition)).contains("{\"$literal\": 10}");
        }

        @Test
        @DisplayName("A BigInteger beyond 64 bits is rejected")
        void shouldRejectHugeBigInteger() {
            var condition = compare(operation("ADD", attribute("a"), new FunctionArgument.ValueArgument(
                    Value.of(BigInteger.ONE.shiftLeft(70)))), Condition.EQUALS, constant(1));

            assertThatThrownBy(() -> convert(condition)).isInstanceOf(UnsupportedOperationException.class);
        }

        @Test
        @DisplayName("DIVIDE is accepted with a fractional operand")
        void shouldDivideFractional() {
            var condition = compare(operation("DIVIDE", attribute("total"), FunctionArgument.literal(2.5)),
                    Condition.EQUALS, constant(2));

            assertThat(convert(condition)).contains("\"$divide\": [\"$$f0a0\", \"$$f0a1\"]");
        }

        @Test
        @DisplayName("DIVIDE accepts a fractional operand nested in another operation")
        void shouldDivideNestedFractional() {
            var condition = compare(operation("DIVIDE", attribute("total"),
                    nested("ADD", attribute("fee"), FunctionArgument.literal(1.5))),
                    Condition.EQUALS, constant(2));

            assertThat(convert(condition)).contains("$divide");
        }

        static java.util.stream.Stream<List<FunctionArgument>> invalidDivisions() {
            return java.util.stream.Stream.of(
                    List.of(attribute("a"), attribute("b")),
                    List.of(attribute("a"), FunctionArgument.literal(2)),
                    List.of(attribute("a"), FunctionArgument.literal(2.5F)),
                    List.of(attribute("a"), FunctionArgument.literal(0.0)),
                    List.of(attribute("a"), FunctionArgument.literal(BigDecimal.ZERO)));
        }

        @ParameterizedTest
        @MethodSource("invalidDivisions")
        @DisplayName("DIVIDE without a fractional operand or with a zero divisor is rejected")
        void shouldRejectDivision(List<FunctionArgument> arguments) {
            var condition = compare(operation("DIVIDE", arguments.toArray(FunctionArgument[]::new)), Condition.EQUALS, constant(1));

            assertThatThrownBy(() -> convert(condition)).isInstanceOf(UnsupportedOperationException.class)
                    .hasMessageContaining("MongoDB");
        }

        @Test
        @DisplayName("CONCAT keeps the operand order and guards stored strings")
        void shouldTranslateConcat() {
            var inner = nested("CONCAT", attribute("firstName"), FunctionArgument.literal(" "));
            var condition = compare(operation("CONCAT", inner, attribute("lastName")), Condition.EQUALS,
                    constant("Ota Santana"));

            var json = convert(condition);

            assertSoftly(soft -> {
                soft.assertThat(json).contains("\"$concat\": [\"$$f0a0\", \"$$f0a1\"]");
                soft.assertThat(json).contains("\"$concat\": [\"$$f1a0\", \"$$f1a1\"]");
                soft.assertThat(json).contains("{\"$literal\": \" \"}").contains("$type");
            });
        }

        @Test
        @DisplayName("LIKE ESCAPE becomes an anchored regular expression with escaped literals")
        void shouldTranslateLikeEscape() {
            var like = function("LIKE", attribute("code"), FunctionArgument.literal("ABC!_%"),
                    FunctionArgument.literal("!"));
            var condition = compare(like, Condition.EQUALS, constant(true));

            var json = convert(condition);

            assertSoftly(soft -> {
                soft.assertThat(json).contains("\"$regexMatch\"");
                soft.assertThat(json).contains("\"regex\": \"^\\\\x{41}\\\\x{42}\\\\x{43}\\\\x{5f}.*\\\\z\"");
                soft.assertThat(json).contains("\"options\": \"s\"");
            });
        }

        @Test
        @DisplayName("LIKE ESCAPE translates single-character wildcards")
        void shouldTranslateLikeWildcard() {
            var like = function("LIKE", attribute("code"), FunctionArgument.literal("A_"),
                    FunctionArgument.literal("!"));

            assertThat(convert(compare(like, Condition.EQUALS, constant(true)))).contains("x{41}.\\\\z");
        }

        @Test
        @DisplayName("LIKE ESCAPE with an invalid pattern keeps the core exception")
        void shouldRejectInvalidLikePattern() {
            var like = function("LIKE", attribute("code"), FunctionArgument.literal("A!B"),
                    FunctionArgument.literal("!"));

            assertThatThrownBy(() -> convert(compare(like, Condition.EQUALS, constant(true))))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("LIKE ESCAPE with a stored pattern is rejected")
        void shouldRejectAttributePattern() {
            var like = function("LIKE", attribute("code"), attribute("pattern"), FunctionArgument.literal("!"));

            assertThatThrownBy(() -> convert(compare(like, Condition.EQUALS, constant(true))))
                    .isInstanceOf(UnsupportedOperationException.class);
        }

        @Test
        @DisplayName("LIKE ESCAPE compared with false is rejected")
        void shouldRejectLikeFalse() {
            var like = function("LIKE", attribute("code"), FunctionArgument.literal("A"),
                    FunctionArgument.literal("!"));

            assertThatThrownBy(() -> convert(compare(like, Condition.EQUALS, constant(false))))
                    .isInstanceOf(UnsupportedOperationException.class);
        }

        @Test
        @DisplayName("An attribute reference inside IN is rejected instead of bound as a literal")
        void shouldRejectReferenceInIn() {
            var condition = compare(function("UPPER", attribute("name")), Condition.IN,
                    constant(List.of("A", ReferenceToken.of("other"))));

            assertThatThrownBy(() -> convert(condition)).isInstanceOf(UnsupportedOperationException.class);
        }

        @Test
        @DisplayName("An attribute reference with a native function on the left is translated")
        void shouldCompareFunctionWithReference() {
            var condition = compare(function("UPPER", attribute("firstName")), Condition.EQUALS,
                    new CriteriaOperand.Constant(Value.of(ReferenceToken.of("lastName"))));

            assertThat(convert(condition)).contains("$toUpper").contains("{\"$ifNull\": [\"$lastName\", null]}");
        }

        @Test
        @DisplayName("A $-prefixed referenced attribute is rejected")
        void shouldRejectInjection() {
            var condition = CriteriaCondition.eq(Element.of("stock", ReferenceToken.of("$where")));

            assertThatThrownBy(() -> convert(condition)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("Given calculated assignments")
    class Calculated {

        private List<Document> pipeline(Element... sets) {
            return NativeFunctionUpdate.pipeline(List.of(sets)).orElseThrow().stream()
                    .map(stage -> (Document) stage).toList();
        }

        @Test
        @DisplayName("Ordinary assignments do not create a pipeline")
        void shouldIgnoreOrdinary() {
            assertThat(NativeFunctionUpdate.pipeline(List.of(Element.of("name", "Ota")))).isEmpty();
        }

        @Test
        @DisplayName("SET stock = stock - 1 becomes a $set stage")
        void shouldCalculate() {
            var function = NativeFunction.of("SUBTRACT", attribute("stock"), FunctionArgument.literal(1));

            var stages = pipeline(Element.of("stock", function), Element.of("name", "Ota"));

            var set = stages.get(0).get("$set", Document.class);
            assertSoftly(soft -> {
                soft.assertThat(stages).hasSize(1);
                soft.assertThat(set.get("name")).isEqualTo(new Document("$literal", "Ota"));
                soft.assertThat(set.get("stock", Document.class).toJson()).contains("$subtract").contains("$stock");
            });
        }

        @Test
        @DisplayName("A reference assignment copies the other attribute")
        void shouldCopyAttribute() {
            var stages = pipeline(Element.of("backup", ReferenceToken.of("name")));

            assertThat(stages.get(0).get("$set", Document.class).toJson()).contains("$name");
        }

        @Test
        @DisplayName("An existing function can be assigned")
        void shouldAssignFunction() {
            var stages = pipeline(Element.of("name", NativeFunction.of("UPPER", attribute("name"))));

            assertThat(stages.get(0).toJson()).contains("$toUpper");
        }

        @Test
        @DisplayName("A swap is evaluated by a single $set stage")
        void shouldSwapInOneStage() {
            var stages = pipeline(Element.of("a", ReferenceToken.of("b")), Element.of("b", ReferenceToken.of("a")));

            assertThat(stages).hasSize(1);
        }

        @Test
        @DisplayName("Repeated assignments and nested references are rejected")
        void shouldRejectUnsafeAssignments() {
            var function = NativeFunction.of("ABS", attribute("a"));

            assertSoftly(soft -> {
                soft.assertThatThrownBy(() -> pipeline(Element.of("a", function), Element.of("a", 1)))
                        .isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> pipeline(Element.of("tags", List.of(ReferenceToken.of("a")))))
                        .isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> pipeline(Element.of("a", function),
                                Element.of("tags", List.of(ReferenceToken.of("a")))))
                        .isInstanceOf(UnsupportedOperationException.class);
            });
        }
    }
}
