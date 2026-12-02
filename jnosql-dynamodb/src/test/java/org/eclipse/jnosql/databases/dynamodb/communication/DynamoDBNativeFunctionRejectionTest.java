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

import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.Settings;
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
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DescribeTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DescribeTableResponse;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import software.amazon.awssdk.services.dynamodb.paginators.ScanIterable;

import java.util.ArrayList;
import java.util.List;
import java.util.Spliterators;
import java.util.stream.Stream;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("DynamoDB rejects native functions without any SDK request")
class DynamoDBNativeFunctionRejectionTest {

    private DynamoDbClient client;
    private DefaultDynamoDBDatabaseManager manager;

    @BeforeEach
    void setUp() {
        client = mock(DynamoDbClient.class);
        manager = new DefaultDynamoDBDatabaseManager("database", client, Settings.builder().build());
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
        @MethodSource("org.eclipse.jnosql.databases.dynamodb.communication.DynamoDBNativeFunctionRejectionTest#conditions")
        void shouldRejectSelect(String name, CriteriaCondition condition) {
            var query = new DefaultSelectQuery(0, 0, "people", List.of(), List.of(), condition, false);

            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.select(query))
                    .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("Native functions"));
            verifyNoInteractions(client);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.dynamodb.communication.DynamoDBNativeFunctionRejectionTest#conditions")
        @DisplayName("A rejected delete issues neither a describe, a scan nor a delete request")
        void shouldRejectDelete(String name, CriteriaCondition condition) {
            var query = NativeFunctionQueries.delete("people", condition, List.of());

            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.delete(query))
                    .isInstanceOf(UnsupportedOperationException.class));
            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.deleteAndCount(query))
                    .isInstanceOf(UnsupportedOperationException.class));
            verifyNoInteractions(client);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.dynamodb.communication.DynamoDBNativeFunctionRejectionTest#conditions")
        @DisplayName("The filter expression builder rejects before building an expression")
        void shouldRejectInBuilder(String name, CriteriaCondition condition) {
            var query = new DefaultSelectQuery(0, 0, "people", List.of(), List.of(), condition, false);

            assertSoftly(soft -> soft.assertThatThrownBy(() -> DynamoDBQuery.builderOf("people", "entity", query).get())
                    .isInstanceOf(UnsupportedOperationException.class));
        }
    }

    @Nested
    @DisplayName("Given an ordinary predicate whose value came from an evaluable function")
    class Ordinary {

        @Test
        @DisplayName("The evaluated value is bound through an expression attribute value")
        void shouldKeepOrdinaryScan() {
            var description = TableDescription.builder().tableName("people").build();
            when(client.describeTable(any(DescribeTableRequest.class)))
                    .thenReturn(DescribeTableResponse.builder().table(description).build());
            var iterable = mock(ScanIterable.class);
            when(iterable.spliterator()).thenReturn(Spliterators.emptySpliterator());
            when(client.scanPaginator(any(ScanRequest.class))).thenReturn(iterable);
            var query = new DefaultSelectQuery(0, 0, "people", List.of(), List.of(),
                    CriteriaCondition.eq(Element.of("name", "OTAVIO")), false);

            manager.select(query).toList();

            var captor = ArgumentCaptor.forClass(ScanRequest.class);
            verify(client).scanPaginator(captor.capture());
            var request = captor.getValue();
            assertSoftly(soft -> {
                soft.assertThat(request.filterExpression()).isEqualTo("#n0 = :v0 AND #n1 = :v1");
                soft.assertThat(request.expressionAttributeNames()).containsEntry("#n1", "name");
                soft.assertThat(request.expressionAttributeValues().get(":v1").s()).isEqualTo("OTAVIO");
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

    private static CriteriaCondition idEquals() {
        return CriteriaCondition.eq(Element.of("id", "1"));
    }

    private void describeKey(String... keys) {
        var schema = Stream.of(keys).map(key -> KeySchemaElement.builder().attributeName(key)
                .keyType(KeyType.HASH).build()).toList();
        var description = TableDescription.builder().tableName("people").keySchema(schema).build();
        when(client.describeTable(any(DescribeTableRequest.class)))
                .thenReturn(DescribeTableResponse.builder().table(description).build());
    }

    private void emptyScan() {
        var iterable = mock(ScanIterable.class);
        when(iterable.spliterator()).thenReturn(Spliterators.emptySpliterator());
        when(client.scanPaginator(any(ScanRequest.class))).thenReturn(iterable);
    }

    static Stream<Arguments> unsupportedReferences() {
        var reference = Element.of("title", ReferenceToken.of("other"));
        return Stream.of(
                Arguments.of("IN", CriteriaCondition.in(Element.of("title", List.of(ReferenceToken.of("other"))))),
                Arguments.of("BETWEEN", CriteriaCondition.between(Element.of("stock",
                        List.of(ReferenceToken.of("low"), 10)))),
                Arguments.of("LIKE", CriteriaCondition.like(reference)),
                Arguments.of("reference inside a collection", CriteriaCondition.eq(Element.of("stock",
                        List.of(ReferenceToken.of("low"))))));
    }

    static Stream<Arguments> unsupportedAssignments() {
        return Stream.of(
                Arguments.of("multiplication", List.of(calculated("price", "MULTIPLY", attribute("price"), number(2)))),
                Arguments.of("division", List.of(calculated("price", "DIVIDE", attribute("price"), number(2)))),
                Arguments.of("negation", List.of(calculated("price", "NEGATE", attribute("price")))),
                Arguments.of("concatenation", List.of(calculated("name", "CONCAT", attribute("name"), number("x")))),
                Arguments.of("existing function", List.of(calculated("name", "UPPER", attribute("name")))),
                Arguments.of("nested calculation", List.of(calculated("stock", "ADD", attribute("stock"),
                        new FunctionArgument.NativeArgument(NativeFunction.of("SUBTRACT", attribute("a"), number(1)))))),
                Arguments.of("duplicate target", List.of(calculated("stock", "ADD", attribute("stock"), number(1)),
                        calculated("stock", "SUBTRACT", attribute("stock"), number(1)))),
                Arguments.of("key attribute target", List.of(calculated("id", "ADD", attribute("id"), number(1)))),
                Arguments.of("reads an attribute written by another assignment", List.of(
                        Element.of("a", 1), calculated("b", "ADD", attribute("a"), number(1)))),
                Arguments.of("reference inside a collection", List.of(calculated("stock", "ADD", attribute("stock"),
                        number(1)), Element.of("tags", List.of(ReferenceToken.of("b"))))),
                Arguments.of("nested reference inside a collection", List.of(calculated("stock", "ADD",
                        attribute("stock"), number(1)), Element.of("tags", List.of(List.of(ReferenceToken.of("b")))))),
                Arguments.of("nested attribute path", List.of(calculated("stock", "ADD",
                        attribute("inventory.stock"), number(1)))),
                Arguments.of("nested reference path", List.of(Element.of("stock",
                        ReferenceToken.of("inventory.stock")))),
                Arguments.of("non finite number", List.of(calculated("stock", "ADD", attribute("stock"),
                        number(Double.NaN)))));
    }

    @Nested
    @DisplayName("Given scalar operations")
    class ScalarOperations {

        @Test
        @DisplayName("An attribute comparison becomes a native filter between two attribute paths")
        void shouldCompareAttributes() {
            describeKey("id");
            emptyScan();
            var condition = CriteriaCondition.lt(Element.of("stock", ReferenceToken.of("minimumStock")));

            manager.select(new DefaultSelectQuery(0, 0, "people", List.of(), List.of(), condition, false)).toList();

            var captor = ArgumentCaptor.forClass(ScanRequest.class);
            verify(client).scanPaginator(captor.capture());
            var request = captor.getValue();
            assertSoftly(soft -> {
                soft.assertThat(request.filterExpression()).isEqualTo("#n0 < #n1");
                soft.assertThat(request.expressionAttributeNames()).containsEntry("#n0", "stock")
                        .containsEntry("#n1", "minimumStock");
                soft.assertThat(request.expressionAttributeValues()).isEmpty();
            });
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.dynamodb.communication.DynamoDBNativeFunctionRejectionTest#unsupportedReferences")
        @DisplayName("A reference outside a plain comparison is rejected before any request")
        void shouldRejectReferences(String name, CriteriaCondition condition) {
            var select = new DefaultSelectQuery(0, 0, "people", List.of(), List.of(), condition, false);

            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.select(select))
                    .isInstanceOf(UnsupportedOperationException.class));
            verify(client, never()).scanPaginator(any(ScanRequest.class));
            verify(client, never()).scan(any(ScanRequest.class));
        }

        @Test
        @DisplayName("A calculated update is one UpdateItem on the full key that never creates an item")
        void shouldUpdateNatively() {
            describeKey("id");
            var sets = List.of(calculated("stock", "SUBTRACT", attribute("stock"), number(1)),
                    Element.of("flag", true));

            manager.update(new DefaultUpdateQuery("people", sets, idEquals()));

            var captor = ArgumentCaptor.forClass(UpdateItemRequest.class);
            verify(client).updateItem(captor.capture());
            verify(client, never()).scanPaginator(any(ScanRequest.class));
            var request = captor.getValue();
            assertSoftly(soft -> {
                soft.assertThat(request.tableName()).isEqualTo("people");
                soft.assertThat(request.key().get("id").s()).isEqualTo("1");
                soft.assertThat(request.updateExpression()).startsWith("SET ").contains("#u0 = #u0 - :u0");
                soft.assertThat(request.conditionExpression()).isEqualTo("attribute_exists(#key)");
                soft.assertThat(request.expressionAttributeNames()).containsEntry("#key", "id")
                        .containsEntry("#u0", "stock");
                soft.assertThat(request.expressionAttributeValues().get(":u0").n()).isEqualTo("1");
            });
        }

        @Test
        @DisplayName("An attribute copy is a native SET of another path")
        void shouldCopyAttribute() {
            describeKey("id");

            manager.update(new DefaultUpdateQuery("people", List.of(Element.of("backup", ReferenceToken.of("stock"))),
                    idEquals()));

            var captor = ArgumentCaptor.forClass(UpdateItemRequest.class);
            verify(client).updateItem(captor.capture());
            assertSoftly(soft -> soft.assertThat(captor.getValue().updateExpression()).isEqualTo("SET #u0 = #u1"));
        }

        @Test
        @DisplayName("A missing item matches nothing and is not created")
        void shouldIgnoreMissingItem() {
            describeKey("id");
            when(client.updateItem(any(UpdateItemRequest.class))).thenThrow(ConditionalCheckFailedException.builder().build());

            manager.update(new DefaultUpdateQuery("people",
                    List.of(calculated("stock", "ADD", attribute("stock"), number(1))), idEquals()));

            verify(client).updateItem(any(UpdateItemRequest.class));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("org.eclipse.jnosql.databases.dynamodb.communication.DynamoDBNativeFunctionRejectionTest#unsupportedAssignments")
        @DisplayName("An unsupported assignment sends no update, scan or delete")
        void shouldRejectAssignments(String name, List<Element> sets) {
            describeKey("id");

            assertSoftly(soft -> soft.assertThatThrownBy(() -> manager.update(new DefaultUpdateQuery("people", sets,
                    idEquals()))).isInstanceOf(UnsupportedOperationException.class));
            verify(client, never()).updateItem(any(UpdateItemRequest.class));
            verify(client, never()).scanPaginator(any(ScanRequest.class));
        }

        @Test
        @DisplayName("A calculated update needs an equality on every key attribute")
        void shouldRequireFullKey() {
            describeKey("id", "range");
            var sets = List.of(calculated("stock", "ADD", attribute("stock"), number(1)));
            var nonKey = CriteriaCondition.eq(Element.of("name", "a"));
            var or = CriteriaCondition.or(idEquals(), CriteriaCondition.eq(Element.of("id", "2")));
            var range = CriteriaCondition.gt(Element.of("id", "1"));

            assertSoftly(soft -> {
                soft.assertThatThrownBy(() -> manager.update(new DefaultUpdateQuery("people", sets, idEquals())))
                        .isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.update(new DefaultUpdateQuery("people", sets, nonKey)))
                        .isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.update(new DefaultUpdateQuery("people", sets, or)))
                        .isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.update(new DefaultUpdateQuery("people", sets, range)))
                        .isInstanceOf(UnsupportedOperationException.class);
                soft.assertThatThrownBy(() -> manager.update(new DefaultUpdateQuery("people", sets, null)))
                        .isInstanceOf(UnsupportedOperationException.class);
            });
            verify(client, never()).updateItem(any(UpdateItemRequest.class));
            verify(client, never()).scanPaginator(any(ScanRequest.class));
        }
    }
}
