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

import org.eclipse.jnosql.communication.driver.LikeEscape.Kind;
import org.eclipse.jnosql.communication.driver.LikeEscape.Token;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("LikeEscape")
class LikeEscapeTest {

    @Nested
    @DisplayName("Given a LIKE pattern with an escape")
    class Tokenize {

        @Test
        @DisplayName("When a wildcard is escaped, then it is a literal")
        void shouldEscapeWildcards() {
            var tokens = LikeEscape.tokenize("AB!_%", "!");

            assertThat(tokens).containsExactly(
                    new Token(Kind.LITERAL, 'A'),
                    new Token(Kind.LITERAL, 'B'),
                    new Token(Kind.LITERAL, '_'),
                    new Token(Kind.MANY, '%'));
        }

        @Test
        @DisplayName("When the escape is escaped, then it is a literal")
        void shouldEscapeTheEscape() {
            assertThat(LikeEscape.tokenize("!!_", "!")).containsExactly(
                    new Token(Kind.LITERAL, '!'), new Token(Kind.ONE, '_'));
        }

        @Test
        @DisplayName("When the escape is a supplementary character, then it is read as one code point")
        void shouldReadSupplementaryEscape() {
            var escape = new String(Character.toChars(0x1F600));

            assertThat(LikeEscape.tokenize(escape + "%" + escape + escape, escape))
                    .containsExactly(new Token(Kind.LITERAL, '%'), new Token(Kind.LITERAL, 0x1F600));
        }

        @ParameterizedTest(name = "pattern {0} is rejected")
        @ValueSource(strings = {"abc!", "a!b"})
        @DisplayName("When the escape does not precede a wildcard or itself, then it is rejected")
        void shouldRejectInvalidEscapeSequence(String pattern) {
            assertThatThrownBy(() -> LikeEscape.tokenize(pattern, "!"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("Given an escape character")
    class Escape {

        @ParameterizedTest(name = "escape [{0}] is rejected")
        @ValueSource(strings = {"", "ab", "_", "%"})
        @DisplayName("When it is empty, longer than one character or a wildcard, then it is rejected")
        void shouldRejectInvalidEscape(String escape) {
            assertThatThrownBy(() -> LikeEscape.requireEscape(escape))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("When it is null, then it is rejected")
        void shouldRejectNull() {
            assertThatThrownBy(() -> LikeEscape.requireEscape(null)).isInstanceOf(NullPointerException.class);
        }
    }
}
