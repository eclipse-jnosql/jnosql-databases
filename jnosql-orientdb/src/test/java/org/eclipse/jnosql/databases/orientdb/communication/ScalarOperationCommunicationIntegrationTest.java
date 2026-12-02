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
package org.eclipse.jnosql.databases.orientdb.communication;

import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.Value;
import org.eclipse.jnosql.communication.function.FunctionArgument;
import org.eclipse.jnosql.communication.function.NativeFunction;
import org.eclipse.jnosql.communication.semistructured.CommunicationEntity;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.CriteriaOperand;
import org.eclipse.jnosql.communication.semistructured.DatabaseManager;
import org.eclipse.jnosql.communication.semistructured.DefaultDeleteQuery;
import org.eclipse.jnosql.communication.semistructured.DefaultSelectQuery;
import org.eclipse.jnosql.communication.semistructured.DefaultUpdateQuery;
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

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.eclipse.jnosql.communication.driver.IntegrationTest.MATCHES;
import static org.eclipse.jnosql.communication.driver.IntegrationTest.NAMED;

@EnabledIfSystemProperty(named = NAMED, matches = MATCHES)
@DisplayName("OrientDB scalar operations through the communication API")
class ScalarOperationCommunicationIntegrationTest {

    private static final String PRODUCTS = "ScalarOperationProduct";
    private static final String ID = "pid";

    private static DatabaseManager manager;

    @BeforeAll
    static void setUp() {
        manager = DocumentDatabase.INSTANCE.get(Database.DATABASE);
        var seed = CommunicationEntity.of(PRODUCTS);
        seed.add(ID, 0);
        manager.insert(seed);
    }

    @BeforeEach
    void insertDataset() {
        manager.delete(new DefaultDeleteQuery(PRODUCTS, null, List.of()));
        product(1, "Otavio", "Santana", "ABC_1", 10, 120, 5, 10, 1000, 850);
        product(2, "Ana", "Silva", "ABCD1", 10, 100, 10, 10, 500, 450);
        product(3, "", "Ota", "ABC%1", 20, 60, 15, 10, 100, 300);
        product(4, "José", "Ünal", "ABC!1", 1, 5, 0, 0, 0, 0);
        var sparse = CommunicationEntity.of(PRODUCTS);
        sparse.add(ID, 5);
        sparse.add("lastName", "Sparse");
        sparse.add("code", "XYZ");
        manager.insert(sparse);
    }

    private static void product(int id, String firstName, String lastName, String code, int price, int quantity,
                                int stock, int minimumStock, int income, int expenses) {
        var entity = CommunicationEntity.of(PRODUCTS);
        entity.add(ID, id);
        entity.add("firstName", firstName);
        entity.add("lastName", lastName);
        entity.add("code", code);
        entity.add("price", price);
        entity.add("quantity", quantity);
        entity.add("stock", stock);
        entity.add("minimumStock", minimumStock);
        entity.add("income", income);
        entity.add("expenses", expenses);
        manager.insert(entity);
    }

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

    private static CriteriaCondition like(String pattern, String escape) {
        return compare(function("LIKE", attribute("code"), FunctionArgument.literal(pattern),
                FunctionArgument.literal(escape)), Condition.EQUALS, constant(true));
    }

    private static Set<Integer> products(CriteriaCondition condition) {
        var query = new DefaultSelectQuery(0, 0, PRODUCTS, List.of(), List.of(), condition, false);
        try (Stream<CommunicationEntity> result = manager.select(query)) {
            return result.map(e -> e.find(ID).orElseThrow().get(Integer.class)).collect(Collectors.toSet());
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
        @DisplayName("A missing attribute never satisfies an attribute comparison")
        void shouldNotMatchMissingAttributes() {
            assertThat(products(CriteriaCondition.lte(Element.of("stock", ReferenceToken.of("minimumStock")))))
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
                    Arguments.of("price * quantity = 1200",
                            compare(function("MULTIPLY", attribute("price"), attribute("quantity")),
                                    Condition.EQUALS, constant(1200)), ids(1, 3)),
                    Arguments.of("price * 2 < 3",
                            compare(function("MULTIPLY", attribute("price"), FunctionArgument.literal(2)),
                                    Condition.LESSER_THAN, constant(3)), ids(4)),
                    Arguments.of("quantity / 10.0 >= 12",
                            compare(function("DIVIDE", attribute("quantity"), FunctionArgument.literal(10.0)),
                                    Condition.GREATER_EQUALS_THAN, constant(12)), ids(1)),
                    Arguments.of("quantity / 10.0 = 0.5",
                            compare(function("DIVIDE", attribute("quantity"), FunctionArgument.literal(10.0)),
                                    Condition.EQUALS, constant(0.5)), ids(4)),
                    Arguments.of("-price < -10",
                            compare(function("NEGATE", attribute("price")), Condition.LESSER_THAN, constant(-10)),
                            ids(3)),
                    Arguments.of("+price = 10",
                            compare(function("POSITIVE", attribute("price")), Condition.EQUALS, constant(10)),
                            ids(1, 2)),
                    Arguments.of("ABS(-price) = 20",
                            compare(function("ABS", new FunctionArgument.NativeArgument(
                                    NativeFunction.of("NEGATE", attribute("price")))), Condition.EQUALS,
                                    constant(20)), ids(3)));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("expressions")
        void shouldFilterByArithmetic(String label, CriteriaCondition condition, Set<Integer> expected) {
            assertThat(products(condition)).isEqualTo(expected);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("rejected")
        @DisplayName("Operations that OrientDB cannot evaluate faithfully are rejected")
        void shouldRejectUnsupportedArithmetic(String label, CriteriaCondition condition) {
            assertThatThrownBy(() -> products(condition)).isInstanceOf(UnsupportedOperationException.class);
        }

        static Stream<Arguments> rejected() {
            return Stream.of(
                    Arguments.of("ADD", compare(function("ADD", attribute("price"), attribute("quantity")),
                            Condition.GREATER_THAN, constant(1))),
                    Arguments.of("SUBTRACT", compare(function("SUBTRACT", attribute("price"), attribute("quantity")),
                            Condition.GREATER_THAN, constant(1))),
                    Arguments.of("CONCAT", compare(function("CONCAT", attribute("firstName"), attribute("lastName")),
                            Condition.EQUALS, constant("x"))),
                    Arguments.of("integer DIVIDE", compare(function("DIVIDE", attribute("stock"),
                            FunctionArgument.literal(2)), Condition.EQUALS, constant(2))));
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
            });
        }
    }

    @Nested
    @DisplayName("Given LIKE ESCAPE")
    class LikeEscape {

        static Stream<Arguments> patterns() {
            return Stream.of(
                    Arguments.of("ABC!_%", "!", ids(1)),
                    Arguments.of("ABC!%%", "!", ids(3)),
                    Arguments.of("ABC!!%", "!", ids(4)),
                    Arguments.of("ABC_1", "!", ids(1, 2, 3, 4)),
                    Arguments.of("ABC%", "!", ids(1, 2, 3, 4)),
                    Arguments.of("ABC!_1", "!", ids(1)),
                    Arguments.of("abc!_%", "!", Set.<Integer>of()),
                    Arguments.of("ABC#_%", "#", ids(1)));
        }

        @ParameterizedTest(name = "{0} ESCAPE {1}")
        @MethodSource("patterns")
        void shouldMatch(String pattern, String escape, Set<Integer> expected) {
            assertThat(products(like(pattern, escape))).isEqualTo(expected);
        }

        @Test
        @DisplayName("NOT LIKE excludes the matching records")
        void shouldNegate() {
            assertThat(products(like("ABC!_%", "!").negate())).doesNotContain(1);
        }
    }

    @Nested
    @DisplayName("Given mutations")
    class Mutations {

        @Test
        @DisplayName("DELETE with arithmetic removes only matching records")
        void shouldDeleteByArithmetic() {
            var condition = compare(function("MULTIPLY", attribute("price"), attribute("quantity")),
                    Condition.GREATER_THAN, constant(1000));

            manager.delete(new DefaultDeleteQuery(PRODUCTS, condition, List.of()));

            assertThat(products(null)).isEqualTo(ids(2, 4, 5));
        }

        @Test
        @DisplayName("DELETE with an attribute comparison removes only matching records")
        void shouldDeleteByAttributeComparison() {
            manager.delete(new DefaultDeleteQuery(PRODUCTS,
                    CriteriaCondition.gt(Element.of("stock", ReferenceToken.of("minimumStock"))), List.of()));

            assertThat(products(null)).isEqualTo(ids(1, 2, 4, 5));
        }

        @Test
        @DisplayName("COUNT with LIKE ESCAPE counts matching records")
        void shouldCount() {
            var query = new DefaultSelectQuery(0, 0, PRODUCTS, List.of(), List.of(), like("ABC!_%", "!"), true);

            assertThat(manager.count(query)).isEqualTo(1);
        }

        @Test
        @DisplayName("Calculated assignments are rejected and nothing is written")
        void shouldRejectCalculatedUpdate() {
            var set = Element.of("stock", ReferenceToken.of("minimumStock"));
            var where = CriteriaCondition.eq(Element.of(ID, 1));

            assertThatThrownBy(() -> manager.update(new DefaultUpdateQuery(PRODUCTS, List.of(set), where)))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThat(products(CriteriaCondition.eq(Element.of("stock", 5)))).isEqualTo(ids(1));
        }

        @Test
        @DisplayName("An unsupported DELETE predicate never deletes records")
        void shouldRejectUnsupportedDelete() {
            var condition = compare(function("ADD", attribute("price"), attribute("quantity")),
                    Condition.GREATER_THAN, constant(1));

            assertThatThrownBy(() -> manager.delete(new DefaultDeleteQuery(PRODUCTS, condition, List.of())))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThat(products(null)).isEqualTo(ids(1, 2, 3, 4, 5));
        }
    }
}
