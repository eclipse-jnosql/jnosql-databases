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
package org.eclipse.jnosql.databases.questdb.communication;

import jakarta.data.Sort;
import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.Value;
import org.eclipse.jnosql.communication.function.FunctionArgument;
import org.eclipse.jnosql.communication.function.NativeFunction;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.CriteriaOperand;
import org.eclipse.jnosql.communication.semistructured.DefaultSelectQuery;
import org.eclipse.jnosql.communication.semistructured.NativeFunctionQueries;
import org.eclipse.jnosql.communication.semistructured.Element;
import org.eclipse.jnosql.communication.semistructured.SelectQuery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

@DisplayName("QuestDB native function translation to QuestDB SQL")
class QuestDBNativeFunctionTest {

    private static final String TABLE = "sensor_reading";

    private static FunctionArgument attr(String name) {
        return new FunctionArgument.AttributePath(name);
    }

    private static FunctionArgument value(Object value) {
        return new FunctionArgument.ValueArgument(Value.of(value));
    }

    private static FunctionArgument nested(String name, FunctionArgument... arguments) {
        return new FunctionArgument.NativeArgument(NativeFunction.of(name, arguments));
    }

    private static CriteriaOperand fn(String name, FunctionArgument... arguments) {
        return new CriteriaOperand.Function(NativeFunction.of(name, arguments));
    }

    private static CriteriaOperand attrOperand(String name) {
        return new CriteriaOperand.Attribute(name);
    }

    private static CriteriaOperand constant(Object value) {
        return new CriteriaOperand.Constant(Value.of(value));
    }

    private static CriteriaCondition eq(CriteriaOperand left, CriteriaOperand right) {
        return CriteriaCondition.of(left, Condition.EQUALS, right);
    }

    private record Rendered(String statement, List<Object> parameters) {
    }

    private static Rendered select(CriteriaCondition condition) {
        var query = QuestDBQueryConverter.convert(SelectQuery.builder().select().from(TABLE).where(condition).build());
        return new Rendered(query.statement(), query.parameters());
    }

    private static Rendered count(CriteriaCondition condition) {
        var query = QuestDBQueryConverter.count(SelectQuery.builder().select().from(TABLE).where(condition).build());
        return new Rendered(query.statement(), query.parameters());
    }

    static Stream<Arguments> supported() {
        return Stream.of(
                Arguments.of("UPPER on the attribute", eq(fn("UPPER", attr("name")), constant("OTAVIO")),
                        "(upper(\"name\") = $1)",
                        List.of("OTAVIO")),
                Arguments.of("LOWER on the attribute", eq(fn("LOWER", attr("name")), constant("otavio")),
                        "(lower(\"name\") = $1)",
                        List.of("otavio")),
                Arguments.of("LENGTH on the attribute", eq(fn("LENGTH", attr("name")), constant(6)),
                        "(nullif(length(\"name\"), -1) = $1)",
                        List.of(6)),
                Arguments.of("ABS on the attribute", CriteriaCondition.of(fn("ABS", attr("value")), Condition.GREATER_THAN, constant(2)),
                        "(abs(\"value\") > $1)",
                        List.of(2)),
                Arguments.of("native function on the right", eq(attrOperand("name"), fn("UPPER", attr("other"))),
                        "(\"name\" = upper(\"other\"))",
                        List.of()),
                Arguments.of("native functions on both sides", eq(fn("UPPER", attr("name")), fn("LOWER", attr("other"))),
                        "(upper(\"name\") = lower(\"other\"))",
                        List.of()),
                Arguments.of("nested functions", eq(fn("UPPER", nested("LOWER", attr("name"))), constant("OTAVIO")),
                        "(upper(lower(\"name\")) = $1)",
                        List.of("OTAVIO")),
                Arguments.of("evaluable function result as a plain value", eq(fn("UPPER", attr("name")), constant("OTAVIO")),
                        "(upper(\"name\") = $1)",
                        List.of("OTAVIO")),
                Arguments.of("IN with a native function", CriteriaCondition.of(fn("UPPER", attr("name")), Condition.IN, constant(List.of("A", "B"))),
                        "(upper(\"name\") IN ($1, $2))",
                        List.of("A", "B")),
                Arguments.of("BETWEEN with a native function", CriteriaCondition.of(fn("ABS", attr("value")), Condition.BETWEEN, constant(List.of(1, 5))),
                        "(abs(\"value\") BETWEEN $1 AND $2)",
                        List.of(1, 5)),
                Arguments.of("LEFT on the attribute", eq(fn("LEFT", attr("name"), value(3)), constant("Ota")),
                        "(left(\"name\", $1) = $2)",
                        List.of(3, "Ota")),
                Arguments.of("RIGHT on the attribute", eq(fn("RIGHT", attr("name"), value(3)), constant("vio")),
                        "(right(\"name\", $1) = $2)",
                        List.of(3, "vio")),
                Arguments.of("nested LEFT in UPPER", eq(fn("UPPER", nested("LEFT", attr("name"), value(3))), constant("OTA")),
                        "(upper(left(\"name\", $1)) = $2)",
                        List.of(3, "OTA")),
                Arguments.of("partial evaluation binds the length as a number", eq(fn("LEFT", attr("name"), value(3)), constant("Ota")),
                        "(left(\"name\", $1) = $2)",
                        List.of(3, "Ota")),
                Arguments.of("LENGTH nested as the length", eq(fn("LEFT", attr("name"), nested("LENGTH", attr("other"))), attrOperand("prefix")),
                        "(left(\"name\", nullif(length(\"other\"), -1)) = \"prefix\")",
                        List.of()));
    }

    static Stream<Arguments> unsupported() {
        return Stream.of(
                Arguments.of("LIKE", CriteriaCondition.of(fn("UPPER", attr("name")), Condition.LIKE, constant("O%"))),
                Arguments.of("null comparison", eq(fn("UPPER", attr("name")), constant(null))),
                Arguments.of("temporal identifier as the function argument", eq(fn("UPPER", attr("_id")), constant("A"))),
                Arguments.of("temporal identifier on the other side", eq(attrOperand("_id"), fn("UPPER", attr("name")))),
                Arguments.of("unknown function", eq(new CriteriaOperand.Function(NativeFunction.of("SOUNDEX", attr("name"))), constant("A"))),
                Arguments.of("unsupported function inside an AND group", CriteriaCondition.and(CriteriaCondition.eq(Element.of("value", 1)), eq(new CriteriaOperand.Function(NativeFunction.of("SOUNDEX", attr("name"))), constant("A")))),
                Arguments.of("unsupported function under NOT", eq(new CriteriaOperand.Function(NativeFunction.of("SOUNDEX", attr("name"))), constant("A")).negate()),
                Arguments.of("length from a stored attribute", eq(fn("LEFT", attr("name"), attr("value")), constant("A"))),
                Arguments.of("length from a non LENGTH function", eq(fn("LEFT", attr("name"), nested("ABS", attr("value"))), constant("A"))));
    }

    @Nested
    @DisplayName("Given supported native functions")
    class Supported {

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.questdb.communication.QuestDBNativeFunctionTest#supported")
        void shouldTranslate(String name, CriteriaCondition condition, String where, List<Object> parameters) {
            var rendered = select(condition);

            assertSoftly(soft -> {
                soft.assertThat(rendered.statement()).isEqualTo("SELECT * FROM \"" + TABLE + "\" WHERE " + where);
                soft.assertThat(rendered.parameters()).containsExactlyElementsOf(parameters);
            });
        }

        @Test
        @DisplayName("COUNT uses the same native predicate")
        void shouldTranslateCount() {
            var rendered = count(eq(fn("UPPER", attr("name")), constant("OTAVIO")));

            assertSoftly(soft -> {
                soft.assertThat(rendered.statement()).isEqualTo("SELECT COUNT(*) FROM \"sensor_reading\" WHERE (upper(\"name\") = $1)");
                soft.assertThat(rendered.parameters()).containsExactlyElementsOf(List.of("OTAVIO"));
            });
        }

        @Test
        @DisplayName("A native predicate keeps the temporal restriction next to it")
        void shouldKeepTemporalRestriction() {
            var ts = Instant.parse("2026-09-08T17:00:00Z");
            var rendered = select(CriteriaCondition.and(CriteriaCondition.eq(Element.of("_id", ts)),
                    eq(fn("UPPER", attr("name")), constant("OTAVIO"))));

            assertSoftly(soft -> {
                soft.assertThat(rendered.statement()).isEqualTo("SELECT * FROM \"" + TABLE + "\" WHERE (\"timestamp\" = $1 AND (upper(\"name\") = $2))");
                soft.assertThat(rendered.parameters()).containsExactlyElementsOf(List.of(QuestDBEntityConverter.queryValue("_id", ts), "OTAVIO"));
            });
        }

        @Test
        @DisplayName("OR, AND and NOT keep their grouping around native predicates")
        void shouldKeepBooleanGrouping() {
            var native1 = eq(fn("UPPER", attr("name")), constant("OTAVIO"));
            var native2 = eq(fn("LOWER", attr("other")), constant("x"));
            var value = CriteriaCondition.of(attrOperand("value"), Condition.GREATER_THAN, constant(20.5D));

            var rendered = select(CriteriaCondition.and(CriteriaCondition.or(value, native1), native2.negate()));

            assertSoftly(soft -> {
                soft.assertThat(rendered.statement()).isEqualTo("SELECT * FROM \"" + TABLE + "\" WHERE ((\"value\" > $1 OR (upper(\"name\") = $2)) AND NOT ((lower(\"other\") = $3)))");
                soft.assertThat(rendered.parameters()).containsExactlyElementsOf(List.of(20.5D, "OTAVIO", "x"));
            });
        }

        @Test
        @DisplayName("NOT wraps a native predicate")
        void shouldNegate() {
            var rendered = select(eq(fn("UPPER", attr("name")), constant("OTAVIO")).negate());

            assertThat(rendered.statement()).isEqualTo("SELECT * FROM \"" + TABLE + "\" WHERE NOT ((upper(\"name\") = $1))");
        }

        @Test
        @DisplayName("Ordering and limits are appended after the native predicate")
        void shouldKeepOrderAndLimit() {
            var query = new DefaultSelectQuery(5, 2, TABLE, List.of(), List.of(Sort.desc("_id")),
                    eq(fn("UPPER", attr("name")), constant("OTAVIO")), false);

            assertThat(QuestDBQueryConverter.convert(query).statement()).isEqualTo("SELECT * FROM \"sensor_reading\" WHERE (upper(\"name\") = $1) ORDER BY \"timestamp\" DESC LIMIT $2, $3");
        }

        @Test
        @DisplayName("A hostile value stays a bound parameter")
        void shouldBindHostileValue() {
            var rendered = select(eq(fn("UPPER", attr("name")), constant("x') OR 1=1 --")));

            assertSoftly(soft -> {
                soft.assertThat(rendered.statement()).isEqualTo(
                        "SELECT * FROM \"sensor_reading\" WHERE (upper(\"name\") = $1)");
                soft.assertThat(rendered.parameters()).containsExactly("x') OR 1=1 --");
            });
        }

        @Test
        @DisplayName("A hostile attribute name is rejected before a statement exists")
        void shouldRejectHostileAttribute() {
            assertThatThrownBy(() -> select(eq(fn("UPPER", attr("name\") OR 1=1 --")), constant("A"))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("Given unsupported native functions")
    class Unsupported {

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.questdb.communication.QuestDBNativeFunctionTest#unsupported")
        void shouldRejectWithUnsupportedOperation(String name, CriteriaCondition condition) {
            assertSoftly(soft -> {
                soft.assertThatThrownBy(() -> select(condition)).isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> count(condition)).isInstanceOf(UnsupportedOperationException.class);
            });
        }

        @Test
        @DisplayName("A negative length keeps the core validation contract and is never sent to the database")
        void shouldRejectNegativeLength() {
            assertThatThrownBy(() -> select(eq(fn("LEFT", attr("name"), value(-1)), constant("A"))))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("A length beyond the numeric range is clamped because it returns the whole string")
        void shouldClampHugeLength() {
            var rendered = select(eq(fn("RIGHT", attr("name"), value(Long.MAX_VALUE)), constant("A")));

            assertThat(rendered.parameters().get(0)).isEqualTo(Integer.MAX_VALUE);
        }
    }

    private static CriteriaCondition compare(CriteriaOperand left, Condition condition, Object value) {
        return CriteriaCondition.of(left, condition, constant(value));
    }

    private static Element calculated(String column, String name, FunctionArgument... arguments) {
        return Element.of(column, NativeFunction.of(name, arguments));
    }

    private static Rendered update(List<Element> sets, CriteriaCondition condition) {
        var query = QuestDBQueryConverter.update(NativeFunctionQueries.update(TABLE, sets, condition));
        return new Rendered(query.statement(), query.parameters());
    }

    static Stream<Arguments> scalar() {
        return Stream.of(
                Arguments.of("attribute comparison",
                        CriteriaCondition.lt(Element.of("stock", ReferenceToken.of("minimumStock"))),
                        "(\"stock\" < \"minimumStock\" AND \"stock\" IS NOT NULL AND \"minimumStock\" IS NOT NULL)", List.of()),
                Arguments.of("MULTIPLY",
                        compare(fn("MULTIPLY", attr("price"), attr("quantity")), Condition.GREATER_THAN, 1000),
                        "((\"price\" * \"quantity\") > $1)", List.of(1000L)),
                Arguments.of("SUBTRACT nested in ABS",
                        compare(fn("ABS", nested("SUBTRACT", attr("income"), attr("expenses"))),
                                Condition.GREATER_THAN, 100),
                        "(abs((\"income\" - \"expenses\")) > $1)", List.of(100L)),
                Arguments.of("ADD with a negative value", compare(fn("ADD", attr("a"), value(-5)),
                        Condition.EQUALS, 3), "((\"a\" + $1) = $2)", List.of(-5L, 3L)),
                Arguments.of("DIVIDE by a double",
                        compare(fn("DIVIDE", attr("total"), value(2.5)), Condition.GREATER_THAN, 10),
                        "((\"total\" / $1) > $2)", List.of(2.5, 10L)),
                Arguments.of("NEGATE", compare(fn("NEGATE", attr("price")), Condition.LESSER_THAN, 0),
                        "((-\"price\") < $1)", List.of(0L)),
                Arguments.of("POSITIVE", compare(fn("POSITIVE", attr("price")), Condition.LESSER_THAN, 0),
                        "((\"price\" * 1) < $1)", List.of(0L)),
                Arguments.of("LENGTH in a calculation",
                        compare(fn("ADD", nested("LENGTH", attr("name")), value(1)), Condition.EQUALS, 4),
                        "((nullif(length(\"name\"), -1) + $1) = $2)", List.of(1L, 4L)),
                Arguments.of("CONCAT is null when a stored operand is null",
                        compare(fn("CONCAT", attr("firstName"), attr("lastName")), Condition.EQUALS, "Ota"),
                        "(CASE WHEN \"firstName\" IS NOT NULL AND \"lastName\" IS NOT NULL THEN "
                                + "concat(\"firstName\", \"lastName\") END = $1)", List.of("Ota")),
                Arguments.of("CONCAT with a value", compare(fn("CONCAT", attr("firstName"), value("x")),
                        Condition.EQUALS, "Ota"),
                        "(CASE WHEN \"firstName\" IS NOT NULL THEN concat(\"firstName\", $1) END = $2)",
                        List.of("x", "Ota")),
                Arguments.of("an existing function inside a concatenation",
                        compare(fn("CONCAT", nested("UPPER", attr("firstName")), value("x")), Condition.EQUALS, "OX"),
                        "(CASE WHEN (upper(\"firstName\")) IS NOT NULL THEN concat(upper(\"firstName\"), $1) END = $2)",
                        List.of("x", "OX")));
    }

    static Stream<Arguments> unsupportedScalar() {
        return Stream.of(
                Arguments.of("DIVIDE integers", compare(fn("DIVIDE", attr("a"), value(2)), Condition.EQUALS, 1)),
                Arguments.of("DIVIDE by zero", compare(fn("DIVIDE", attr("a"), value(0.0)), Condition.EQUALS, 1)),
                Arguments.of("DIVIDE by an attribute",
                        compare(fn("DIVIDE", attr("a"), attr("b")), Condition.EQUALS, 1)),
                Arguments.of("BigDecimal", compare(fn("MULTIPLY", attr("a"), value(new BigDecimal("1.5"))),
                        Condition.EQUALS, 1)),
                Arguments.of("BigInteger beyond a long", compare(fn("MULTIPLY", attr("a"),
                        value(BigInteger.TWO.pow(70))), Condition.EQUALS, 1)),
                Arguments.of("null operand", compare(fn("MULTIPLY", attr("a"), value(null)), Condition.EQUALS, 1)),
                Arguments.of("temporal identifier in a calculation",
                        compare(fn("ADD", attr("_id"), value(1)), Condition.EQUALS, 1)),
                Arguments.of("temporal identifier as a reference",
                        CriteriaCondition.lt(Element.of("_id", ReferenceToken.of("other")))),
                Arguments.of("reference to the temporal identifier",
                        CriteriaCondition.lt(Element.of("a", ReferenceToken.of("_id")))),
                Arguments.of("LIKE ESCAPE", compare(fn("LIKE", attr("a"), value("x"), value("!")),
                        Condition.EQUALS, true)),
                Arguments.of("LIKE ESCAPE false", compare(fn("LIKE", attr("a"), value("x"), value("!")),
                        Condition.EQUALS, false)),
                Arguments.of("a stored length in LEFT", compare(fn("LEFT", attr("name"), attr("size")),
                        Condition.EQUALS, "O")));
    }

    static Stream<Arguments> assignments() {
        var where = CriteriaCondition.eq(Element.of("location", "Lisbon"));
        return Stream.of(
                Arguments.of("calculated arithmetic",
                        List.of(calculated("value", "SUBTRACT", attr("value"), value(1))),
                        "UPDATE \"sensor_reading\" SET \"value\" = (\"value\" - $1) WHERE \"location\" = $2",
                        List.of(1L, "Lisbon")),
                Arguments.of("existing function", List.of(calculated("name", "UPPER", attr("name"))),
                        "UPDATE \"sensor_reading\" SET \"name\" = upper(\"name\") WHERE \"location\" = $1",
                        List.of("Lisbon")),
                Arguments.of("attribute reference", List.of(Element.of("a", ReferenceToken.of("b"))),
                        "UPDATE \"sensor_reading\" SET \"a\" = \"b\" WHERE \"location\" = $1", List.of("Lisbon")),
                Arguments.of("ordinary and calculated together",
                        List.of(Element.of("label", "x"), calculated("value", "MULTIPLY", attr("value"), value(2))),
                        "UPDATE \"sensor_reading\" SET \"label\" = $1, \"value\" = (\"value\" * $2) "
                                + "WHERE \"location\" = $3", List.of("x", 2L, "Lisbon")),
                Arguments.of("ordinary assignment stays bound", List.of(Element.of("value", 7)),
                        "UPDATE \"sensor_reading\" SET \"value\" = $1 WHERE \"location\" = $2",
                        List.of(7, "Lisbon")),
                Arguments.of("calculated assignment with a native predicate", List.of(
                        calculated("value", "ADD", attr("value"), value(1))),
                        "UPDATE \"sensor_reading\" SET \"value\" = (\"value\" + $1) WHERE \"location\" = $2",
                        List.of(1L, "Lisbon"))).map(arguments -> Arguments.of(
                arguments.get()[0], arguments.get()[1], arguments.get()[2], arguments.get()[3], where));
    }

    static Stream<Arguments> unsupportedAssignments() {
        return Stream.of(
                Arguments.of("duplicate target", List.of(calculated("a", "ADD", attr("a"), value(1)),
                        Element.of("a", 2))),
                Arguments.of("swap between assignments", List.of(Element.of("a", ReferenceToken.of("b")),
                        Element.of("b", ReferenceToken.of("a")))),
                Arguments.of("reading another written column", List.of(calculated("a", "ADD", attr("b"), value(1)),
                        Element.of("b", 3))),
                Arguments.of("reference inside a collection", List.of(Element.of("tags",
                        List.of(ReferenceToken.of("x"))))),
                Arguments.of("LIKE assignment", List.of(calculated("a", "LIKE", attr("b"), value("x"), value("!")))),
                Arguments.of("temporal identifier target", List.of(calculated("_id", "ADD", attr("a"), value(1)))),
                Arguments.of("temporal identifier operand", List.of(calculated("a", "ADD", attr("_id"), value(1)))),
                Arguments.of("integer division", List.of(calculated("a", "DIVIDE", attr("a"), value(2)))),
                Arguments.of("a valid assignment next to an unsupported one", List.of(
                        calculated("a", "ADD", attr("a"), value(1)),
                        calculated("b", "SOUNDEX", attr("b")))));
    }

    @Nested
    @DisplayName("Given scalar operations")
    class ScalarOperations {

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.questdb.communication.QuestDBNativeFunctionTest#scalar")
        void shouldRender(String name, CriteriaCondition condition, String sql, List<Object> parameters) {
            var rendered = select(condition);

            assertSoftly(soft -> {
                soft.assertThat(rendered.statement()).isEqualTo("SELECT * FROM \"" + TABLE + "\" WHERE " + sql);
                soft.assertThat(rendered.parameters()).isEqualTo(parameters);
            });
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.questdb.communication.QuestDBNativeFunctionTest#unsupportedScalar")
        void shouldRejectWithUnsupportedOperation(String name, CriteriaCondition condition) {
            assertSoftly(soft -> {
                soft.assertThatThrownBy(() -> select(condition)).isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> count(condition)).isInstanceOf(UnsupportedOperationException.class);
            });
        }

        @Test
        @DisplayName("A calculation keeps the temporal restriction, ordering and limits")
        void shouldKeepTemporalRestriction() {
            var instant = Instant.parse("2026-01-01T00:00:00Z");
            var condition = CriteriaCondition.and(CriteriaCondition.gte(Element.of("_id", instant)),
                    compare(fn("MULTIPLY", attr("price"), attr("quantity")), Condition.GREATER_THAN, 1000));
            var rendered = QuestDBQueryConverter.convert(new DefaultSelectQuery(5, 2, TABLE, List.of(),
                    List.of(Sort.desc("_id")), condition, false));

            assertThat(rendered.statement()).startsWith("SELECT * FROM \"sensor_reading\" WHERE "
                            + "(\"timestamp\" >= $1 AND ((\"price\" * \"quantity\") > $2)) ORDER BY \"timestamp\" DESC")
                    .contains("LIMIT");
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.questdb.communication.QuestDBNativeFunctionTest#assignments")
        void shouldRenderAssignments(String name, List<Element> sets, String sql, List<Object> parameters,
                                     CriteriaCondition where) {
            var rendered = update(sets, where);

            assertSoftly(soft -> {
                soft.assertThat(rendered.statement()).isEqualTo(sql);
                soft.assertThat(rendered.parameters()).isEqualTo(parameters);
            });
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.questdb.communication.QuestDBNativeFunctionTest#unsupportedAssignments")
        void shouldRejectAssignments(String name, List<Element> sets) {
            assertThatThrownBy(() -> update(sets, CriteriaCondition.eq(Element.of("location", "Lisbon"))))
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }
}
