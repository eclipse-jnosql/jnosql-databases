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
package org.eclipse.jnosql.databases.qdrant.communication;

import org.eclipse.jnosql.mapping.vector.VectorSelectQuery;
import org.eclipse.jnosql.mapping.vector.DenseVector;
import org.eclipse.jnosql.communication.semistructured.DefaultUpdateQuery;
import org.eclipse.jnosql.communication.ReferenceToken;
import io.qdrant.client.QdrantClient;
import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.Value;
import org.eclipse.jnosql.communication.function.FunctionArgument;
import org.eclipse.jnosql.communication.function.NativeFunction;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.CriteriaOperand;
import org.eclipse.jnosql.communication.semistructured.Element;
import org.eclipse.jnosql.communication.semistructured.NativeFunctionQueries;
import org.eclipse.jnosql.communication.semistructured.DefaultSelectQuery;
import org.eclipse.jnosql.communication.semistructured.SelectQuery;
import java.util.List;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

@DisplayName("Qdrant rejects native functions in metadata filters")
class QdrantNativeFunctionRejectionTest {

    private static FunctionArgument attr(String name) {
        return new FunctionArgument.AttributePath(name);
    }

    private static FunctionArgument number(int value) {
        return new FunctionArgument.ValueArgument(Value.of(value));
    }

    private static CriteriaOperand function(String name, FunctionArgument... arguments) {
        return new CriteriaOperand.Function(NativeFunction.of(name, arguments));
    }

    private static CriteriaOperand constant(Object value) {
        return new CriteriaOperand.Constant(Value.of(value));
    }

    private static CriteriaCondition condition(CriteriaOperand left, Object value) {
        return CriteriaCondition.of(left, Condition.EQUALS, constant(value));
    }

    private static void convert(CriteriaCondition condition) {
        QdrantFilterConverter.convert(Optional.of(condition));
    }

    static Stream<Arguments> unsupported() {
        var upper = condition(function("UPPER", attr("title")), "OTAVIO");
        var plain = CriteriaCondition.eq(Element.of("year", 1965));
        return Stream.of(
                Arguments.of("ABS", condition(function("ABS", attr("year")), 1)),
                Arguments.of("LENGTH", condition(function("LENGTH", attr("title")), 5)),
                Arguments.of("LOWER", condition(function("LOWER", attr("title")), "dune")),
                Arguments.of("UPPER", upper),
                Arguments.of("LEFT", condition(function("LEFT", attr("title"), number(3)), "Dun")),
                Arguments.of("RIGHT", condition(function("RIGHT", attr("title"), number(3)), "une")),
                Arguments.of("nested", condition(function("UPPER", FunctionArgument.class.cast(
                        new FunctionArgument.NativeArgument(NativeFunction.of("LEFT", attr("title"), number(3))))), "DUN")),
                Arguments.of("on the right", CriteriaCondition.of(new CriteriaOperand.Attribute("title"),
                        Condition.EQUALS, function("UPPER", attr("other")))),
                Arguments.of("unknown function", condition(function("SOUNDEX", attr("title")), "D500")),
                Arguments.of("inside AND", CriteriaCondition.and(plain, upper)),
                Arguments.of("inside OR", CriteriaCondition.or(plain, upper)),
                Arguments.of("inside NOT", CriteriaCondition.not(upper)));
    }

    @Nested
    @DisplayName("Given a native function predicate")
    class Unsupported {

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.qdrant.communication.QdrantNativeFunctionRejectionTest#unsupported")
        void shouldReject(String name, CriteriaCondition condition) {
            assertThatThrownBy(() -> convert(condition)).isInstanceOf(UnsupportedOperationException.class)
                    .hasMessageContaining("native functions");
        }

    @Test
    @DisplayName("Select, count and delete issue no request to the client")
    void shouldNotReachTheClient() {
        var client = mock(QdrantClient.class);
        var manager = new QdrantVectorManager(client, "library", new QdrantCollectionSettings(QdrantDistance.COSINE, null));
        var condition = condition(function("UPPER", attr("title")), "OTAVIO");

        assertSoftly(soft -> {
            soft.assertThatThrownBy(() -> manager.select(new DefaultSelectQuery(0, 0, "books", List.of(), List.of(),
                    condition, false))).isInstanceOf(UnsupportedOperationException.class);
            soft.assertThatThrownBy(() -> manager.count(new DefaultSelectQuery(0, 0, "books", List.of(), List.of(),
                    condition, true))).isInstanceOf(UnsupportedOperationException.class);
            soft.assertThatThrownBy(() -> manager.delete(NativeFunctionQueries.delete("books", condition, List.of())))
                    .isInstanceOf(UnsupportedOperationException.class);
        });
        org.mockito.Mockito.verifyNoInteractions(client);
    }
    }

    @Nested
    @DisplayName("Given ordinary metadata predicates")
    class Preserved {

        @Test
        @DisplayName("Plain predicates keep converting, including evaluated values")
        void shouldKeepPlainFilters() {
            var condition = CriteriaCondition.and(CriteriaCondition.eq(Element.of("year", 1965)),
                    CriteriaCondition.eq(Element.of("title", "DUN")));

            assertSoftly(soft -> soft.assertThat(QdrantFilterConverter.convert(Optional.of(condition))).isPresent());
        }
    }

    private static Element calculatedSet(String column, String name, FunctionArgument... arguments) {
        return Element.of(column, NativeFunction.of(name, arguments));
    }

    static Stream<Arguments> references() {
        var plain = CriteriaCondition.eq(Element.of("year", 1));
        var reference = CriteriaCondition.lt(Element.of("year", ReferenceToken.of("minimumYear")));
        return Stream.of(
                Arguments.of("EQUALS", CriteriaCondition.eq(Element.of("year", ReferenceToken.of("minimumYear")))),
                Arguments.of("LESSER_THAN", reference),
                Arguments.of("GREATER_EQUALS_THAN",
                        CriteriaCondition.gte(Element.of("year", ReferenceToken.of("minimumYear")))),
                Arguments.of("IN", CriteriaCondition.in(Element.of("year", List.of(ReferenceToken.of("a"))))),
                Arguments.of("BETWEEN", CriteriaCondition.between(Element.of("year",
                        List.of(ReferenceToken.of("low"), 10)))),
                Arguments.of("AND group", CriteriaCondition.and(plain, reference)),
                Arguments.of("OR group", CriteriaCondition.or(reference, plain)),
                Arguments.of("NOT", reference.negate()));
    }

    static Stream<Arguments> assignments() {
        var year = new FunctionArgument.AttributePath("year");
        var one = new FunctionArgument.ValueArgument(Value.of(1));
        return Stream.of(
                Arguments.of("subtraction", List.of(calculatedSet("year", "SUBTRACT", year, one))),
                Arguments.of("addition", List.of(calculatedSet("year", "ADD", year, one))),
                Arguments.of("existing function", List.of(calculatedSet("title", "UPPER",
                        new FunctionArgument.AttributePath("title")))),
                Arguments.of("concatenation", List.of(calculatedSet("title", "CONCAT",
                        new FunctionArgument.AttributePath("title"), new FunctionArgument.ValueArgument(Value.of("x"))))),
                Arguments.of("attribute reference", List.of(Element.of("a", ReferenceToken.of("b")))),
                Arguments.of("reference inside a collection", List.of(Element.of("tags", List.of(ReferenceToken.of("b"))))),
                Arguments.of("ordinary next to calculated", List.of(Element.of("flag", true),
                        calculatedSet("year", "ADD", year, one))));
    }

    @Nested
    @DisplayName("Given scalar operations")
    class ScalarOperations {

        private final QdrantClient client = mock(QdrantClient.class);
        private final QdrantVectorManager manager = new QdrantVectorManager(client, "library",
                new QdrantCollectionSettings(QdrantDistance.COSINE, null));

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.qdrant.communication.QdrantNativeFunctionRejectionTest#references")
        @DisplayName("An attribute comparison is rejected by the filter converter")
        void shouldRejectInFilter(String name, CriteriaCondition condition) {
            assertSoftly(soft -> soft.assertThatThrownBy(() -> QdrantFilterConverter.convert(Optional.of(condition)))
                    .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("Attribute references"));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.qdrant.communication.QdrantNativeFunctionRejectionTest#references")
        @DisplayName("A rejected predicate never becomes an unfiltered vector search and reaches no client")
        void shouldNotSearchWithoutFilter(String name, CriteriaCondition condition) {
            var search = mock(VectorSelectQuery.class);
            when(search.name()).thenReturn("books");
            when(search.vector()).thenReturn(DenseVector.of(new float[]{1f, 0f}));
            when(search.limit()).thenReturn(5L);
            when(search.condition()).thenReturn(Optional.of(condition));
            var select = new DefaultSelectQuery(0, 0, "books", List.of(), List.of(), condition, false);
            var count = new DefaultSelectQuery(0, 0, "books", List.of(), List.of(), condition, true);

            assertSoftly(soft -> {
                soft.assertThatThrownBy(() -> manager.search(search)).isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.select(select)).isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.count(count)).isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.delete(new DefaultDeleteQuery("books", condition, List.of())))
                        .isInstanceOf(UnsupportedOperationException.class);
            });
            verifyNoInteractions(client);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.qdrant.communication.QdrantNativeFunctionRejectionTest#assignments")
        @DisplayName("A calculated assignment is rejected before any client request")
        void shouldRejectAssignments(String name, List<Element> sets) {
            var query = new DefaultUpdateQuery("books", sets, CriteriaCondition.eq(Element.of("id", 1)));

            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.update(query))
                    .isInstanceOf(UnsupportedOperationException.class));
            verifyNoInteractions(client);
        }

    }
}
