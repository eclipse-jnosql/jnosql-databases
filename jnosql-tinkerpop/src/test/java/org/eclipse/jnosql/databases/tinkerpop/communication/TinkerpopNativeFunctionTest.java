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
package org.eclipse.jnosql.databases.tinkerpop.communication;

import org.apache.tinkerpop.gremlin.structure.Graph;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraph;
import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.Value;
import org.eclipse.jnosql.communication.function.FunctionArgument;
import org.eclipse.jnosql.communication.function.NativeFunction;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.CriteriaOperand;
import org.eclipse.jnosql.communication.semistructured.NativeFunctionQueries;
import org.eclipse.jnosql.communication.semistructured.DefaultSelectQuery;
import org.eclipse.jnosql.communication.semistructured.DefaultUpdateQuery;
import org.eclipse.jnosql.communication.semistructured.Element;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

@DisplayName("TinkerPop rejects native functions")
class TinkerpopNativeFunctionTest {

    private static FunctionArgument attr(String name) {
        return new FunctionArgument.AttributePath(name);
    }

    private static FunctionArgument value(Object value) {
        return new FunctionArgument.ValueArgument(Value.of(value));
    }

    private static CriteriaOperand fn(String name, FunctionArgument... args) {
        return new CriteriaOperand.Function(NativeFunction.of(name, args));
    }

    private static CriteriaOperand constant(Object value) {
        return new CriteriaOperand.Constant(Value.of(value));
    }

    private static CriteriaCondition eq(CriteriaOperand left, CriteriaOperand right) {
        return CriteriaCondition.of(left, Condition.EQUALS, right);
    }

    private Graph graph;

    @BeforeEach
    void setUp() {
        graph = TinkerGraph.open();
        graph.addVertex(T.label, "person", "name", "Otavio", "other", "OTAVIO", "age", 30);
        graph.addVertex(T.label, "person", "name", "otavio", "other", "x", "age", 31);
        graph.addVertex(T.label, "person", "name", "Maria", "other", "y", "age", 32);
        graph.addVertex(T.label, "person", "other", "z", "age", 33);
    }

    @AfterEach
    void tearDown() throws Exception {
        graph.close();
    }

    private List<Object> ages(CriteriaCondition condition) {
        var manager = new DefaultTinkerpopGraphDatabaseManager(graph);
        return manager.select(new DefaultSelectQuery(0, 0, "person", List.of(), List.of(), condition, false))
                .map(entity -> entity.find("age").orElseThrow().get())
                .sorted().toList();
    }

    static Stream<Arguments> unsupported() {
        return Stream.of(
                Arguments.of("UPPER", eq(fn("UPPER", attr("name")), constant("OTAVIO"))),
                Arguments.of("LOWER", eq(fn("LOWER", attr("name")), constant("maria"))),
                Arguments.of("UPPER IN", CriteriaCondition.of(fn("UPPER", attr("name")), Condition.IN,
                        constant(List.of("MARIA", "NOBODY")))),
                Arguments.of("ABS", eq(fn("ABS", attr("age")), constant(3))),
                Arguments.of("LENGTH", eq(fn("LENGTH", attr("name")), constant(3))),
                Arguments.of("LEFT", eq(fn("LEFT", attr("name"), value(3)), constant("Ota"))),
                Arguments.of("RIGHT", eq(fn("RIGHT", attr("name"), value(3)), constant("Ota"))),
                Arguments.of("nested LEFT", eq(fn("UPPER", new FunctionArgument.NativeArgument(
                        NativeFunction.of("LEFT", attr("name"), value(3)))), constant("OTA"))),
                Arguments.of("partial evaluation", eq(fn("LEFT", attr("name"), new FunctionArgument.NativeArgument(
                        NativeFunction.of("LENGTH", attr("other")))), constant("Ota"))),
                Arguments.of("native on the right", eq(new CriteriaOperand.Attribute("name"),
                        fn("UPPER", attr("other")))),
                Arguments.of("both sides", eq(fn("UPPER", attr("name")), fn("UPPER", attr("other")))),
                Arguments.of("null constant", eq(fn("UPPER", attr("name")), constant(null))),
                Arguments.of("LIKE", CriteriaCondition.of(fn("UPPER", attr("name")), Condition.LIKE, constant("O%"))),
                Arguments.of("AND group", CriteriaCondition.and(CriteriaCondition.eq(Element.of("age", 1)),
                        eq(fn("LEFT", attr("name"), value(3)), constant("Ota")))),
                Arguments.of("NOT", eq(fn("ABS", attr("age")), constant(3)).negate()));
    }

    @Nested
    @DisplayName("Given a JVM with the Turkish default locale")
    class TurkishLocale {

        private Locale previous;

        @BeforeEach
        void changeLocale() {
            previous = Locale.getDefault();
            Locale.setDefault(Locale.forLanguageTag("tr"));
        }

        @AfterEach
        void restoreLocale() {
            Locale.setDefault(previous);
        }

        @Test
        @DisplayName("UPPER is rejected because toUpper() follows the default locale")
        void shouldRejectUpper() {
            var manager = new DefaultTinkerpopGraphDatabaseManager(graph);
            var condition = eq(fn("UPPER", attr("name")), constant("OTAVIO"));

            assertThatThrownBy(() -> manager.select(new DefaultSelectQuery(0, 0, "person", List.of(), List.of(),
                    condition, false)).toList()).isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Nested
    @DisplayName("Given unsupported native functions")
    class Unsupported {

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.tinkerpop.communication.TinkerpopNativeFunctionTest#unsupported")
        void shouldRejectBeforeTouchingTheGraph(String name, CriteriaCondition condition) {
            var spied = spy(graph);
            var manager = new DefaultTinkerpopGraphDatabaseManager(spied);

            assertSoftly(soft -> {
                soft.assertThatThrownBy(() -> manager.select(
                        new DefaultSelectQuery(0, 0, "person", List.of(), List.of(), condition, false)).toList())
                        .isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.count(
                        new DefaultSelectQuery(0, 0, "person", List.of(), List.of(), condition, true)))
                        .isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.delete(NativeFunctionQueries.delete("person", condition, List.of())))
                        .isInstanceOf(UnsupportedOperationException.class);
            });
            verify(spied, never()).tx();
            verify(spied, never()).addVertex(any(Object[].class));
            assertThat(graph.traversal().V().count().next()).isEqualTo(4L);
        }

        @Test
        @DisplayName("A rejected delete removes no vertex from a real in-memory graph")
        void shouldNotDeleteAnything() {
            var manager = new DefaultTinkerpopGraphDatabaseManager(graph);
            var condition = eq(fn("ABS", attr("age")), constant(30));

            assertSoftly(soft -> soft.assertThatThrownBy(() ->
                    manager.delete(NativeFunctionQueries.delete("person", condition, List.of())))
                    .isInstanceOf(UnsupportedOperationException.class));
            assertThat(graph.traversal().V().count().next()).isEqualTo(4L);
        }
    }

    private static CriteriaCondition compare(CriteriaOperand left, Condition condition, Object value) {
        return CriteriaCondition.of(left, condition, constant(value));
    }

    private static FunctionArgument nestedArg(String name, FunctionArgument... args) {
        return new FunctionArgument.NativeArgument(NativeFunction.of(name, args));
    }

    private static CriteriaCondition reference(Condition condition, String left, String right) {
        return CriteriaCondition.of(new CriteriaOperand.Attribute(left), condition,
                new CriteriaOperand.Constant(Value.of(ReferenceToken.of(right))));
    }

    private static CriteriaCondition like(String pattern) {
        return compare(fn("LIKE", attr("code"), value(pattern), value("!")), Condition.EQUALS, true);
    }

    static Stream<Arguments> scalar() {
        var fullName = CriteriaCondition.of(fn("CONCAT", attr("first"), attr("last")), Condition.EQUALS,
                new CriteriaOperand.Attribute("full"));
        var spaced = compare(fn("CONCAT", nestedArg("CONCAT", attr("first"), value(" ")), attr("last")),
                Condition.EQUALS, "Ota Santana");
        var inclusive = CriteriaCondition.of(fn("CONCAT", attr("first"), value("!")), Condition.BETWEEN,
                constant(List.of("Ota!", "Ota!")));
        return Stream.of(
                Arguments.of("stock < minimumStock", reference(Condition.LESSER_THAN, "stock", "minimumStock"), List.of("a")),
                Arguments.of("stock = minimumStock", reference(Condition.EQUALS, "stock", "minimumStock"), List.of("c")),
                Arguments.of("stock > minimumStock", reference(Condition.GREATER_THAN, "stock", "minimumStock"), List.of("b")),
                Arguments.of("stock >= minimumStock", reference(Condition.GREATER_EQUALS_THAN, "stock", "minimumStock"),
                        List.of("b", "c")),
                Arguments.of("stock <= minimumStock", reference(Condition.LESSER_EQUALS_THAN, "stock", "minimumStock"),
                        List.of("a", "c")),
                Arguments.of("NOT a reference", reference(Condition.LESSER_THAN, "stock", "minimumStock").negate(),
                        List.of("b", "c")),
                Arguments.of("reference inside AND", CriteriaCondition.and(CriteriaCondition.eq(Element.of("first", "X")),
                        reference(Condition.GREATER_THAN, "stock", "minimumStock")), List.of("b")),
                Arguments.of("CONCAT = attribute", fullName, List.of("a")),
                Arguments.of("nested CONCAT", spaced, List.of("a")),
                Arguments.of("CONCAT IN", CriteriaCondition.of(fn("CONCAT", attr("first"), value(" ")), Condition.IN,
                        constant(List.of("Ota ", "Z "))), List.of("a")),
                Arguments.of("CONCAT BETWEEN includes the upper bound", inclusive, List.of("a")),
                Arguments.of("LIKE ESCAPE literal underscore", like("AB!_C"), List.of("a")),
                Arguments.of("LIKE ESCAPE wildcard", like("AB!_%"), List.of("a", "c")),
                Arguments.of("NOT LIKE ESCAPE", like("AB!_%").negate(), List.of("b")));
    }

    static Stream<Arguments> unsupportedScalar() {
        return Stream.of(
                Arguments.of("ADD", compare(fn("ADD", attr("stock"), value(1)), Condition.EQUALS, 4)),
                Arguments.of("SUBTRACT", compare(fn("SUBTRACT", attr("stock"), value(1)), Condition.EQUALS, 2)),
                Arguments.of("MULTIPLY", compare(fn("MULTIPLY", attr("stock"), attr("minimumStock")),
                        Condition.GREATER_THAN, 10)),
                Arguments.of("DIVIDE", compare(fn("DIVIDE", attr("stock"), value(2.5)), Condition.EQUALS, 1)),
                Arguments.of("NEGATE", compare(fn("NEGATE", attr("stock")), Condition.LESSER_THAN, 0)),
                Arguments.of("POSITIVE", compare(fn("POSITIVE", attr("stock")), Condition.LESSER_THAN, 0)),
                Arguments.of("ABS of a difference", compare(fn("ABS", nestedArg("SUBTRACT", attr("stock"),
                        attr("minimumStock"))), Condition.GREATER_THAN, 100)),
                Arguments.of("CONCAT with a null", compare(fn("CONCAT", attr("first"), value(null)), Condition.EQUALS, "x")),
                Arguments.of("CONCAT compared with null", compare(fn("CONCAT", attr("first"), value("x")),
                        Condition.EQUALS, null)),
                Arguments.of("CONCAT with plain LIKE", CriteriaCondition.of(fn("CONCAT", attr("first"), value("x")),
                        Condition.LIKE, constant("O%"))),
                Arguments.of("LIKE ESCAPE false", compare(fn("LIKE", attr("code"), value("A"), value("!")),
                        Condition.EQUALS, false)),
                Arguments.of("LIKE ESCAPE greater", compare(fn("LIKE", attr("code"), value("A"), value("!")),
                        Condition.GREATER_THAN, 1)),
                Arguments.of("LIKE ESCAPE pattern attribute", compare(fn("LIKE", attr("code"), attr("first"),
                        value("!")), Condition.EQUALS, true)),
                Arguments.of("reference in IN", CriteriaCondition.in(Element.of("a", List.of(ReferenceToken.of("b"))))),
                Arguments.of("reference in LIKE", CriteriaCondition.like(Element.of("a", ReferenceToken.of("b")))),
                Arguments.of("reference in BETWEEN", CriteriaCondition.between(Element.of("a",
                        List.of(ReferenceToken.of("b"), 3)))));
    }

    @Nested
    @DisplayName("Given scalar operations")
    class ScalarOperations {

        private Graph scalarGraph;

        @BeforeEach
        void fill() {
            scalarGraph = TinkerGraph.open();
            scalarGraph.addVertex(T.label, "person", "name", "a", "stock", 3, "minimumStock", 5, "first", "Ota",
                    "last", "Santana", "full", "OtaSantana", "code", "AB_C");
            scalarGraph.addVertex(T.label, "person", "name", "b", "stock", 9, "minimumStock", 5, "first", "X",
                    "last", 5, "full", "XY", "code", "ABXC");
            scalarGraph.addVertex(T.label, "person", "name", "c", "stock", 5L, "minimumStock", 5.0, "first", "Y",
                    "code", "AB_CD");
        }

        @AfterEach
        void close() throws Exception {
            scalarGraph.close();
        }

        private List<Object> names(CriteriaCondition condition) {
            var manager = new DefaultTinkerpopGraphDatabaseManager(scalarGraph);
            return manager.select(new DefaultSelectQuery(0, 0, "person", List.of(), List.of(), condition, false))
                    .map(entity -> entity.find("name").orElseThrow().get())
                    .sorted().toList();
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.tinkerpop.communication.TinkerpopNativeFunctionTest#scalar")
        @DisplayName("The portable traversal selects the expected vertices of an in-memory reference graph")
        void shouldSelect(String name, CriteriaCondition condition, List<String> expected) {
            assertSoftly(soft -> soft.assertThat(names(condition)).containsExactlyElementsOf(expected));
        }

        @Test
        @DisplayName("An attribute reference is a labelled step comparison and never a literal value")
        void shouldBuildTheTraversalStructure() {
            var traversal = TraversalExecutor.getPredicate(reference(Condition.LESSER_THAN, "stock", "minimumStock"));

            assertSoftly(soft -> soft.assertThat(traversal.toString())
                    .isEqualTo("[StartStep(null)@[jnosql.vertex], PropertiesStep([minimumStock],value)@[jnosql.right], "
                            + "SelectOneStep(last,jnosql.vertex,null), PropertiesStep([stock],value), "
                            + "WherePredicateStep(null,lt(jnosql.right))]"));
        }

        @Test
        @DisplayName("CONCAT is the guarded concat step with no lambda, script or math step")
        void shouldNotUseLambdas() {
            var traversal = TraversalExecutor.getPredicate(CriteriaCondition.of(
                    fn("CONCAT", attr("first"), attr("last")), Condition.EQUALS, constant("OtaSantana")));

            assertSoftly(soft -> soft.assertThat(traversal.toString())
                    .isEqualTo("[StartStep(null)@[jnosql.vertex], PropertiesStep([last],value), "
                            + "IsStep(typeOf(STRING))@[jnosql.operand.0], SelectOneStep(last,jnosql.vertex,null), "
                            + "PropertiesStep([first],value), IsStep(typeOf(STRING)), "
                            + "ConcatStep([[SelectOneStep(last,jnosql.operand.0,null)]]), IsStep(eq(OtaSantana))]"));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.tinkerpop.communication.TinkerpopNativeFunctionTest#unsupportedScalar")
        @DisplayName("Unsupported combinations are rejected before the graph is touched")
        void shouldReject(String name, CriteriaCondition condition) {
            var spied = spy(scalarGraph);
            var manager = new DefaultTinkerpopGraphDatabaseManager(spied);

            assertSoftly(soft -> {
                soft.assertThatThrownBy(() -> manager.select(
                        new DefaultSelectQuery(0, 0, "person", List.of(), List.of(), condition, false)).toList())
                        .isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.count(
                        new DefaultSelectQuery(0, 0, "person", List.of(), List.of(), condition, true)))
                        .isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.delete(new DefaultDeleteQuery("person", condition, List.of())))
                        .isInstanceOf(UnsupportedOperationException.class);
            });
            verify(spied, never()).tx();
            assertThat(scalarGraph.traversal().V().count().next()).isEqualTo(3L);
        }

        @Test
        @DisplayName("A malformed escape is an invalid argument")
        void shouldRejectMalformedEscape() {
            assertSoftly(soft -> soft.assertThatThrownBy(() -> names(like("AB!")))
                    .isInstanceOf(IllegalArgumentException.class));
        }

        static Stream<Element> assignments() {
            return Stream.of(Element.of("stock", ReferenceToken.of("minimumStock")),
                    Element.of("stock", NativeFunction.of("SUBTRACT", attr("stock"), value(1))),
                    Element.of("first", NativeFunction.of("UPPER", attr("first"))));
        }

        @ParameterizedTest
        @MethodSource("assignments")
        @DisplayName("Calculated assignments are rejected and no vertex changes")
        void shouldRejectCalculatedUpdate(Element assignment) {
            var spied = spy(scalarGraph);
            var manager = new DefaultTinkerpopGraphDatabaseManager(spied);
            var query = new DefaultUpdateQuery("person", List.of(Element.of("last", "z"), assignment),
                    CriteriaCondition.eq(Element.of("name", "a")));

            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.update(query))
                    .isInstanceOf(UnsupportedOperationException.class));
            verify(spied, never()).tx();
            assertThat(scalarGraph.traversal().V().has("name", "a").values("last").next()).isEqualTo("Santana");
        }

        @Test
        @DisplayName("An ordinary update keeps working")
        void shouldKeepOrdinaryUpdates() {
            var manager = new DefaultTinkerpopGraphDatabaseManager(scalarGraph);

            manager.update(new DefaultUpdateQuery("person", List.of(Element.of("last", "z")),
                    CriteriaCondition.eq(Element.of("name", "a"))));

            assertThat(scalarGraph.traversal().V().has("name", "a").values("last").next()).isEqualTo("z");
        }
    }
}
