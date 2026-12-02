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
package org.eclipse.jnosql.databases.hbase.communication;

import org.apache.hadoop.hbase.client.Connection;
import org.apache.hadoop.hbase.client.Get;
import org.apache.hadoop.hbase.client.Result;
import org.apache.hadoop.hbase.client.Table;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("HBase rejects native functions without a get, scan or mutation")
class HBaseNativeFunctionRejectionTest {

    private Table table;
    private HBaseColumnManager manager;

    @BeforeEach
    void setUp() {
        table = mock(Table.class);
        manager = new HBaseColumnManager(mock(Connection.class), table, "database");
    }

    private static CriteriaCondition function(String name, Object... extra) {
        var arguments = new ArrayList<FunctionArgument>();
        arguments.add(new FunctionArgument.AttributePath("name"));
        for (Object value : extra) {
            arguments.add(new FunctionArgument.ValueArgument(Value.of(value)));
        }
        return CriteriaCondition.of(new CriteriaOperand.Function(NativeFunction.of(name,
                arguments.toArray(FunctionArgument[]::new))), Condition.EQUALS,
                new CriteriaOperand.Constant(Value.of("x")));
    }

    private static CriteriaCondition nativeOnTheRight() {
        return CriteriaCondition.of(new CriteriaOperand.Attribute("name"), Condition.EQUALS,
                new CriteriaOperand.Function(NativeFunction.of("UPPER",
                        new FunctionArgument.AttributePath("other"))));
    }

    private static CriteriaCondition nested() {
        return CriteriaCondition.of(new CriteriaOperand.Function(NativeFunction.of("UPPER",
                new FunctionArgument.NativeArgument(NativeFunction.of("LEFT",
                        new FunctionArgument.AttributePath("name"), new FunctionArgument.ValueArgument(Value.of(3)))))),
                Condition.EQUALS, new CriteriaOperand.Constant(Value.of("OTA")));
    }

    static Stream<Arguments> conditions() {
        var plain = CriteriaCondition.eq(Element.of("age", 1));
        return Stream.of(
                Arguments.of("ABS", function("ABS")),
                Arguments.of("LENGTH", function("LENGTH")),
                Arguments.of("LOWER", function("LOWER")),
                Arguments.of("UPPER", function("UPPER")),
                Arguments.of("LEFT", function("LEFT", 3)),
                Arguments.of("RIGHT", function("RIGHT", 3)),
                Arguments.of("native on the right", nativeOnTheRight()),
                Arguments.of("nested", nested()),
                Arguments.of("AND group", CriteriaCondition.and(plain, function("UPPER"))),
                Arguments.of("OR group", CriteriaCondition.or(function("UPPER"), plain)),
                Arguments.of("NOT", function("UPPER").negate()),
                Arguments.of("deep group", CriteriaCondition.and(plain,
                        CriteriaCondition.or(plain, function("LOWER").negate()))));
    }

    @Nested
    @DisplayName("Given a native function predicate")
    class Rejected {

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.hbase.communication.HBaseNativeFunctionRejectionTest#conditions")
        void shouldRejectSelect(String name, CriteriaCondition condition) {
            var query = new DefaultSelectQuery(0, 0, "people", List.of(), List.of(), condition, false);

            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.select(query))
                    .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("Native functions"));
            verifyNoInteractions(table);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.hbase.communication.HBaseNativeFunctionRejectionTest#conditions")
        void shouldRejectDelete(String name, CriteriaCondition condition) {
            var query = NativeFunctionQueries.delete("people", condition, List.of());

            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.delete(query))
                    .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("Native functions"));
            verifyNoInteractions(table);
        }
    }

    @Nested
    @DisplayName("Given an ordinary row key predicate")
    class Ordinary {

        @Test
        @DisplayName("The evaluated value is used as an ordinary row key")
        @SuppressWarnings("unchecked")
        void shouldKeepRowKeyLookup() throws IOException {
            when(table.get(anyList())).thenReturn(new Result[0]);
            var query = new DefaultSelectQuery(0, 0, "people", List.of(), List.of(),
                    CriteriaCondition.eq(Element.of("_id", "OTAVIO")), false);

            manager.select(query).toList();

            ArgumentCaptor<List<Get>> captor = ArgumentCaptor.forClass(List.class);
            verify(table).get(captor.capture());
            assertSoftly(soft -> {
                soft.assertThat(captor.getValue()).hasSize(1);
                soft.assertThat(captor.getValue().get(0).getRow()).isEqualTo("OTAVIO".getBytes());
            });
        }
    }

    private static Element calculated(String column, String name, FunctionArgument... arguments) {
        return Element.of(column, NativeFunction.of(name, arguments));
    }

    private static FunctionArgument attribute(String name) {
        return new FunctionArgument.AttributePath(name);
    }

    private static FunctionArgument number(Object value) {
        return new FunctionArgument.ValueArgument(Value.of(value));
    }

    static Stream<Arguments> references() {
        var reference = CriteriaCondition.eq(Element.of("_id", ReferenceToken.of("other")));
        return Stream.of(
                Arguments.of("row key reference", reference),
                Arguments.of("AND group", CriteriaCondition.and(CriteriaCondition.eq(Element.of("_id", "a")), reference)),
                Arguments.of("OR group", CriteriaCondition.or(reference, CriteriaCondition.eq(Element.of("_id", "a")))),
                Arguments.of("NOT", reference.negate()));
    }

    static Stream<Arguments> assignments() {
        return Stream.of(
                Arguments.of("increment", List.of(calculated("stock", "ADD", attribute("stock"), number(1)))),
                Arguments.of("subtraction", List.of(calculated("stock", "SUBTRACT", attribute("stock"), number(1)))),
                Arguments.of("existing function", List.of(calculated("name", "UPPER", attribute("name")))),
                Arguments.of("attribute reference", List.of(Element.of("a", ReferenceToken.of("b")))),
                Arguments.of("reference inside a collection", List.of(Element.of("tags", List.of(ReferenceToken.of("b"))))),
                Arguments.of("ordinary assignment next to a calculated one", List.of(Element.of("flag", true),
                        calculated("stock", "ADD", attribute("stock"), number(1)))));
    }

    @Nested
    @DisplayName("Given scalar operations")
    class ScalarOperations {

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.hbase.communication.HBaseNativeFunctionRejectionTest#references")
        @DisplayName("An attribute comparison issues no get, scan or delete")
        void shouldRejectReferences(String name, CriteriaCondition condition) {
            assertSoftly(soft -> {
                soft.assertThatThrownBy(() -> manager.select(new DefaultSelectQuery(0, 0, "people", List.of(),
                        List.of(), condition, false))).isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.delete(new DefaultDeleteQuery("people", condition, List.of())))
                        .isInstanceOf(UnsupportedOperationException.class);
            });
            verifyNoInteractions(table);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.hbase.communication.HBaseNativeFunctionRejectionTest#assignments")
        @DisplayName("HBase increments are not arithmetic assignments, so a calculated update touches nothing")
        void shouldRejectAssignments(String name, List<Element> sets) {
            var query = new DefaultUpdateQuery("people", sets, CriteriaCondition.eq(Element.of("_id", "a")));

            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.update(query))
                    .isInstanceOf(UnsupportedOperationException.class));
            verifyNoInteractions(table);
        }
    }
}
