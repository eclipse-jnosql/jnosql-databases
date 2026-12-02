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

package org.eclipse.jnosql.databases.dynamodb.communication;

import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.Settings;
import org.eclipse.jnosql.communication.function.FunctionArgument;
import org.eclipse.jnosql.communication.function.NativeFunction;
import org.eclipse.jnosql.communication.semistructured.CommunicationEntity;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.DefaultSelectQuery;
import org.eclipse.jnosql.communication.semistructured.NativeFunctionQueries;
import org.eclipse.jnosql.communication.semistructured.UpdateQuery;
import org.eclipse.jnosql.communication.semistructured.Element;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.eclipse.jnosql.communication.driver.IntegrationTest.MATCHES;
import static org.eclipse.jnosql.communication.driver.IntegrationTest.NAMED;

/**
 * Runs attribute comparisons and calculated updates against DynamoDB Local. Rows 1-4 hold numbers and row 5 is sparse
 * (only {@code code}), to observe the behavior of missing attributes.
 */
@EnabledIfSystemProperty(named = NAMED, matches = MATCHES)
@DisplayName("DynamoDB scalar operations through the communication API")
class ScalarOperationCommunicationIntegrationTest {

    private static final String PRODUCTS = "scalar_operation_product";
    private static final String MUTATIONS = "scalar_operation_mutation";

    private static DynamoDBDatabaseManager manager;

    @BeforeAll
    static void setUp() {
        var settings = Settings.builder()
                .putAll(DynamoDBTestUtils.CONFIG.getSettings().toMap())
                .put(DynamoDBConfigurations.CREATE_TABLES, "true")
                .put(DynamoDBConfigurations.ENTITY_PARTITION_KEY.get().formatted(PRODUCTS), "id")
                .put(DynamoDBConfigurations.ENTITY_PARTITION_KEY.get().formatted(MUTATIONS), "id")
                .build();
        manager = DynamoDBTestUtils.CONFIG.getDocumentManagerFactory(settings).apply("test");
        product(PRODUCTS, "1", 5, 10, "Otavio", new BigDecimal("0.10"), new BigDecimal("0.1"));
        product(PRODUCTS, "2", 10, 10, "Ana", new BigDecimal("0.30"), new BigDecimal("0.2"));
        product(PRODUCTS, "3", 15, 10, "Ota", new BigDecimal("1.5"), new BigDecimal("1.5"));
        product(PRODUCTS, "4", 0, 0, "stock", new BigDecimal("1"), new BigDecimal("2"));
        var sparse = CommunicationEntity.of(PRODUCTS);
        sparse.add("id", "5");
        sparse.add("code", "XYZ");
        manager.insert(sparse);
        product(MUTATIONS, "1", 5, 10, "Otavio", BigDecimal.ONE, BigDecimal.ONE);
        product(MUTATIONS, "2", 10, 10, "Ana", BigDecimal.ONE, BigDecimal.ONE);
    }

    @AfterAll
    static void tearDown() {
        manager.close();
    }

    private static void product(String table, String id, int stock, int minimumStock, String name,
                                BigDecimal price, BigDecimal cost) {
        var entity = CommunicationEntity.of(table);
        entity.add("id", id);
        entity.add("stock", stock);
        entity.add("minimumStock", minimumStock);
        entity.add("name", name);
        entity.add("price", price);
        entity.add("cost", cost);
        entity.add("code", "ABC");
        manager.insert(entity);
    }

    private static Set<String> ids(String table, CriteriaCondition condition) {
        try (Stream<CommunicationEntity> result = manager.select(new DefaultSelectQuery(0, 0, table, List.of(),
                List.of(), condition, false))) {
            return result.map(e -> e.find("id", String.class).orElseThrow()).collect(Collectors.toSet());
        }
    }

    private static Set<String> products(CriteriaCondition condition) {
        return ids(PRODUCTS, condition);
    }

    private static Element reference(String name, String other) {
        return Element.of(name, ReferenceToken.of(other));
    }

    private static FunctionArgument attribute(String name) {
        return new FunctionArgument.AttributePath(name);
    }

    @Nested
    @DisplayName("Given attribute comparisons")
    class AttributeComparisons {

        static Stream<Arguments> comparisons() {
            return Stream.of(
                    Arguments.of("stock < minimumStock", CriteriaCondition.lt(reference("stock", "minimumStock")),
                            Set.of("1")),
                    Arguments.of("stock = minimumStock", CriteriaCondition.eq(reference("stock", "minimumStock")),
                            Set.of("2", "4")),
                    Arguments.of("stock > minimumStock", CriteriaCondition.gt(reference("stock", "minimumStock")),
                            Set.of("3")),
                    Arguments.of("stock <= minimumStock", CriteriaCondition.lte(reference("stock", "minimumStock")),
                            Set.of("1", "2", "4")),
                    Arguments.of("stock >= minimumStock", CriteriaCondition.gte(reference("stock", "minimumStock")),
                            Set.of("2", "3", "4")),
                    Arguments.of("price = cost keeps decimal precision",
                            CriteriaCondition.eq(reference("price", "cost")), Set.of("1", "3")),
                    Arguments.of("price < cost", CriteriaCondition.lt(reference("price", "cost")), Set.of("4")),
                    Arguments.of("AND with a literal predicate", CriteriaCondition.lte(reference("stock",
                            "minimumStock")).and(CriteriaCondition.eq(Element.of("name", "Ana"))), Set.of("2")));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("comparisons")
        @DisplayName("The reference is evaluated by DynamoDB on the stored items")
        void shouldCompareAttributes(String description, CriteriaCondition condition, Set<String> expected) {
            assertThat(products(condition)).as(description).isEqualTo(expected);
        }

        @Test
        @DisplayName("A string equal to an attribute name is a literal, not a reference")
        void shouldDistinguishLiteralFromReference() {
            assertSoftly(soft -> {
                soft.assertThat(products(CriteriaCondition.eq(Element.of("name", "stock")))).isEqualTo(Set.of("4"));
                soft.assertThat(products(CriteriaCondition.eq(reference("name", "stock")))).isEmpty();
            });
        }

        @Test
        @DisplayName("A missing attribute never satisfies a comparison")
        void shouldNotMatchMissingAttributes() {
            assertSoftly(soft -> {
                soft.assertThat(products(CriteriaCondition.lte(reference("stock", "minimumStock"))))
                        .doesNotContain("5");
                soft.assertThat(products(CriteriaCondition.gte(reference("stock", "minimumStock"))))
                        .doesNotContain("5");
                soft.assertThat(products(CriteriaCondition.eq(reference("stock", "minimumStock"))))
                        .doesNotContain("5");
            });
        }
    }

    @Nested
    @DisplayName("Given calculated updates")
    class CalculatedUpdates {

        @BeforeEach
        void resetFixtures() {
            product(MUTATIONS, "1", 5, 10, "Otavio", BigDecimal.ONE, BigDecimal.ONE);
            product(MUTATIONS, "2", 10, 10, "Ana", BigDecimal.ONE, BigDecimal.ONE);
        }

        private UpdateQuery update(String id, Element... sets) {
            return NativeFunctionQueries.update(MUTATIONS, List.of(sets), CriteriaCondition.eq(Element.of("id", id)));
        }

        private Integer stock(String id) {
            try (Stream<CommunicationEntity> result = manager.select(new DefaultSelectQuery(0, 0, MUTATIONS,
                    List.of(), List.of(), CriteriaCondition.eq(Element.of("id", id)), false))) {
                return result.findFirst().orElseThrow().find("stock", BigDecimal.class).orElseThrow().intValue();
            }
        }

        @Test
        @DisplayName("SET stock = stock - 1 updates only the item with the key")
        void shouldSubtract() {
            manager.update(update("1", Element.of("stock", NativeFunction.of("SUBTRACT", attribute("stock"),
                    FunctionArgument.literal(1)))));

            assertSoftly(soft -> {
                soft.assertThat(stock("1")).isEqualTo(4);
                soft.assertThat(stock("2")).isEqualTo(10);
            });
        }

        @Test
        @DisplayName("SET stock = minimumStock + 2 adds an attribute and a number")
        void shouldAddAttributeAndNumber() {
            manager.update(update("2", Element.of("stock", NativeFunction.of("ADD", attribute("minimumStock"),
                    FunctionArgument.literal(2)))));

            assertThat(stock("2")).isEqualTo(12);
        }

        @Test
        @DisplayName("SET stock = minimumStock copies the attribute and keeps the unrelated ones")
        void shouldCopyAttribute() {
            manager.update(update("1", Element.of("stock", ReferenceToken.of("minimumStock"))));

            try (Stream<CommunicationEntity> result = manager.select(new DefaultSelectQuery(0, 0, MUTATIONS,
                    List.of(), List.of(), CriteriaCondition.eq(Element.of("id", "1")), false))) {
                var item = result.findFirst().orElseThrow();
                assertSoftly(soft -> {
                    soft.assertThat(item.find("stock", BigDecimal.class).orElseThrow().intValue()).isEqualTo(10);
                    soft.assertThat(item.find("name", String.class)).contains("Otavio");
                    soft.assertThat(item.find("minimumStock", BigDecimal.class).orElseThrow().intValue())
                            .isEqualTo(10);
                });
            }
        }

        @Test
        @DisplayName("An embedded document assigned next to a calculated value is stored as a map")
        void shouldStoreEmbeddedDocument() {
            manager.update(update("1", Element.of("stock", ReferenceToken.of("minimumStock")),
                    Element.of("address", List.of(Element.of("city", "Lisbon")))));

            try (Stream<CommunicationEntity> result = manager.select(new DefaultSelectQuery(0, 0, MUTATIONS,
                    List.of(), List.of(), CriteriaCondition.eq(Element.of("id", "1")), false))) {
                var address = result.findFirst().orElseThrow().find("address", Object.class).orElseThrow();
                assertThat(address.toString()).contains("city").contains("Lisbon");
            }
        }

        @Test
        @DisplayName("A missing item is not created")
        void shouldNotCreateMissingItem() {
            manager.update(update("99", Element.of("stock", ReferenceToken.of("minimumStock"))));

            assertThat(ids(MUTATIONS, CriteriaCondition.eq(Element.of("id", "99")))).isEmpty();
        }

        @Test
        @DisplayName("A restriction that is not the primary key is rejected")
        void shouldRejectNonKeyRestriction() {
            var query = NativeFunctionQueries.update(MUTATIONS, List.of(Element.of("stock",
                    ReferenceToken.of("minimumStock"))), CriteriaCondition.eq(Element.of("name", "Ana")));

            assertThatThrownBy(() -> manager.update(query)).isInstanceOf(UnsupportedOperationException.class);
            assertThat(stock("2")).isEqualTo(10);
        }

        @Test
        @DisplayName("MULTIPLY is rejected and leaves the item unchanged")
        void shouldRejectMultiply() {
            var query = update("2", Element.of("stock", NativeFunction.of("MULTIPLY", attribute("stock"),
                    FunctionArgument.literal(2))));

            assertThatThrownBy(() -> manager.update(query)).isInstanceOf(UnsupportedOperationException.class);
            assertThat(stock("2")).isEqualTo(10);
        }
    }
}
