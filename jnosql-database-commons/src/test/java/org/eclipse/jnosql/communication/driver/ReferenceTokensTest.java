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
package org.eclipse.jnosql.communication.driver;

import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.Value;
import org.eclipse.jnosql.communication.function.EvaluableFunction;
import org.eclipse.jnosql.communication.function.FunctionArgument;
import org.eclipse.jnosql.communication.function.NativeFunction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ReferenceTokens")
class ReferenceTokensTest {

    @Nested
    @DisplayName("Given a value that may reference a stored attribute")
    class Contains {

        @Test
        @DisplayName("When it is a reference token, then it is detected")
        void shouldDetectReference() {
            assertThat(ReferenceTokens.contains(Value.of(ReferenceToken.of("minimumStock")))).isTrue();
        }

        @Test
        @DisplayName("When a collection has a reference token, then it is detected")
        void shouldDetectReferenceInCollection() {
            assertThat(ReferenceTokens.contains(Value.of(List.of(1, ReferenceToken.of("limit"))))).isTrue();
        }

        @Test
        @DisplayName("When a collection has a wrapped reference token, then it is detected")
        void shouldDetectWrappedReferenceInCollection() {
            assertThat(ReferenceTokens.contains(Value.of(List.of(Value.of(ReferenceToken.of("limit")))))).isTrue();
        }

        @Test
        @DisplayName("When a reference token is nested in collections or maps, then it is detected")
        void shouldDetectNestedReference() {
            assertThat(ReferenceTokens.contains(Value.of(List.of(List.of(ReferenceToken.of("limit")))))).isTrue();
            assertThat(ReferenceTokens.contains(Value.of(java.util.Map.of("k", List.of(ReferenceToken.of("limit"))))))
                    .isTrue();
        }

        @Test
        @DisplayName("When it is an ordinary value, then it is not detected")
        void shouldNotDetectOrdinaryValues() {
            assertThat(ReferenceTokens.contains(Value.of("minimumStock"))).isFalse();
            assertThat(ReferenceTokens.contains(Value.of(List.of(1, 2)))).isFalse();
        }

        @Test
        @DisplayName("When the value is null, then it is rejected")
        void shouldRejectNull() {
            assertThatThrownBy(() -> ReferenceTokens.contains(null)).isInstanceOf(NullPointerException.class);
        }
    }

    @Nested
    @DisplayName("Given an assignment value")
    class Calculated {

        @Test
        @DisplayName("When it is a native function, then it is calculated")
        void shouldDetectNativeFunction() {
            var function = NativeFunction.of("UPPER", new FunctionArgument.AttributePath("name"));

            assertThat(ReferenceTokens.calculated(Value.of(function))).contains(function);
        }

        @Test
        @DisplayName("When it is a nested reference token, then it is calculated")
        void shouldDetectNestedReference() {
            var reference = ReferenceToken.of("other");

            assertThat(ReferenceTokens.calculated(Value.of(Value.of(reference)))).contains(reference);
        }

        @Test
        @DisplayName("When it is an ordinary value, then it is not calculated")
        void shouldIgnoreOrdinaryValue() {
            assertThat(ReferenceTokens.calculated(Value.of("OTAVIO"))).isEmpty();
        }

        @Test
        @DisplayName("When it is an evaluable function, then it stays an ordinary value")
        void shouldKeepEvaluableFunctionOrdinary() {
            var function = EvaluableFunction.of("UPPER", FunctionArgument.literal("otavio"));

            assertThat(ReferenceTokens.calculated(function)).isEmpty();
        }
    }
}
