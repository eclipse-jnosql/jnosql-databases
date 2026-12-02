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
package org.eclipse.jnosql.databases.cassandra.communication;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.Value;
import org.eclipse.jnosql.communication.function.FunctionArgument;
import org.eclipse.jnosql.communication.function.NativeFunction;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.CriteriaOperand;
import org.eclipse.jnosql.communication.semistructured.NativeFunctionQueries;
import org.eclipse.jnosql.communication.semistructured.DefaultSelectQuery;
import org.eclipse.jnosql.communication.semistructured.Element;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("Cassandra rejects native functions without issuing a CQL statement")
class CassandraNativeFunctionRejectionTest {

    private CqlSession session;
    private DefaultCassandraColumnManager manager;

    @BeforeEach
    void setUp() {
        session = mock(CqlSession.class);
        manager = new DefaultCassandraColumnManager(session, "library");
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
        @MethodSource("org.eclipse.jnosql.databases.cassandra.communication.CassandraNativeFunctionRejectionTest#conditions")
        void shouldRejectSelect(String name, CriteriaCondition condition) {
            var query = new DefaultSelectQuery(0, 0, "people", List.of(), List.of(), condition, false);

            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.select(query))
                    .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("Native functions"));
            verifyNoInteractions(session);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.cassandra.communication.CassandraNativeFunctionRejectionTest#conditions")
        void shouldRejectCount(String name, CriteriaCondition condition) {
            var query = new DefaultSelectQuery(0, 0, "people", List.of(), List.of(), condition, true);

            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.count(query))
                    .isInstanceOf(UnsupportedOperationException.class));
            verifyNoInteractions(session);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.cassandra.communication.CassandraNativeFunctionRejectionTest#conditions")
        @DisplayName("A rejected delete never becomes an unrestricted mutation")
        void shouldRejectDelete(String name, CriteriaCondition condition) {
            var query = NativeFunctionQueries.delete("people", condition, List.of());

            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.delete(query))
                    .isInstanceOf(UnsupportedOperationException.class));
            verifyNoInteractions(session);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.cassandra.communication.CassandraNativeFunctionRejectionTest#conditions")
        @DisplayName("A rejected update never becomes an unrestricted mutation")
        void shouldRejectUpdate(String name, CriteriaCondition condition) {
            var query = NativeFunctionQueries.update("people", List.of(Element.of("flag", true)), condition);

            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.update(query))
                    .isInstanceOf(UnsupportedOperationException.class));
            verifyNoInteractions(session);
        }
    }

    @Nested
    @DisplayName("Given an ordinary predicate whose value came from an evaluable function")
    class Ordinary {

        @Test
        @DisplayName("The evaluated value is sent as an ordinary CQL literal")
        void shouldKeepOrdinaryQueries() {
            var resultSet = mock(ResultSet.class);
            when(resultSet.iterator()).thenReturn(java.util.Collections.emptyIterator());
            when(session.execute(any(SimpleStatement.class))).thenReturn(resultSet);
            var query = new DefaultSelectQuery(0, 0, "people", List.of(), List.of(),
                    CriteriaCondition.eq(Element.of("name", "OTAVIO")), false);

            manager.select(query).toList();

            var captor = ArgumentCaptor.forClass(SimpleStatement.class);
            verify(session).execute(captor.capture());
            assertSoftly(soft -> soft.assertThat(captor.getValue().getQuery())
                    .isEqualTo("SELECT * FROM library.people WHERE name='OTAVIO'"));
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
        var plain = CriteriaCondition.eq(Element.of("age", 1));
        var reference = CriteriaCondition.lt(Element.of("stock", ReferenceToken.of("minimumStock")));
        return Stream.of(
                Arguments.of("EQUALS", CriteriaCondition.eq(Element.of("stock", ReferenceToken.of("minimumStock")))),
                Arguments.of("LESSER_THAN", reference),
                Arguments.of("GREATER_EQUALS_THAN",
                        CriteriaCondition.gte(Element.of("stock", ReferenceToken.of("minimumStock")))),
                Arguments.of("AND group", CriteriaCondition.and(plain, reference)),
                Arguments.of("OR group", CriteriaCondition.or(reference, plain)),
                Arguments.of("NOT", reference.negate()));
    }

    static Stream<Arguments> assignments() {
        return Stream.of(
                Arguments.of("counter style increment", List.of(calculated("stock", "ADD", attribute("stock"), number(1)))),
                Arguments.of("subtraction", List.of(calculated("stock", "SUBTRACT", attribute("stock"), number(1)))),
                Arguments.of("multiplication", List.of(calculated("price", "MULTIPLY", attribute("price"), number(2)))),
                Arguments.of("existing function", List.of(calculated("name", "UPPER", attribute("name")))),
                Arguments.of("concatenation", List.of(calculated("name", "CONCAT", attribute("name"), number("x")))),
                Arguments.of("attribute reference", List.of(Element.of("a", ReferenceToken.of("b")))),
                Arguments.of("reference inside a collection",
                        List.of(Element.of("tags", List.of(ReferenceToken.of("b"))))),
                Arguments.of("ordinary assignment before a calculated one", List.of(Element.of("flag", true),
                        calculated("stock", "ADD", attribute("stock"), number(1)))),
                Arguments.of("calculated assignment before an ordinary one", List.of(
                        calculated("stock", "ADD", attribute("stock"), number(1)), Element.of("flag", true))));
    }

    @Nested
    @DisplayName("Given scalar operations")
    class ScalarOperations {

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.cassandra.communication.CassandraNativeFunctionRejectionTest#references")
        @DisplayName("An attribute comparison has no CQL equivalent and issues no statement")
        void shouldRejectReferences(String name, CriteriaCondition condition) {
            var select = new DefaultSelectQuery(0, 0, "people", List.of(), List.of(), condition, false);

            assertSoftly(soft -> {
                soft.assertThatThrownBy(() -> manager.select(select)).isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.count(select)).isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.delete(NativeFunctionQueries.delete("people", condition, List.of())))
                        .isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.update(NativeFunctionQueries.update("people",
                        List.of(Element.of("flag", true)), condition))).isInstanceOf(UnsupportedOperationException.class);
            });
            verifyNoInteractions(session);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.cassandra.communication.CassandraNativeFunctionRejectionTest#assignments")
        @DisplayName("A calculated assignment is rejected before any statement, so no assignment is applied")
        void shouldRejectAssignments(String name, List<Element> sets) {
            var query = NativeFunctionQueries.update("people", sets, CriteriaCondition.eq(Element.of("id", 1)));

            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.update(query))
                    .isInstanceOf(UnsupportedOperationException.class));
            verifyNoInteractions(session);
        }

        @Test
        @DisplayName("An ordinary update is still sent as one statement")
        void shouldKeepOrdinaryUpdate() {
            var result = mock(com.datastax.oss.driver.api.core.cql.ResultSet.class);
            when(result.all()).thenReturn(List.of());
            when(session.execute(any(SimpleStatement.class))).thenReturn(result);
            manager.update(NativeFunctionQueries.update("people", List.of(Element.of("flag", true)),
                    CriteriaCondition.eq(Element.of("id", 1))));

            var captor = ArgumentCaptor.forClass(SimpleStatement.class);
            verify(session, atLeastOnce()).execute(captor.capture());
            assertSoftly(soft -> soft.assertThat(captor.getAllValues().get(0).getQuery())
                    .isEqualTo("UPDATE library.people SET flag=true WHERE id=1"));
        }
    }
}
