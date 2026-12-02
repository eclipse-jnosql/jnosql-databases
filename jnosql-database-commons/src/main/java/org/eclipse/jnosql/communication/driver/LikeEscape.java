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

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Splits a {@code LIKE} pattern with an explicit {@code ESCAPE} character into tokens, so that a driver can render the
 * pattern in the native dialect of its database.
 * <p>
 * The rules are the ones of the Jakarta Query contract: the escape is a single code point that is not a wildcard,
 * {@code %} matches any sequence of characters, {@code _} matches exactly one character and the escape character
 * can only precede a wildcard or itself.
 * <pre>{@code
 * LikeEscape.tokenize("ABC!_%", "!");
 * // LITERAL A, LITERAL B, LITERAL C, LITERAL _, MANY
 * }</pre>
 */
public final class LikeEscape {

    /**
     * The meaning of a pattern token.
     */
    public enum Kind {
        /** Matches exactly one character. */
        ONE,
        /** Matches any sequence of characters, including an empty one. */
        MANY,
        /** Matches the code point of the token. */
        LITERAL
    }

    /**
     * A token of a {@code LIKE} pattern.
     *
     * @param kind      the token meaning
     * @param codePoint the matched code point when the kind is {@link Kind#LITERAL}, otherwise the wildcard
     */
    public record Token(Kind kind, int codePoint) {
    }

    private LikeEscape() {
    }

    /**
     * Validates an escape character.
     *
     * @param escape the escape
     * @throws NullPointerException     when the escape is null
     * @throws IllegalArgumentException when the escape is not a single character or is a wildcard
     */
    public static void requireEscape(String escape) {
        Objects.requireNonNull(escape, "escape is required");
        if (escape.codePointCount(0, escape.length()) != 1) {
            throw new IllegalArgumentException("The LIKE escape must be a single character but was '" + escape + "'");
        }
        if ("_".equals(escape) || "%".equals(escape)) {
            throw new IllegalArgumentException("The LIKE escape must not be a wildcard: '" + escape + "'");
        }
    }

    /**
     * Splits a pattern into tokens.
     *
     * @param pattern the {@code LIKE} pattern
     * @param escape  the escape character
     * @return the tokens, in order of appearance
     * @throws NullPointerException     when the pattern or the escape is null
     * @throws IllegalArgumentException when the escape is invalid, the pattern ends with the escape or the escape
     *                                  precedes a character that is neither a wildcard nor the escape
     */
    public static List<Token> tokenize(String pattern, String escape) {
        Objects.requireNonNull(pattern, "pattern is required");
        requireEscape(escape);
        int escapeCodePoint = escape.codePointAt(0);
        var tokens = new ArrayList<Token>();
        int index = 0;
        while (index < pattern.length()) {
            int current = pattern.codePointAt(index);
            index += Character.charCount(current);
            if (current == escapeCodePoint) {
                if (index >= pattern.length()) {
                    throw new IllegalArgumentException("The LIKE pattern '" + pattern
                            + "' ends with the escape character");
                }
                int escaped = pattern.codePointAt(index);
                index += Character.charCount(escaped);
                if (escaped != '_' && escaped != '%' && escaped != escapeCodePoint) {
                    throw new IllegalArgumentException("The LIKE pattern '" + pattern
                            + "' escapes a character that is neither a wildcard nor the escape");
                }
                tokens.add(new Token(Kind.LITERAL, escaped));
            } else if (current == '_') {
                tokens.add(new Token(Kind.ONE, current));
            } else if (current == '%') {
                tokens.add(new Token(Kind.MANY, current));
            } else {
                tokens.add(new Token(Kind.LITERAL, current));
            }
        }
        return List.copyOf(tokens);
    }
}
