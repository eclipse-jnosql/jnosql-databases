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
import org.eclipse.jnosql.communication.semistructured.CommunicationEntity;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.CriteriaOperand;
import org.eclipse.jnosql.communication.semistructured.DefaultSelectQuery;
import org.eclipse.jnosql.communication.semistructured.NativeFunctionQueries;
import org.eclipse.jnosql.communication.semistructured.Element;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.eclipse.jnosql.communication.driver.IntegrationTest.MATCHES;
import static org.eclipse.jnosql.communication.driver.IntegrationTest.NAMED;

@EnabledIfSystemProperty(named = NAMED, matches = MATCHES)
@DisplayName("QuestDB scalar operations through the communication API")
class ScalarOperationCommunicationIntegrationTest {

    private static final String PRODUCTS = "scalar_operation_product";
    private static final String MUTATIONS = "scalar_operation_mutation";

    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

    private static QuestDBTimeSeriesManager manager;

    @BeforeAll
    static void setUp() {
        manager = QuestDBDatabase.INSTANCE.manager();
        manager.insert(List.of(
                product(PRODUCTS, 1, "Otavio", "Santana", "ABC_1", 10, 120, 5, 10, 1000, 850),
                product(PRODUCTS, 2, "Ana", "Silva", "ABCD1", 10, 100, 10, 10, 500, 450),
                product(PRODUCTS, 3, "", "Ota", "ABC%1", 20, 60, 15, 10, 100, 300),
                product(PRODUCTS, 4, "José", "Ünal", "ABC!1", 1, 5, 0, 0, 0, 0),
                sparse()));
        manager.insert(List.of(
                product(MUTATIONS, 1, "Otavio", "Santana", "A", 10, 120, 5, 10, 1000, 850),
                product(MUTATIONS, 2, "Ana", "Silva", "B", 10, 100, 10, 10, 500, 450)));
        await(PRODUCTS, 5);
        await(MUTATIONS, 2);
    }

    private static void await(String table, long expected) {
        awaitEquals(() -> manager.count(table), expected);
    }

    private static void awaitEquals(Supplier<Object> actual, Object expected) {
        long deadline = System.currentTimeMillis() + 30_000L;
        while (!expected.equals(actual.get())) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("Timed out waiting for " + expected + " but was " + actual.get());
            }
            LockSupport.parkNanos(20_000_000L);
        }
    }

    private static CommunicationEntity sparse() {
        var entity = CommunicationEntity.of(PRODUCTS);
        entity.add("_id", BASE.plusSeconds(5));
        entity.add("lastName", "Sparse");
        entity.add("code", "XYZ");
        return entity;
    }

    private static CommunicationEntity product(String table, int id, String firstName, String lastName, String code,
                                               long price, long quantity, long stock, long minimumStock, long income,
                                               long expenses) {
        var entity = CommunicationEntity.of(table);
        entity.add("_id", BASE.plusSeconds(id));
        entity.add("firstName", firstName);
        entity.add("lastName", lastName);
        entity.add("code", code);
        entity.add("price", price);
        entity.add("quantity", quantity);
        entity.add("stock", stock);
        entity.add("minimumStock", minimumStock);
        entity.add("income", income);
        entity.add("expenses", expenses);
        return entity;
    }

    private static FunctionArgument attribute(String name) {
        return new FunctionArgument.AttributePath(name);
    }

    private static FunctionArgument nested(String name, FunctionArgument... arguments) {
        return new FunctionArgument.NativeArgument(NativeFunction.of(name, arguments));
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

    private static CriteriaCondition like(String pattern, String escape) {
        return compare(function("LIKE", attribute("code"), FunctionArgument.literal(pattern),
                FunctionArgument.literal(escape)), Condition.EQUALS, constant(true));
    }

    private static Set<Integer> products(CriteriaCondition condition) {
        var query = new DefaultSelectQuery(0, 0, PRODUCTS, List.of(), List.of(), condition, false);
        try (Stream<CommunicationEntity> result = manager.select(query)) {
            return result.map(e -> (int) Duration.between(BASE, e.find("_id", Instant.class).orElseThrow())
                    .getSeconds()).collect(Collectors.toSet());
        }
    }

    private static Set<Integer> ids(Integer... ids) {
        return Set.of(ids);
    }

    @Nested
    @DisplayName("Given attribute comparisons")
    class AttributeComparisons {

        static Stream<Arguments> comparisons() {
            var reference = ReferenceToken.of("minimumStock");
            return Stream.of(
                    Arguments.of("stock < minimumStock", CriteriaCondition.lt(Element.of("stock", reference)),
                            ids(1)),
                    Arguments.of("stock <= minimumStock", CriteriaCondition.lte(Element.of("stock", reference)),
                            ids(1, 2, 4)),
                    Arguments.of("stock = minimumStock", CriteriaCondition.eq(Element.of("stock", reference)),
                            ids(2, 4)),
                    Arguments.of("stock > minimumStock", CriteriaCondition.gt(Element.of("stock", reference)),
                            ids(3)),
                    Arguments.of("stock >= minimumStock", CriteriaCondition.gte(Element.of("stock", reference)),
                            ids(2, 3, 4)));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("comparisons")
        void shouldCompareAttributes(String label, CriteriaCondition condition, Set<Integer> expected) {
            assertThat(products(condition)).isEqualTo(expected);
        }

        @Test
        @DisplayName("A string equal to an attribute name is a literal, not a reference")
        void shouldKeepLiteralApart() {
            var literal = CriteriaCondition.eq(Element.of("code", "minimumStock"));
            var reference = CriteriaCondition.eq(Element.of("code", ReferenceToken.of("code")));

            assertSoftly(soft -> {
                soft.assertThat(products(literal)).isEmpty();
                soft.assertThat(products(reference)).isEqualTo(ids(1, 2, 3, 4, 5));
            });
        }

        @Test
        @DisplayName("A missing attribute does not satisfy an attribute comparison")
        void shouldNotMatchMissingAttributes() {
            assertThat(products(CriteriaCondition.eq(Element.of("stock", ReferenceToken.of("minimumStock")))))
                    .doesNotContain(5);
        }
    }

    @Nested
    @DisplayName("Given arithmetic")
    class Arithmetic {

        static Stream<Arguments> expressions() {
            return Stream.of(
                    Arguments.of("price * quantity > 1000",
                            compare(function("MULTIPLY", attribute("price"), attribute("quantity")),
                                    Condition.GREATER_THAN, constant(1000)), ids(1, 3)),
                    Arguments.of("price * quantity = 1000",
                            compare(function("MULTIPLY", attribute("price"), attribute("quantity")),
                                    Condition.EQUALS, constant(1000)), ids(2)),
                    Arguments.of("stock + minimumStock = 15",
                            compare(function("ADD", attribute("stock"), attribute("minimumStock")),
                                    Condition.EQUALS, constant(15)), ids(1)),
                    Arguments.of("stock - minimumStock < 0",
                            compare(function("SUBTRACT", attribute("stock"), attribute("minimumStock")),
                                    Condition.LESSER_THAN, constant(0)), ids(1)),
                    Arguments.of("quantity / 10.0 = 12",
                            compare(function("DIVIDE", attribute("quantity"), FunctionArgument.literal(10.0)),
                                    Condition.EQUALS, constant(12)), ids(1)),
                    Arguments.of("-stock = -5",
                            compare(function("NEGATE", attribute("stock")), Condition.EQUALS, constant(-5)),
                            ids(1)),
                    Arguments.of("+stock = 5",
                            compare(function("POSITIVE", attribute("stock")), Condition.EQUALS, constant(5)),
                            ids(1)),
                    Arguments.of("ABS(income - expenses) > 100",
                            compare(function("ABS", nested("SUBTRACT", attribute("income"),
                                    attribute("expenses"))), Condition.GREATER_THAN, constant(100)), ids(1, 3)),
                    Arguments.of("(price + 2) * quantity > 1000",
                            compare(function("MULTIPLY", nested("ADD", attribute("price"),
                                    FunctionArgument.literal(2)), attribute("quantity")),
                                    Condition.GREATER_THAN, constant(1000)), ids(1, 2, 3)),
                    Arguments.of("price * 3 = 30 with bound value",
                            compare(function("MULTIPLY", attribute("price"),
                                    new FunctionArgument.ValueArgument(Value.of(3))), Condition.EQUALS,
                                    constant(30)), ids(1, 2)));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("expressions")
        void shouldFilterByArithmetic(String label, CriteriaCondition condition, Set<Integer> expected) {
            assertThat(products(condition)).isEqualTo(expected);
        }

        @Test
        @DisplayName("Missing operands propagate null and never match")
        void shouldPropagateNull() {
            var plusOne = compare(function("ADD", attribute("price"), FunctionArgument.literal(1)),
                    Condition.GREATER_EQUALS_THAN, constant(0));

            assertThat(products(plusOne)).isEqualTo(ids(1, 2, 3, 4));
        }

        @Test
        @DisplayName("Division keeps the decimal part")
        void shouldDivideAsDecimal() {
            var half = compare(function("DIVIDE", attribute("stock"), FunctionArgument.literal(2.0)),
                    Condition.EQUALS, constant(2.5));

            assertThat(products(half)).isEqualTo(ids(1));
        }

        @Test
        @DisplayName("Integer division is rejected because $divide does not truncate")
        void shouldRejectIntegerDivision() {
            var integer = compare(function("DIVIDE", attribute("stock"), FunctionArgument.literal(2)),
                    Condition.EQUALS, constant(2));

            assertThatThrownBy(() -> products(integer)).isInstanceOf(UnsupportedOperationException.class);
        }

        @Test
        @DisplayName("Decimal arithmetic uses double precision")
        void shouldUseDecimalPrecision() {
            var sum = compare(function("ADD", FunctionArgument.literal(0.5), attribute("stock")),
                    Condition.EQUALS, constant(5.5));

            assertThat(products(sum)).isEqualTo(ids(1));
        }

        @Test
        @DisplayName("Arithmetic combines with ordinary predicates and OR")
        void shouldKeepBooleanGrouping() {
            var big = compare(function("MULTIPLY", attribute("price"), attribute("quantity")),
                    Condition.GREATER_THAN, constant(1000));
            var ordinary = CriteriaCondition.eq(Element.of("lastName", "Silva"));

            assertSoftly(soft -> {
                soft.assertThat(products(big.and(ordinary))).isEmpty();
                soft.assertThat(products(big.or(ordinary))).isEqualTo(ids(1, 2, 3));
                soft.assertThat(products(big.negate())).isEqualTo(ids(2, 4));
            });
        }
    }

    @Nested
    @DisplayName("Given concatenation")
    class Concatenation {

        static Stream<Arguments> expressions() {
            var full = function("CONCAT", nested("CONCAT", attribute("firstName"), FunctionArgument.literal(" ")),
                    attribute("lastName"));
            return Stream.of(
                    Arguments.of("firstName || ' ' || lastName = 'Otavio Santana'",
                            compare(full, Condition.EQUALS, constant("Otavio Santana")), ids(1)),
                    Arguments.of("empty first name keeps the separator",
                            compare(full, Condition.EQUALS, constant(" Ota")), ids(3)),
                    Arguments.of("Unicode operands",
                            compare(full, Condition.EQUALS, constant("José Ünal")), ids(4)),
                    Arguments.of("null operand yields null",
                            compare(full, Condition.EQUALS, constant(" Sparse")), Set.<Integer>of()));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("expressions")
        void shouldConcatenate(String label, CriteriaCondition condition, Set<Integer> expected) {
            assertThat(products(condition)).isEqualTo(expected);
        }

        @Test
        @DisplayName("Concatenation of two attributes")
        void shouldConcatenateAttributes() {
            var condition = compare(function("CONCAT", attribute("firstName"), attribute("lastName")),
                    Condition.EQUALS, constant("AnaSilva"));

            assertThat(products(condition)).isEqualTo(ids(2));
        }
    }

    @Nested
    @DisplayName("Given LIKE ESCAPE")
    class LikeEscape {

        @Test
        @DisplayName("LIKE ESCAPE is rejected because QuestDB documents no escape clause")
        void shouldRejectLikeEscape() {
            assertThatThrownBy(() -> products(like("ABC!_%", "!"))).isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Nested
    @DisplayName("Given query operations")
    class QueryOperations {

        @Test
        @DisplayName("COUNT with arithmetic counts only matching points")
        void shouldCount() {
            var big = compare(function("MULTIPLY", attribute("price"), attribute("quantity")),
                    Condition.GREATER_THAN, constant(1000));

            var count = manager.count(new DefaultSelectQuery(0, 0, PRODUCTS, List.of(), List.of(), big, true));

            assertThat(count).isEqualTo(2);
        }

        @Test
        @DisplayName("Arithmetic combines with a temporal predicate")
        void shouldCombineWithTemporalPredicate() {
            var big = compare(function("MULTIPLY", attribute("price"), attribute("quantity")),
                    Condition.GREATER_THAN, constant(1000));
            var since = CriteriaCondition.gte(Element.of("_id", BASE.plusSeconds(2)));

            assertThat(products(big.and(since))).isEqualTo(ids(3));
        }

        @Test
        @DisplayName("Attribute comparison honours ordering and limit")
        void shouldKeepOrderingAndLimit() {
            var condition = CriteriaCondition.lte(Element.of("stock", ReferenceToken.of("minimumStock")));
            var query = new DefaultSelectQuery(2, 0, PRODUCTS, List.of(), List.of(Sort.desc("_id")), condition,
                    false);

            try (Stream<CommunicationEntity> result = manager.select(query)) {
                assertThat(result.map(e -> (int) Duration.between(BASE, e.find("_id", Instant.class)
                        .orElseThrow()).getSeconds()).toList()).containsExactly(4, 2);
            }
        }

        @Test
        @DisplayName("Calculated assignments update only the matching row")
        void shouldApplyCalculatedUpdate() {
            var set = List.of(Element.of("stock", NativeFunction.of("SUBTRACT", attribute("stock"), FunctionArgument.literal(1))),
                    Element.of("price", ReferenceToken.of("minimumStock")));
            var where = NativeFunctionQueries.update(MUTATIONS, set, CriteriaCondition.eq(
                    Element.of("lastName", "Santana")));

            manager.update(where);

            awaitEquals(() -> mutated().get(1), List.of(4L, 10L, "Otavio"));
            assertThat(mutated().get(2)).isEqualTo(List.of(10L, 10L, "Ana"));
        }

        private Map<Integer, List<Object>> mutated() {
            try (Stream<CommunicationEntity> result = manager.select(new DefaultSelectQuery(0, 0, MUTATIONS,
                    List.of(), List.of(), null, false))) {
                return result.collect(Collectors.toMap(
                        e -> (int) Duration.between(BASE, e.find("_id", Instant.class).orElseThrow()).getSeconds(),
                        e -> List.of(e.find("stock", Long.class).orElse(-1L), e.find("price", Long.class).orElse(-1L),
                                e.find("firstName", String.class).orElse(""))));
            }
        }
    }
}
