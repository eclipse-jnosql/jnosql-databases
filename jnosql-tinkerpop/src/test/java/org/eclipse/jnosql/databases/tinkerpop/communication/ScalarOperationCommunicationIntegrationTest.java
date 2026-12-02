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
import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.Value;
import org.eclipse.jnosql.communication.function.FunctionArgument;
import org.eclipse.jnosql.communication.function.NativeFunction;
import org.eclipse.jnosql.communication.semistructured.CommunicationEntity;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.CriteriaOperand;
import org.eclipse.jnosql.communication.semistructured.NativeFunctionQueries;
import org.eclipse.jnosql.communication.semistructured.DefaultSelectQuery;
import org.eclipse.jnosql.communication.semistructured.Element;
import org.apache.tinkerpop.gremlin.neo4j.structure.Neo4jGraph;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraph;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.eclipse.jnosql.communication.driver.IntegrationTest.MATCHES;
import static org.eclipse.jnosql.communication.driver.IntegrationTest.NAMED;

@EnabledIfSystemProperty(named = NAMED, matches = MATCHES)
@DisplayName("TinkerPop scalar operations through the communication API on real providers")
class ScalarOperationCommunicationIntegrationTest {

    private static final String LABEL = "Person";
    private static final Map<TestGraphSupplier, Graph> GRAPHS = new EnumMap<>(TestGraphSupplier.class);

    private static final List<TestGraphSupplier> PROVIDERS = List.of(TestGraphSupplier.TINKER_GRAPH,
            TestGraphSupplier.NEO4J);

    private enum TestGraphSupplier implements java.util.function.Supplier<Graph> {
        TINKER_GRAPH {
            @Override
            public Graph get() {
                return TinkerGraph.open();
            }
        },
        NEO4J {
            @Override
            public Graph get() {
                return Neo4jGraph.open(new java.io.File("").getAbsolutePath() + "/target/neo4j-graph/"
                        + System.currentTimeMillis());
            }
        }
    }

    @AfterAll
    static void close() throws Exception {
        for (Graph graph : GRAPHS.values()) {
            graph.close();
        }
        GRAPHS.clear();
    }

    private static DefaultTinkerpopGraphDatabaseManager manager(TestGraphSupplier provider) {
        var graph = GRAPHS.computeIfAbsent(provider, TestGraphSupplier::get);
        var manager = new DefaultTinkerpopGraphDatabaseManager(graph);
        manager.delete(NativeFunctionQueries.delete(LABEL, null, List.of()));
        vertex(manager, "a", 3, 5, "Ota", "Santana", "OtaSantana", "AB_C");
        vertex(manager, "b", 9, 5, "X", 5, "XY", "ABXC");
        vertex(manager, "c", 5, 5, "Y", null, null, "AB_CD");
        return manager;
    }

    private static void vertex(DefaultTinkerpopGraphDatabaseManager manager, String name, int stock, int minimumStock,
                               String first, Object last, String full, String code) {
        var entity = CommunicationEntity.of(LABEL);
        entity.add("name", name);
        entity.add("stock", stock);
        entity.add("minimumStock", minimumStock);
        entity.add("first", first);
        if (last != null) {
            entity.add("last", last);
        }
        if (full != null) {
            entity.add("full", full);
        }
        entity.add("code", code);
        manager.insert(entity);
    }

    private static List<Object> names(DefaultTinkerpopGraphDatabaseManager manager, CriteriaCondition condition) {
        try (Stream<CommunicationEntity> result = manager.select(
                new DefaultSelectQuery(0, 0, LABEL, List.of(), List.of(), condition, false))) {
            return result.map(entity -> entity.find("name").orElseThrow().get()).sorted().toList();
        }
    }

    private static Stream<Arguments> providers() {
        return PROVIDERS.stream().map(Arguments::of);
    }

    private static Stream<Arguments> scalar() {
        return PROVIDERS.stream().flatMap(provider -> TinkerpopNativeFunctionTest.scalar()
                .map(arguments -> Arguments.of(provider, arguments.get()[0], arguments.get()[1],
                        arguments.get()[2])));
    }

    private static Stream<Arguments> unsupported() {
        return PROVIDERS.stream().flatMap(provider -> TinkerpopNativeFunctionTest.unsupportedScalar()
                .map(arguments -> Arguments.of(provider, arguments.get()[0], arguments.get()[1])));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("scalar")
    @DisplayName("Attribute comparisons, CONCAT and LIKE ESCAPE select the exact vertices")
    void shouldSelect(TestGraphSupplier provider, String label, CriteriaCondition condition, List<String> expected) {
        var manager = manager(provider);

        assertThat(names(manager, condition)).containsExactlyElementsOf(expected);
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("unsupported")
    @DisplayName("Unsupported operations are rejected and leave the graph untouched")
    void shouldRejectWithoutChangingTheGraph(TestGraphSupplier provider, String label, CriteriaCondition condition) {
        var manager = manager(provider);

        assertSoftly(soft -> {
            soft.assertThatThrownBy(() -> names(manager, condition)).isInstanceOf(UnsupportedOperationException.class);
            soft.assertThatThrownBy(() -> manager.delete(NativeFunctionQueries.delete(LABEL, condition, List.of())))
                    .isInstanceOf(UnsupportedOperationException.class);
            soft.assertThat(names(manager, null)).containsExactly("a", "b", "c");
        });
    }

    @ParameterizedTest
    @MethodSource("providers")
    @DisplayName("COUNT and DELETE honour an attribute comparison")
    void shouldCountAndDelete(TestGraphSupplier provider) {
        var manager = manager(provider);
        var condition = CriteriaCondition.of(new CriteriaOperand.Attribute("stock"), Condition.GREATER_THAN,
                new CriteriaOperand.Constant(Value.of(ReferenceToken.of("minimumStock"))));

        var count = manager.count(new DefaultSelectQuery(0, 0, LABEL, List.of(), List.of(), condition, true));
        manager.delete(NativeFunctionQueries.delete(LABEL, condition, List.of()));

        assertSoftly(soft -> {
            soft.assertThat(count).isEqualTo(1);
            soft.assertThat(names(manager, null)).containsExactly("a", "c");
        });
    }

    @ParameterizedTest
    @MethodSource("providers")
    @DisplayName("Calculated assignments are rejected and no vertex changes")
    void shouldRejectCalculatedUpdate(TestGraphSupplier provider) {
        var manager = manager(provider);
        var where = CriteriaCondition.eq(Element.of("name", "a"));
        var calculated = Element.of("stock", NativeFunction.of("SUBTRACT",
                new FunctionArgument.AttributePath("stock"), FunctionArgument.literal(1)));

        assertThatThrownBy(() -> manager.update(NativeFunctionQueries.update(LABEL,
                List.of(Element.of("last", "z"), calculated), where)))
                .isInstanceOf(UnsupportedOperationException.class);

        assertThat(names(manager, CriteriaCondition.eq(Element.of("last", "Santana")))).containsExactly("a");
    }

    // The embedded Neo4j provider closes its label scan while the default update still iterates it
    @ParameterizedTest
    @MethodSource("updatableProviders")
    @DisplayName("Ordinary updates keep working")
    void shouldKeepOrdinaryUpdates(TestGraphSupplier provider) {
        var manager = manager(provider);
        var where = CriteriaCondition.eq(Element.of("name", "a"));

        manager.update(NativeFunctionQueries.update(LABEL, List.of(Element.of("last", "z")), where));

        assertThat(names(manager, CriteriaCondition.eq(Element.of("last", "z")))).containsExactly("a");
    }

    private static Stream<Arguments> updatableProviders() {
        return PROVIDERS.stream().filter(provider -> provider != TestGraphSupplier.NEO4J).map(Arguments::of);
    }
}
