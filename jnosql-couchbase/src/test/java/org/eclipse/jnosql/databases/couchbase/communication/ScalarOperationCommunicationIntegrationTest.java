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
package org.eclipse.jnosql.databases.couchbase.communication;

import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.Value;
import org.eclipse.jnosql.communication.function.FunctionArgument;
import org.eclipse.jnosql.communication.function.NativeFunction;
import org.eclipse.jnosql.communication.semistructured.CommunicationEntity;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.CriteriaOperand;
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

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.awaitility.Awaitility.await;
import static org.eclipse.jnosql.communication.driver.IntegrationTest.MATCHES;
import static org.eclipse.jnosql.communication.driver.IntegrationTest.NAMED;

@EnabledIfSystemProperty(named = NAMED, matches = MATCHES)
@DisplayName("Couchbase scalar operations through the communication API")
class ScalarOperationCommunicationIntegrationTest {

    private static final String PRODUCTS = "scalar_operation_product";

    private static CouchbaseDocumentManager manager;

    @BeforeAll
    static void setUp() {
        var settings = Database.INSTANCE.getSettings();
        manager = Database.INSTANCE.getDocumentConfiguration().apply(settings).apply(CouchbaseUtil.BUCKET_NAME);
    }

    private static void awaitCount(long expected) {
        await().atMost(Duration.ofSeconds(30)).until(() -> manager.count(
                new DefaultSelectQuery(0, 0, PRODUCTS, List.of(), List.of(), null, true)) == expected);
    }

    @BeforeEach
    void insertDataset() {
        manager.delete(new DefaultDeleteQuery(PRODUCTS, null, List.of()));
        awaitCount(0);
        product(1, "Otavio", "Santana", "ABC_1", 10, 120, 5, 10, 1000, 850);
        product(2, "Ana", "Silva", "ABCD1", 10, 100, 10, 10, 500, 450);
        product(3, "", "Ota", "ABC%1", 20, 60, 15, 10, 100, 300);
        product(4, "José", "Ünal", "ABC!1", 1, 5, 0, 0, 0, 0);
        var sparse = CommunicationEntity.of(PRODUCTS);
        sparse.add("_id", "5");
        sparse.add("lastName", "Sparse");
        sparse.add("code", "XYZ");
        manager.insert(sparse);
        awaitCount(5);
    }

    private static void product(int id, String firstName, String lastName, String code, int price, int quantity,
                                int stock, int minimumStock, int income, int expenses) {
        var entity = CommunicationEntity.of(PRODUCTS);
        entity.add("_id", String.valueOf(id));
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

    private static Set<String> products(CriteriaCondition condition) {
        var query = new DefaultSelectQuery(0, 0, PRODUCTS, List.of(), List.of(), condition, false);
        try (Stream<CommunicationEntity> result = manager.select(query)) {
            return result.map(e -> e.find("_id").orElseThrow().get(String.class)).collect(Collectors.toSet());
        }
    }

    private static CommunicationEntity product(int id) {
        var query = new DefaultSelectQuery(0, 0, PRODUCTS, List.of(), List.of(),
                CriteriaCondition.eq(Element.of("_id", String.valueOf(id))), false);
        try (Stream<CommunicationEntity> result = manager.select(query)) {
            return result.findFirst().orElseThrow();
        }
    }

    private static Object value(int id, String name) {
        var found = product(id).find(name).map(Element::get).orElse(null);
        return found instanceof Number number ? number.doubleValue() : found;
    }

    private static Set<String> ids(Integer... ids) {
        return Stream.of(ids).map(String::valueOf).collect(Collectors.toSet());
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
        void shouldCompareAttributes(String label, CriteriaCondition condition, Set<String> expected) {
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
                    .doesNotContain("5");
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
        void shouldFilterByArithmetic(String label, CriteriaCondition condition, Set<String> expected) {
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
                // NOT over a missing operand is MISSING in SQL++, so the sparse record is not returned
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
                            compare(full, Condition.EQUALS, constant(" Sparse")), Set.<String>of()));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("expressions")
        void shouldConcatenate(String label, CriteriaCondition condition, Set<String> expected) {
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

        static Stream<Arguments> patterns() {
            return Stream.of(
                    Arguments.of("ABC!_%", "!", ids(1)),
                    Arguments.of("ABC!%%", "!", ids(3)),
                    Arguments.of("ABC!!%", "!", ids(4)),
                    Arguments.of("ABC_1", "!", ids(1, 2, 3, 4)),
                    Arguments.of("ABC%", "!", ids(1, 2, 3, 4)),
                    Arguments.of("A_C!_1", "!", ids(1)),
                    Arguments.of("XYZ", "!", ids(5)),
                    Arguments.of("abc%", "!", Set.<String>of()));
        }

        @ParameterizedTest(name = "code LIKE ''{0}'' ESCAPE ''{1}''")
        @MethodSource("patterns")
        void shouldMatchEscapedPatterns(String pattern, String escape, Set<String> expected) {
            assertThat(products(like(pattern, escape))).isEqualTo(expected);
        }

        @Test
        @DisplayName("A custom escape character works")
        void shouldUseCustomEscape() {
            assertThat(products(like("ABC#_%", "#"))).isEqualTo(ids(1));
        }

        @Test
        @DisplayName("Regular expression metacharacters are literal")
        void shouldTreatRegexAsLiteral() {
            assertThat(products(like("ABC.1", "!"))).isEmpty();
        }

        @Test
        @DisplayName("NOT LIKE excludes matches")
        void shouldNegate() {
            assertThat(products(like("ABC!_%", "!").negate())).isEqualTo(ids(2, 3, 4, 5));
        }
    }

    @Nested
    @DisplayName("Given mutations")
    class Mutations {

        private CriteriaCondition id(int id) {
            return CriteriaCondition.eq(Element.of("_id", String.valueOf(id)));
        }

        @Test
        @DisplayName("SET stock = stock - 1 changes only the selected record")
        void shouldDecrement() {
            var set = Element.of("stock", NativeFunction.of("SUBTRACT", attribute("stock"),
                    FunctionArgument.literal(1)));

            manager.update(new DefaultUpdateQuery(PRODUCTS, List.of(set), id(1)));

            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertSoftly(soft -> {
                soft.assertThat(value(1, "stock")).isEqualTo(4.0);
                soft.assertThat(value(1, "lastName")).isEqualTo("Santana");
                soft.assertThat(value(2, "stock")).isEqualTo(10.0);
                soft.assertThat(value(3, "stock")).isEqualTo(15.0);
            }));
        }

        @Test
        @DisplayName("SET name = UPPER(name) uses the stored value")
        void shouldUppercase() {
            var set = Element.of("lastName", NativeFunction.of("UPPER", attribute("lastName")));

            manager.update(new DefaultUpdateQuery(PRODUCTS, List.of(set), id(1)));

            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertSoftly(soft -> {
                soft.assertThat(value(1, "lastName")).isEqualTo("SANTANA");
                soft.assertThat(value(2, "lastName")).isEqualTo("Silva");
            }));
        }

        @Test
        @DisplayName("SET stock = minimumStock copies the attribute")
        void shouldCopyAttribute() {
            manager.update(new DefaultUpdateQuery(PRODUCTS,
                    List.of(Element.of("stock", ReferenceToken.of("minimumStock"))), id(1)));

            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertSoftly(soft -> {
                soft.assertThat(value(1, "stock")).isEqualTo(10.0);
                soft.assertThat(value(1, "minimumStock")).isEqualTo(10.0);
                soft.assertThat(value(3, "stock")).isEqualTo(15.0);
            }));
        }

        @Test
        @DisplayName("Calculated and ordinary assignments are applied together")
        void shouldMixAssignments() {
            var calculated = Element.of("stock", NativeFunction.of("MULTIPLY", attribute("stock"),
                    FunctionArgument.literal(2)));

            manager.update(new DefaultUpdateQuery(PRODUCTS, List.of(calculated, Element.of("flag", true)), id(2)));

            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertSoftly(soft -> {
                soft.assertThat(value(2, "stock")).isEqualTo(20.0);
                soft.assertThat(value(2, "flag")).isEqualTo(true);
                soft.assertThat(value(2, "code")).isEqualTo("ABCD1");
                soft.assertThat(value(1, "flag")).isNull();
            }));
        }

        @Test
        @DisplayName("A swap is rejected because SQL++ assignments run sequentially")
        void shouldRejectSwap() {
            var swap = List.of(Element.of("stock", ReferenceToken.of("minimumStock")),
                    Element.of("minimumStock", ReferenceToken.of("stock")));

            assertThatThrownBy(() -> manager.update(new DefaultUpdateQuery(PRODUCTS, swap, id(1))))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertSoftly(soft -> {
                soft.assertThat(value(1, "stock")).isEqualTo(5.0);
                soft.assertThat(value(1, "minimumStock")).isEqualTo(10.0);
            });
        }

        @Test
        @DisplayName("Calculated update with a native function predicate")
        void shouldUpdateByArithmeticPredicate() {
            var condition = compare(function("MULTIPLY", attribute("price"), attribute("quantity")),
                    Condition.GREATER_THAN, constant(1000));
            var set = Element.of("stock", NativeFunction.of("SUBTRACT", attribute("stock"),
                    FunctionArgument.literal(1)));

            manager.update(new DefaultUpdateQuery(PRODUCTS, List.of(set), condition));

            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertSoftly(soft -> {
                soft.assertThat(value(1, "stock")).isEqualTo(4.0);
                soft.assertThat(value(3, "stock")).isEqualTo(14.0);
                soft.assertThat(value(2, "stock")).isEqualTo(10.0);
            }));
        }

        @Test
        @DisplayName("No expression object is persisted as data")
        void shouldNotPersistExpressions() {
            var set = Element.of("stock", NativeFunction.of("SUBTRACT", attribute("stock"),
                    FunctionArgument.literal(1)));

            manager.update(new DefaultUpdateQuery(PRODUCTS,
                    List.of(set, Element.of("reserved", ReferenceToken.of("minimumStock"))), id(1)));

            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertSoftly(soft -> {
                soft.assertThat(value(1, "stock")).isInstanceOf(Double.class);
                soft.assertThat(value(1, "reserved")).isEqualTo(10.0);
            }));
        }

        @Test
        @DisplayName("An ordinary update keeps its behaviour")
        void shouldKeepOrdinaryUpdate() {
            manager.update(new DefaultUpdateQuery(PRODUCTS, List.of(Element.of("lastName", "Changed")), id(1)));

            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertSoftly(soft -> {
                soft.assertThat(value(1, "lastName")).isEqualTo("Changed");
                soft.assertThat(value(1, "stock")).isEqualTo(5.0);
            }));
        }

        @Test
        @DisplayName("DELETE with arithmetic removes only matching records")
        void shouldDeleteByArithmetic() {
            var condition = compare(function("SUBTRACT", attribute("stock"), attribute("minimumStock")),
                    Condition.LESSER_THAN, constant(0));

            var deleted = manager.deleteAndCount(new DefaultDeleteQuery(PRODUCTS, condition, List.of()));

            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertSoftly(soft -> {
                soft.assertThat(deleted).isEqualTo(1);
                soft.assertThat(products(null)).isEqualTo(ids(2, 3, 4, 5));
            }));
        }

        @Test
        @DisplayName("COUNT with LIKE ESCAPE counts matching records")
        void shouldCount() {
            var query = new DefaultSelectQuery(0, 0, PRODUCTS, List.of(), List.of(), like("ABC!_%", "!"), false);

            assertThat(manager.count(query)).isEqualTo(1);
        }

        @Test
        @DisplayName("An unsupported calculated update leaves every record unchanged")
        void shouldRejectUnsupportedUpdate() {
            var set = Element.of("stock", NativeFunction.of("SUBTRACT", attribute("stock"),
                    FunctionArgument.literal(1)));
            var unsupported = compare(function("SOUNDEX", attribute("lastName")), Condition.EQUALS, constant("S"));

            assertThatThrownBy(() -> manager.update(new DefaultUpdateQuery(PRODUCTS, List.of(set), unsupported)))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThat(value(1, "stock")).isEqualTo(5.0);
        }
    }
}
